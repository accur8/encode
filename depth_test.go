package encode

import (
	"context"
	"encoding/hex"
	"fmt"
	"strings"
	"testing"
)

const depthText = "the message nests deeper than the limit of %d levels at byte %d"

func wantError(t *testing.T, what string, err error, want string) {
	t.Helper()
	if err == nil || err.Error() != want {
		t.Errorf("%s: %s; want %q", what, short(err), want)
	}
}

func limited(t *testing.T, limit int, text string) *Reader {
	t.Helper()
	b, err := hex.DecodeString(text)
	if err != nil {
		t.Fatal(err)
	}
	return newReader(b, limit)
}

// TestReaderCountsLevels: after each kind of value, read in each way, the count of open containers is what the wire
// says, and the value after is read.
func TestReaderCountsLevels(t *testing.T) {
	skip := func(r *Reader) error { return r.Skip() }
	for _, c := range []struct {
		what, wire string
		read       func(r *Reader) error
	}{
		{"nil", "c0", func(r *Reader) error {
			if !r.Nil() {
				return fmt.Errorf("no nil")
			}
			return nil
		}},
		{"a boolean", "c3", func(r *Reader) error { _, err := r.Bool(); return err }},
		{"an integer", "05", func(r *Reader) error { _, err := r.Int(); return err }},
		{"an integer below zero", "ff", func(r *Reader) error { _, err := r.Int(); return err }},
		{"an integer of 16 bits", "cd0102", func(r *Reader) error { _, err := r.Int(); return err }},
		{"an integer of 64 bits", "d3ffffffffffffff00", func(r *Reader) error { _, err := r.Int(); return err }},
		{"a string", "a178", func(r *Reader) error { _, err := r.Str(); return err }},
		{"bytes", "c40109", func(r *Reader) error { _, err := r.Bytes(); return err }},
		{"a Timestamp", "05", func(r *Reader) error { _, err := r.Timestamp(); return err }},
		{"a Duration", "05", func(r *Reader) error { _, err := r.Duration(); return err }},
		{"a Date", "05", func(r *Reader) error { _, err := r.Date(); return err }},
		{"a Time", "05", func(r *Reader) error { _, err := r.Time(); return err }},
		{"a Json", "a25b5d", func(r *Reader) error { _, err := r.Json(); return err }},
		{"a Num", "920502", func(r *Reader) error { _, err := r.Num(); return err }},
		{"a Num past 64 bits", "92c40900ffffffffffffffff02", func(r *Reader) error { _, err := r.Num(); return err }},
		{"a Money", "930502a3555344", func(r *Reader) error { _, err := r.Money(); return err }},
		{"an empty array", "90", func(r *Reader) error { _, err := r.ArrayLen(); return err }},
		{"an empty map", "80", func(r *Reader) error { _, err := r.MapLen(); return err }},
		{"a record of no fields", "90", func(r *Reader) error { return r.Record(0, "R") }},
		{"an index and a value", "9203c0", func(r *Reader) error {
			if _, err := r.Tagged(); err != nil {
				return err
			}
			return r.Skip()
		}},
		{"a map", "8201020304", func(r *Reader) error {
			n, err := r.MapLen()
			for i := 0; i < 2*n && err == nil; i++ {
				_, err = r.Int()
			}
			return err
		}},
		{"bytes read past", "c40109", skip},
		{"a map read past", "82a161930102c3a16281a16301", skip},
		{"arrays that end together read past", "91919190", skip},
	} {
		// [value, [value], value]: the last ends its array, and the last of all ends two.
		r := limited(t, 8, "93"+c.wire+"91"+c.wire+c.wire+"07")
		if n, err := r.ArrayLen(); n != 3 || err != nil {
			t.Fatal(n, err)
		}
		for i, depth := range []int{1, 1, 0} {
			if i == 1 {
				if n, err := r.ArrayLen(); n != 1 || err != nil || r.depth != 2 {
					t.Fatal(n, err, r.depth)
				}
			}
			// A read of another kind fails and reads nothing.
			if _, err := r.kindless(); err == nil {
				t.Fatal("read")
			}
			if err := c.read(r); err != nil {
				t.Fatalf("%s, %d: %v", c.what, i, err)
			}
			r.settle()
			if r.depth != depth {
				t.Errorf("%s, %d: %d containers are open; want %d", c.what, i, r.depth, depth)
			}
		}
		if i, err := r.Int(); i != 7 || err != nil || r.Done() != nil || r.depth != 0 {
			t.Errorf("%s: after the message %d, %v, %d open", c.what, i, err, r.depth)
		}
	}
}

