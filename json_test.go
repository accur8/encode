package encode

import (
	"encoding/json"
	"testing"
)

// TestAppendJSONStr: what the writer writes reads back, through the standard library's reader, as the string
// written, for every byte under 0x80 and for text past it; bytes that are not UTF-8 read back as U+FFFD.
func TestAppendJSONStr(t *testing.T) {
	var all []byte
	for c := 0; c < 0x80; c++ {
		all = append(all, byte(c))
	}
	for _, s := range []string{"", "plain", string(all), "é ☃ 😀", "a b", `back\slash "quoted"`} {
		var got string
		if err := json.Unmarshal(AppendJSONStr(nil, s), &got); err != nil || got != s {
			t.Fatalf("%q read back as %q (%v)", s, got, err)
		}
	}
	if got := string(AppendJSONStr(nil, "a\xffb\xc3")); got != `"a�b�"` {
		t.Fatalf("got %s", got)
	}
}

// TestAppendJSONValues: the forms of an enum's case, of a union's member, and of an object's keys.
func TestAppendJSONValues(t *testing.T) {
	first := true
	b := append([]byte(nil), '{')
	b = AppendJSONBytes(AppendJSONKey(b, &first, "bytes"), []byte{0, 255})
	b = AppendJSONInt(AppendJSONKey(b, &first, "-7"), -9223372036854775808)
	b = AppendJSONNull(AppendJSONKey(b, &first, "null"))
	b = AppendJSONBool(AppendJSONKey(b, &first, "bool"), true)
	b = AppendJSONTagEnd(AppendJSONInt(AppendJSONTag(AppendJSONKey(b, &first, "tag"), "Int"), 5))
	b = append(b, '}')
	want := `{"bytes":"AP8=","-7":-9223372036854775808,"null":null,"bool":true,"tag":{"Int":5}}`
	if string(b) != want {
		t.Fatalf("got  %s\nwant %s", b, want)
	}
	var parsed map[string]any
	if err := json.Unmarshal(b, &parsed); err != nil || len(parsed) != 5 {
		t.Fatalf("what the writer wrote should be JSON with 5 names: %v", err)
	}
}

// TestJSONReaderValues: each kind of value reads from the text, with space between.
func TestJSONReaderValues(t *testing.T) {
	r := NewJSONReader([]byte(` [ 9007199254740993 , -9223372036854775808, "a\n\"é😀\/" ,"AP8=", true,false , null, {"skipped": [1, {"a": "}]"}], "b": null} ] `))
	if err := r.ArrayOpen(); err != nil {
		t.Fatal(err)
	}
	first := true
	next := func() {
		t.Helper()
		if more, err := r.ArrayMore(&first); err != nil || !more {
			t.Fatalf("the array should have another value (%v)", err)
		}
	}
	next()
	// one past what a float holds exactly: an Int is read from the digits
	if i, err := r.Int(); err != nil || i != 9007199254740993 {
		t.Fatalf("got %d (%v)", i, err)
	}
	next()
	if i, err := r.Int(); err != nil || i != -9223372036854775808 {
		t.Fatalf("got %d (%v)", i, err)
	}
	next()
	if s, err := r.Str(); err != nil || s != "a\n\"é😀/" {
		t.Fatalf("got %q (%v)", s, err)
	}
	next()
	if raw, err := r.Bytes(); err != nil || len(raw) != 2 || raw[1] != 255 {
		t.Fatalf("got %v (%v)", raw, err)
	}
	next()
	if v, err := r.Bool(); err != nil || !v {
		t.Fatalf("got %v (%v)", v, err)
	}
	next()
	if v, err := r.Bool(); err != nil || v {
		t.Fatalf("got %v (%v)", v, err)
	}
	next()
	if !r.Null() {
		t.Fatal("a null is next")
	}
	next()
	if err := r.Skip(); err != nil {
		t.Fatal(err)
	}
	if more, err := r.ArrayMore(&first); err != nil || more {
		t.Fatalf("the array should end (%v)", err)
	}
	if err := r.Done(); err != nil {
		t.Fatal(err)
	}
}

// TestJSONReaderObject: a record's names come in lower case, a Map's as written.
func TestJSONReaderObject(t *testing.T) {
	r := NewJSONReader([]byte(`{"JobUid": 1, "naMe": 2}`))
	if err := r.ObjectOpen(); err != nil {
		t.Fatal(err)
	}
	first := true
	for _, want := range []string{"jobuid", "name"} {
		key, more, err := r.Key(&first)
		if err != nil || !more || string(key) != want {
			t.Fatalf("got %q %v (%v), want %s", key, more, err, want)
		}
		if _, err := r.Int(); err != nil {
			t.Fatal(err)
		}
	}
	if _, more, err := r.Key(&first); err != nil || more {
		t.Fatalf("the object should end (%v)", err)
	}
}