// settle closes each container that has ended, as open does before the next opens.
func (r *Reader) settle() {
	for r.left <= 0 && r.depth > r.base {
		r.depth--
		r.left += *r.around(r.depth)
		r.held -= *r.around(r.depth)
	}
}

// kindless tries each read that the next value is not, which must leave the reader as it was.
func (r *Reader) kindless() (int, error) {
	i, left, depth := r.i, r.left, r.depth
	isArray, isMap := r.IsArray(), r.kindName() == "a map"
	var err error
	if !isArray {
		if _, err = r.ArrayLen(); err != nil {
			_, err = r.Num()
		}
	}
	if !isMap {
		_, err = r.MapLen()
	}
	if r.i != i || r.left != left || r.depth != depth {
		return 0, nil
	}
	return 0, err
}

// TestReaderDepth: each opening past the limit is refused at its byte, and is not read.
func TestReaderDepth(t *testing.T) {
	for what, c := range map[string]struct {
		opening string
		read    func(r *Reader) error
		want    string
	}{
		"an array":     {"9100", func(r *Reader) error { _, err := r.ArrayLen(); return err }, depthText},
		"empty":        {"90", func(r *Reader) error { _, err := r.ArrayLen(); return err }, depthText},
		"a long array": {"dc000100", func(r *Reader) error { _, err := r.ArrayLen(); return err }, depthText},
		"a map":        {"810000", func(r *Reader) error { _, err := r.MapLen(); return err }, depthText},
		"a tagged":     {"920000", func(r *Reader) error { _, err := r.Tagged(); return err }, depthText},
		"a record":     {"9100", func(r *Reader) error { return r.Record(1, "R") }, "R: " + depthText},
		"a Num":        {"920000", func(r *Reader) error { _, err := r.Num(); return err }, depthText},
		"a Money":      {"930000a3555344", func(r *Reader) error { _, err := r.Money(); return err }, depthText},
		"read past":    {"9100", func(r *Reader) error { return r.Skip() }, depthText},
	} {
		r := limited(t, 20, strings.Repeat("91", 19)+c.opening)
		for i := 0; i < 19; i++ {
			if _, err := r.ArrayLen(); err != nil {
				t.Fatal(err)
			}
		}
		if err := c.read(r); err != nil {
			t.Errorf("%s at the limit: %v", what, err)
		}
		r = limited(t, 20, strings.Repeat("91", 20)+c.opening)
		for i := 0; i < 20; i++ {
			if _, err := r.ArrayLen(); err != nil {
				t.Fatal(err)
			}
		}
		wantError(t, what, c.read(r), fmt.Sprintf(c.want, 20, 20))
		if r.i != 20 || r.depth != 20 {
			t.Errorf("%s: read to byte %d with %d open", what, r.i, r.depth)
		}
	}
}

// TestJSONReaderDepth: each opening past the limit is refused at its byte, and each close is counted.
func TestJSONReaderDepth(t *testing.T) {
	names := []string{"Ok", "Failed"}
	for what, c := range map[string]struct {
		text string
		read func(r *JSONReader) error
		want string
	}{
		"an array":  {"[]", func(r *JSONReader) error { return r.ArrayOpen() }, depthText},
		"a Map":     {"[]", func(r *JSONReader) error { return r.MapOpen() }, depthText},
		"an object": {"{}", func(r *JSONReader) error { return r.ObjectOpen() }, depthText},
		"a union":   {`{"Ok":1}`, func(r *JSONReader) error { _, err := r.Tag(names, "U"); return err }, "U: " + depthText},
		"a case":    {`{"case":"Ok"}`, func(r *JSONReader) error { _, _, err := r.CaseTag(names, "E"); return err }, "E: " + depthText},
		"read past": {`{"a":1}`, func(r *JSONReader) error { return r.Skip() }, depthText},
	} {
		for levels := 2; levels <= 3; levels++ {
			r := newJSONReader([]byte(strings.Repeat("[", levels)+" "+c.text), 3)
			for i := 0; i < levels; i++ {
				if err := r.ArrayOpen(); err != nil {
					t.Fatal(err)
				}
			}
			err := c.read(r)
			if levels == 2 {
				if err != nil {
					t.Errorf("%s at the limit: %v", what, err)
				}
				continue
			}
			wantError(t, what, err, fmt.Sprintf(c.want, 3, 4))
		}
	}
	// The pair of a Map is a level, and a Json has none.
	r := newJSONReader([]byte(`[[1,[[[[]]]]],[2,0]] [[[]]]`), 2)
	first := true
	if err := r.MapOpen(); err != nil {
		t.Fatal(err)
	}
	for i := 0; i < 2; i++ {
		if more, err := r.MapMore(&first); !more || err != nil || r.depth != 2 {
			t.Fatal(more, err, r.depth)
		}
		if _, err := r.Int(); err != nil {
			t.Fatal(err)
		}
		if err := r.PairValue(); err != nil {
			t.Fatal(err)
		}
		if _, err := r.Json(); err != nil {
			t.Fatal(err)
		}
		if err := r.PairEnd(); err != nil || r.depth != 1 {
			t.Fatal(err, r.depth)
		}
	}
	if more, err := r.MapMore(&first); more || err != nil || r.depth != 0 {
		t.Fatal(more, err, r.depth)
	}
	wantError(t, "three arrays after", r.Skip(), fmt.Sprintf(depthText, 2, 23))
	wantError(t, "a pair", func() error {
		r := newJSONReader([]byte(`[[1,2]]`), 1)
		first := true
		if err := r.MapOpen(); err != nil {
			return err
		}
		_, err := r.MapMore(&first)
		return err
	}(), fmt.Sprintf(depthText, 1, 1))
}

// TestJSONCaseTagDepth: the way to the member "case" passes over what is before it and refuses no Json there, and the
// object is counted once.
func TestJSONCaseTagDepth(t *testing.T) {
	names := []string{"Ok", "Held"}
	r := newJSONReader([]byte(`{"any":[[[[]]]],"case":"Held"}`), 1)
	if i, bare, err := r.CaseTag(names, "E"); i != 1 || bare || err != nil || r.depth != 0 {
		t.Fatal(i, bare, err, r.depth)
	}
	first := true
	if err := r.ObjectOpen(); err != nil {
		t.Fatal(err)
	}
	if key, _, err := r.Key(&first); string(key) != "any" || err != nil {
		t.Fatal(string(key), err)
	}
	if _, err := r.Json(); err != nil {
		t.Fatal(err)
	}
	if key, _, err := r.Key(&first); string(key) != "case" || err != nil || r.Skip() != nil {
		t.Fatal(string(key), err)
	}
	if _, more, err := r.Key(&first); more || err != nil || r.depth != 0 || r.Done() != nil {
		t.Fatal(more, err, r.depth)
	}
	// What is not a Json is refused when it is read.
	r = newJSONReader([]byte(`{"any":[[]],"case":"Ok"}`), 2)
	if _, bare, err := r.CaseTag(names, "E"); err != nil {
		t.Fatal(err)
	} else {
		wantError(t, "a case with no fields", r.CaseSkip(bare), fmt.Sprintf(depthText, 2, 8))
	}
}

// TestJSONUnknownDepth: what a reader passes over is counted.
func TestJSONUnknownDepth(t *testing.T) {
	read := func(text string) error {
		r := newJSONReader([]byte(text), 3)
		r.PassUnknown = true
		first := true
		if err := r.ObjectOpen(); err != nil {
			return err
		}
		if _, _, err := r.Key(&first); err != nil {
			return err
		}
		return r.Unknown("R", "a")
	}
	if err := read(`{"later":[[1],[2]]}`); err != nil {
		t.Error(err)
	}
	wantError(t, "four levels", read(`{"later":[[1],[[2]]]}`), "R: "+fmt.Sprintf(depthText, 3, 15))
}

const linkDescriptor = `{"types":[{"name":"Link","is":{"case":"Record","fields":[{"name":"next","type":{"case":"Union","members":[{"case":"Named","name":"Link"},"Null"]},"default":null,"aliases":null}]}}],"root":{"case":"Named","name":"Link"}}`

const link2Descriptor = `{"types":[{"name":"Link","is":{"case":"Record","fields":[{"name":"added","type":"Int","default":{"value":7},"aliases":null},{"name":"next","type":{"case":"Union","members":[{"case":"Named","name":"Link"},"Null"]},"default":null,"aliases":null}]}}],"root":{"case":"Named","name":"Link"}}`

func links(n int) []byte { return deep(n, 0x91) }