// TestJSONMapPairs: a Map is a list of [key, value] pairs, written and read.
func TestJSONMapPairs(t *testing.T) {
	first := true
	b := append([]byte(nil), '[')
	b = append(AppendJSONInt(append(AppendJSONStr(AppendJSONPair(b, &first), "a"), ','), 1), ']')
	b = append(AppendJSONInt(append(AppendJSONInt(AppendJSONPair(b, &first), -7), ','), 2), ']')
	b = append(b, ']')
	if want := `[["a",1],[-7,2]]`; string(b) != want {
		t.Fatalf("got  %s\nwant %s", b, want)
	}
	r := NewJSONReader([]byte(` [ ["a", 1] , ["b", 2] ] `))
	if err := r.MapOpen(); err != nil {
		t.Fatal(err)
	}
	first = true
	for _, want := range []string{"a", "b"} {
		more, err := r.MapMore(&first)
		if err != nil || !more {
			t.Fatalf("a pair should be next: %v (%v)", more, err)
		}
		key, err := r.Str()
		if err != nil || key != want {
			t.Fatalf("got the key %q (%v), want %s", key, err, want)
		}
		if err := r.PairValue(); err != nil {
			t.Fatal(err)
		}
		if _, err := r.Int(); err != nil {
			t.Fatal(err)
		}
		if err := r.PairEnd(); err != nil {
			t.Fatal(err)
		}
	}
	if more, err := r.MapMore(&first); err != nil || more {
		t.Fatalf("the Map should end (%v)", err)
	}
	if err := r.Done(); err != nil {
		t.Fatal(err)
	}
	for text, want := range map[string]string{
		`{"a": 1}`:    "expected a Map, which is a list of [key, value] pairs and found an object at byte 0",
		`["a", 1]`:    "expected a [key, value] pair and found a string at byte 1",
		`[["a"]]`:     "expected a comma and the pair's value and found ']' at byte 5",
		`[["a",1,2]]`: "expected the end of the pair: a key and a value and found ',' at byte 7",
	} {
		r := NewJSONReader([]byte(text))
		err := r.MapOpen()
		first := true
		if err == nil {
			_, err = r.MapMore(&first)
		}
		if err == nil {
			_, err = r.Str()
		}
		if err == nil {
			err = r.PairValue()
		}
		if err == nil {
			_, err = r.Int()
		}
		if err == nil {
			err = r.PairEnd()
		}
		if err == nil || err.Error() != want {
			t.Errorf("%s:\n got  %v\n want %s", text, err, want)
		}
	}
}

// TestJSONCaseTag: an enum's case with fields is {"case": name, ...fields}, the member "case" anywhere in the
// object, and the reader is left at the object for the fields to be read.
func TestJSONCaseTag(t *testing.T) {
	names := []string{"Failed", "Ok"}
	b := AppendJSONCaseFields(nil, "Failed")
	at := len(b)
	b = append(b, `{"reason":"r"}`...)
	b = AppendJSONCaseEnd(b, at)
	if want := `{"case":"Failed","reason":"r"}`; string(b) != want {
		t.Fatalf("got  %s\nwant %s", b, want)
	}
	for _, text := range []string{`{"reason": {"case": "Ok"}, "CASE": "failed"}`, `{"case": "Failed", "reason": "r"}`} {
		r := NewJSONReader([]byte(text))
		index, bare, err := r.CaseTag(names, "Outcome")
		if err != nil || index != 0 || bare {
			t.Fatalf("%s: got %d %v (%v)", text, index, bare, err)
		}
		// the fields are next: the object, whole
		if err := r.Skip(); err != nil {
			t.Fatalf("%s: %v", text, err)
		}
		if err := r.Done(); err != nil {
			t.Fatalf("%s: %v", text, err)
		}
	}
	r := NewJSONReader([]byte(`"ok"`))
	if index, bare, err := r.CaseTag(names, "Outcome"); err != nil || index != 1 || !bare || r.CaseSkip(bare) != nil || r.Done() != nil {
		t.Fatalf("got %d %v (%v)", index, bare, err)
	}
	r = NewJSONReader([]byte(`{"case": "Ok"}`))
	if index, bare, err := r.CaseTag(names, "Outcome"); err != nil || index != 1 || bare || r.CaseSkip(bare) != nil || r.Done() != nil {
		t.Fatalf("got %d (%v)", index, err)
	}
	for text, want := range map[string]string{
		`{"reason": "r"}`: `Outcome: the object at byte 0 has no member "case", which names a case of Outcome (Failed, Ok)`,
		`{}`:              `Outcome: the object at byte 0 has no member "case", which names a case of Outcome (Failed, Ok)`,
		`{"case": "No"}`:  `Outcome: "No" is not a case of Outcome (Failed, Ok)`,
		`{"Failed": {}}`:  `Outcome: the object at byte 0 has no member "case", which names a case of Outcome (Failed, Ok)`,
		`{"case": 0}`:     `Outcome: expected a case by name and found a number at byte 9`,
		`[0, {}]`:         `Outcome: expected a case by name and found an array at byte 0`,
		`1`:               `Outcome: expected a case by name and found a number at byte 0`,
	} {
		if _, _, err := NewJSONReader([]byte(text)).CaseTag(names, "Outcome"); err == nil || err.Error() != want {
			t.Errorf("%s:\n got  %v\n want %s", text, err, want)
		}
	}
}

// TestJSONReaderRefusals: the error names what was wanted, what the text has, and where.
func TestJSONReaderRefusals(t *testing.T) {
	for text, want := range map[string]string{
		`1.5`:                 "the number 1.5 at byte 0 is not an Int",
		`1e3`:                 "the number 1e3 at byte 0 is not an Int",
		`007`:                 "the number 007 at byte 0 is not an Int",
		`-07`:                 "the number -07 at byte 0 is not an Int",
		`00`:                  "the number 00 at byte 0 is not an Int",
		`+5`:                  "the number +5 at byte 0 is not an Int",
		`9223372036854775808`: "the number 9223372036854775808 at byte 0 is not an Int",
		`"1"`:                 "expected a number and found a string at byte 0",
		``:                    "expected a number and found the end of the text at byte 0",
	} {
		if _, err := NewJSONReader([]byte(text)).Int(); err == nil || err.Error() != want {
			t.Fatalf("%s: got %v, want %s", text, err, want)
		}
	}
	for text, want := range map[string]string{
		`5`:        "expected a string and found a number at byte 0",
		`"abc`:     "the text ends inside the string at byte 0",
		`"a\qb"`:   `\q is not an escape, in the string at byte 0`,
		`"a\u12"`:  `a \u that four hex digits do not follow, in the string at byte 0`,
		"\"a\tb\"": "a control character inside the string at byte 0",
	} {
		if _, err := NewJSONReader([]byte(text)).Str(); err == nil || err.Error() != want {
			t.Fatalf("%s: got %v, want %s", text, err, want)
		}
	}
	if _, err := NewJSONReader([]byte(`"not base64!"`)).Bytes(); err == nil || err.Error() != "the string at byte 0 is not base64: illegal base64 data at input byte 3" {
		t.Fatalf("got %v", err)
	}
	first := false
	if _, err := NewJSONReader([]byte(` 2]`)).ArrayMore(&first); err == nil || err.Error() != "expected a comma or ] and found a number at byte 1" {
		t.Fatalf("got %v", err)
	}
	for text, want := range map[string]string{`]`: "expected a value and found ']' at byte 0", `{"a": [1, 2}`: "expected a value and found the end of the text at byte 12", `[1, 2`: "expected a value and found the end of the text at byte 5", `nul`: "expected a value and found null at byte 0"} {
		err := NewJSONReader([]byte(text)).Skip()
		if err == nil || err.Error() != want {
			t.Fatalf("%s: got %v, want %s", text, err, want)
		}
	}
	if err := NewJSONReader([]byte(`{} x`)).Done(); err == nil {
		t.Fatal("text after the message should be refused")
	}
}

// TestJSONUnknown: a name a record does not have is refused as the text has the name, or read past.
func TestJSONUnknown(t *testing.T) {
	read := func(pass bool) error {
		r := NewJSONReader([]byte(`{"Text_Body": [1, {"a": 2}]}`))
		r.PassUnknown = pass
		r.ObjectOpen()
		first := true
		if _, _, err := r.Key(&first); err != nil {
			t.Fatal(err)
		}
		if err := r.Unknown("SendRequest", "to, textBody"); err != nil {
			return err
		}
		if _, more, err := r.Key(&first); err != nil || more {
			t.Fatalf("the object should end (%v)", err)
		}
		return r.Done()
	}
	want := `SendRequest: the text has the member "Text_Body", and SendRequest has no field of that name: the fields of SendRequest are to, textBody`
	if err := read(false); err == nil || err.Error() != want {
		t.Fatalf("got  %v\nwant %s", err, want)
	}
	if err := read(true); err != nil {
		t.Fatal(err)
	}
}