// TestMaxDepthSetting: the shared context's setting holds for a reader made with no context, and a context's own for
// DecodeFrom, of its own schema and of another.
func TestMaxDepthSetting(t *testing.T) {
	codec, err := ValueCodec("Link", []byte(linkDescriptor))
	if err != nil {
		t.Fatal(err)
	}
	later, err := ValueCodec("Link", []byte(link2Descriptor))
	if err != nil {
		t.Fatal(err)
	}
	refused := func(what string, err error, limit int) {
		t.Helper()
		if want := fmt.Sprintf(depthText, limit, limit); err == nil || !strings.HasSuffix(err.Error(), want) {
			t.Errorf("%s: %s; want %q", what, short(err), want)
		}
	}
	ctx := context.Background()
	for _, limit := range []int{1, 50, 1500, MaxDepthLimit} {
		m := NewMarshalContext(MarshalConfig{MaxDepth: limit})
		if _, err := Own(m, codec); err != nil {
			t.Fatalf("the limit %d holds for a descriptor too: %v", limit, err)
		}
		if _, _, err := DecodeFrom(ctx, m, codec, codec.Schema, links(limit)); err != nil {
			t.Errorf("%d levels: %s", limit, short(err))
		}
		_, _, err := DecodeFrom(ctx, m, codec, codec.Schema, links(limit+1))
		refused("its own schema", err, limit)
		if _, _, err := DecodeFrom(ctx, m, later, codec.Schema, links(limit)); err != nil {
			t.Errorf("%d levels of another schema: %s", limit, short(err))
		}
		_, _, err = DecodeFrom(ctx, m, later, codec.Schema, links(limit+1))
		refused("another schema", err, limit)
	}
	defer Marshal().Configure(Marshal().Config())
	for _, limit := range []int{5, 300} {
		Marshal().Configure(MarshalConfig{MaxDepth: limit})
		if _, err := codec.Decode(links(limit)); err != nil {
			t.Errorf("%d levels: %s", limit, short(err))
		}
		_, err = codec.Decode(links(limit + 1))
		refused("the codec", err, limit)
		refused("a reader", NewReader(links(limit+1)).Skip(), limit)
		err := NewJSONReader([]byte(strings.Repeat("[", limit+1))).Skip()
		refused("a JSON reader", err, limit)
	}
	Marshal().Configure(MarshalConfig{})
	_, err = codec.Decode(links(DefaultMaxDepth + 1))
	refused("the setting taken away", err, DefaultMaxDepth)
}

// TestJSONMaxDepth: a message in JSON as deep as the maximum is read and written.
func TestJSONMaxDepth(t *testing.T) {
	d, err := ReadDescriptorJSON([]byte(linkDescriptor))
	if err != nil {
		t.Fatal(err)
	}
	s, err := Compile(d)
	if err != nil {
		t.Fatal(err)
	}
	text := func(levels int) []byte {
		return []byte(strings.Repeat(`{"next":`, levels) + "null" + strings.Repeat("}", levels))
	}
	v, err := s.decodeJSON(text(MaxDepthLimit), RefuseUnknown, MaxDepthLimit)
	if err != nil {
		t.Fatal(short(err))
	}
	if again, err := s.EncodeJSON(v); err != nil || string(again) != string(text(MaxDepthLimit)) {
		t.Errorf("written otherwise, %s", short(err))
	}
	_, err = s.decodeJSON(text(MaxDepthLimit+1), RefuseUnknown, MaxDepthLimit)
	if want := fmt.Sprintf(depthText, MaxDepthLimit, MaxDepthLimit*8); err == nil || !strings.HasSuffix(err.Error(), want) {
		t.Errorf("one level more: %s; want %q", short(err), want)
	}
}

// TestMaxDepthRefused: a setting past the hard maximum or below one level is refused where it is configured.
func TestMaxDepthRefused(t *testing.T) {
	if DefaultMaxDepth != 256 || MaxDepthLimit != 2048 {
		t.Errorf("the default is %d and the maximum %d", DefaultMaxDepth, MaxDepthLimit)
	}
	for _, depth := range []int{MaxDepthLimit + 1, 1 << 40, -1} {
		want := fmt.Sprintf("encode: the MaxDepth %d is refused: a MaxDepth is from 1 to 2048", depth)
		m := NewMarshalContext(MarshalConfig{MaxDepth: 9})
		for what, f := range map[string]func(){
			"made":       func() { NewMarshalContext(MarshalConfig{MaxDepth: depth}) },
			"configured": func() { m.Configure(MarshalConfig{MaxDepth: depth}) },
		} {
			func() {
				defer func() {
					if got := recover(); got != want {
						t.Errorf("%s with %d: %v; want %q", what, depth, got, want)
					}
				}()
				f()
			}()
		}
		if m.Config().MaxDepth != 9 {
			t.Errorf("the refused configuration is kept: %d", m.Config().MaxDepth)
		}
	}
}
