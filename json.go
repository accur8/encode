package encode

import (
	"encoding/base64"
	"encoding/json"
	"fmt"
	"math"
	"strconv"
	"strings"
	"unicode/utf16"
	"unicode/utf8"
)

// The JSON form of a value, which a generated codec writes and reads beside the msgpack form. JSON is the form a
// person reads and a caller that is not generated from the model writes:
//
//	Str, Int, Bool   a string, a number, true or false
//	Bytes            a string, base64
//	null             null
//	a list           an array
//	a record         an object, a field under the field's name. A reader matches a name without regard to case
//	                 and gives a field the object does not have the field's default. A writer writes every
//	                 field, one that holds its default and one that is null too.
//	a Map            a list of [key, value] pairs, each key as its own type writes
//	an enum's case   the case's name, or {"case": name, ...the case's fields} for a case with fields
//	a union          {"the member's type": value}
//
// A name the record does not have is refused, the name and the record's fields in the error, unless the reader
// is told to pass such names over (JSONReader.PassUnknown, UnknownFields).
//
// A generated ReadJSON reads a message straight from the bytes into the message's struct through JSONReader: no
// value is held in between.

// UnknownFields is what a reader does with a name the record does not have.
type UnknownFields bool

const (
	// RefuseUnknown answers an error that names the name and the record's fields.
	RefuseUnknown UnknownFields = false
	// PassUnknown reads past the name and its value: for a server that takes requests written for a later
	// model than its own.
	PassUnknown UnknownFields = true
)

const hexDigits = "0123456789abcdef"

func AppendJSONNull(b []byte) []byte { return append(b, "null"...) }

func AppendJSONBool(b []byte, v bool) []byte { return strconv.AppendBool(b, v) }

func AppendJSONInt(b []byte, i int64) []byte { return strconv.AppendInt(b, i, 10) }

// AppendJSONStr writes s as a JSON string. Bytes that are not UTF-8 are written as U+FFFD.
func AppendJSONStr(b []byte, s string) []byte {
	b = append(b, '"')
	start := 0
	for i := 0; i < len(s); {
		c := s[i]
		if c < utf8.RuneSelf {
			if c >= 0x20 && c != '"' && c != '\\' {
				i++
				continue
			}
			b = append(b, s[start:i]...)
			switch c {
			case '"', '\\':
				b = append(b, '\\', c)
			case '\n':
				b = append(b, '\\', 'n')
			case '\r':
				b = append(b, '\\', 'r')
			case '\t':
				b = append(b, '\\', 't')
			default:
				b = append(b, '\\', 'u', '0', '0', hexDigits[c>>4], hexDigits[c&0xf])
			}
			i++
			start = i
			continue
		}
		r, size := utf8.DecodeRuneInString(s[i:])
		if r == utf8.RuneError && size == 1 {
			b = append(b, s[start:i]...)
			b = append(b, `�`...)
			i++
			start = i
			continue
		}
		i += size
	}
	b = append(b, s[start:]...)
	return append(b, '"')
}

func AppendJSONBytes(b []byte, v []byte) []byte {
	b = append(b, '"')
	b = base64.StdEncoding.AppendEncode(b, v)
	return append(b, '"')
}

// AppendJSONKey writes the name of an object's next member and the colon, after a comma when the member is not
// the object's first. first: whether the member is the first, which this sets false.
func AppendJSONKey(b []byte, first *bool, name string) []byte {
	if !*first {
		b = append(b, ',')
	}
	*first = false
	b = AppendJSONStr(b, name)
	return append(b, ':')
}

// AppendJSONField is AppendJSONKey for a record's field, whose name the generator has already written as JSON:
// member is the quoted name and the colon.
func AppendJSONField(b []byte, first *bool, member string) []byte {
	if !*first {
		b = append(b, ',')
	}
	*first = false
	return append(b, member...)
}

// AppendJSONPair opens a Map's next [key, value] pair, after a comma when the pair is not the first. The key
// is next, then a comma, the value and the pair's close.
func AppendJSONPair(b []byte, first *bool) []byte {
	if !*first {
		b = append(b, ',')
	}
	*first = false
	return append(b, '[')
}

// AppendJSONCaseFields opens an enum's case that has fields: {"case":"name" . The case's fields as a record are
// next (written whole, as {...}), then AppendJSONCaseEnd.
func AppendJSONCaseFields(b []byte, name string) []byte {
	return AppendJSONStr(append(b, `{"case":`...), name)
}

// AppendJSONCaseEnd closes what AppendJSONCaseFields opened. at: the length of b when the fields' record was
// begun. The record's opening { becomes the comma after the case's name, so the fields are members of the one
// object; a case that has fields writes one, so the record is never {}.
func AppendJSONCaseEnd(b []byte, at int) []byte {
	b[at] = ','
	return b
}

// AppendJSONTag opens a union's member: {"name": . The value is next, then AppendJSONTagEnd.
func AppendJSONTag(b []byte, name string) []byte {
	return append(AppendJSONStr(append(b, '{'), name), ':')
}

func AppendJSONTagEnd(b []byte) []byte { return append(b, '}') }

// JSONReader reads the values of one message from JSON text, in the order the text has them. A generated
// ReadJSON drives one: the reader knows JSON, the generated code knows the message.
type JSONReader struct {
	b []byte
	i int
	// key holds the last name Key answered, in lower case
	key []byte
	// written holds the last name Key answered, as the text has the name
	written []byte
	// PassUnknown: a name a record does not have is read past. Otherwise the name is refused (Unknown).
	PassUnknown bool
	// depth is how many arrays and objects are open, and limit how many may be (MarshalConfig.MaxDepth).
	depth, limit int
	// room is what the defaults of a schema may still come to, while the reader reads one of them (pendingDefault.read);
	// nil for the reader of a message.
	room *defaultsRead
}

// NewJSONReader is a JSONReader held to the shared context's MaxDepth.
func NewJSONReader(b []byte) *JSONReader { return newJSONReader(b, shared.depth()) }

func newJSONReader(b []byte, limit int) *JSONReader { return &JSONReader{b: b, limit: limit} }

func (r *JSONReader) space() {
	for r.i < len(r.b) {
		switch r.b[r.i] {
		case ' ', '\t', '\n', '\r':
			r.i++
		default:
			return
		}
	}
}

// kindName is what the next value in the text is, for an error to say.
func (r *JSONReader) kindName() string {
	if r.i >= len(r.b) {
		return "the end of the text"
	}
	switch c := r.b[r.i]; {
	case c == '"':
		return "a string"
	case c == '-' || (c >= '0' && c <= '9'):
		return "a number"
	case c == '{':
		return "an object"
	case c == '[':
		return "an array"
	case c == 't' || c == 'f':
		return "a boolean"
	case c == 'n':
		return "null"
	default:
		return fmt.Sprintf("%q", c)
	}
}

func (r *JSONReader) not(wanted string) error {
	return fmt.Errorf("expected %s and found %s at byte %d", wanted, r.kindName(), r.i)
}

// word reads the literal w when w is next.
func (r *JSONReader) word(w string) bool {
	if len(r.b)-r.i >= len(w) && string(r.b[r.i:r.i+len(w)]) == w {
		r.i += len(w)
		return true
	}
	return false
}

// punct reads the one character c, after any space.
func (r *JSONReader) punct(c byte, wanted string) error {
	r.space()
	if r.i < len(r.b) && r.b[r.i] == c {
		r.i++
		return nil
	}
	return r.not(wanted)
}

// open reads the opening of an array or an object, after any space. One past the limit is refused and not read.
func (r *JSONReader) open(c byte, wanted string) error {
	r.space()
	if r.i >= len(r.b) || r.b[r.i] != c {
		return r.not(wanted)
	}
	if r.depth >= r.limit {
		return &depthError{r.limit, r.i}
	}
	r.i++
	r.depth++
	return nil
}

// close reads the close of an array or an object, after any space.
func (r *JSONReader) close(c byte, wanted string) error {
	if err := r.punct(c, wanted); err != nil {
		return err
	}
	r.depth--
	return nil
}

// Null reads a null when a null is next, and says whether one was.
func (r *JSONReader) Null() bool {
	r.space()
	return r.word("null")
}

func (r *JSONReader) Bool() (bool, error) {
	r.space()
	if r.word("true") {
		return true, nil
	}
	if r.word("false") {
		return false, nil
	}
	return false, r.not("a boolean")
}

// number answers the text of the number that is next.
func (r *JSONReader) number() ([]byte, error) {
	r.space()
	start := r.i
	for r.i < len(r.b) {
		c := r.b[r.i]
		if (c >= '0' && c <= '9') || c == '-' || c == '+' || c == '.' || c == 'e' || c == 'E' {
			r.i++
			continue
		}
		break
	}
	if r.i == start {
		return nil, r.not("a number")
	}
	return r.b[start:r.i], nil
}

// Int reads an Int: a number with no fraction that an Int holds, from the number's digits.
func (r *JSONReader) Int() (int64, error) {
	text, err := r.number()
	if err != nil {
		return 0, err
	}
	i, err := strconv.ParseInt(string(text), 10, 64)
	if err != nil || !IsNum(text) { // ParseInt takes 007 and +5, which JSON does not
		return 0, fmt.Errorf("the number %s at byte %d is not an Int", text, r.i-len(text))
	}
	return i, nil
}

// raw reads a string and answers the bytes between its quotes as written, and whether a backslash is among
// them.
func (r *JSONReader) raw(wanted string) ([]byte, bool, error) {
	r.space()
	if r.i >= len(r.b) || r.b[r.i] != '"' {
		return nil, false, r.not(wanted)
	}
	start := r.i + 1
	escaped := false
	for i := start; i < len(r.b); i++ {
		switch c := r.b[i]; {
		case c == '"':
			r.i = i + 1
			return r.b[start:i], escaped, nil
		case c == '\\':
			escaped = true
			i++
		case c < 0x20:
			return nil, false, fmt.Errorf("a control character inside the string at byte %d", r.i)
		}
	}
	return nil, false, fmt.Errorf("the text ends inside the string at byte %d", r.i)
}

// unescape is raw with each backslash sequence replaced by what the sequence stands for. at: where the string
// is, for an error to say.
func unescape(raw []byte, at int) ([]byte, error) {
	out := make([]byte, 0, len(raw))
	for i := 0; i < len(raw); i++ {
		c := raw[i]
		if c != '\\' {
			out = append(out, c)
			continue
		}
		i++
		if i >= len(raw) {
			break
		}
		switch raw[i] {
		case '"', '\\', '/':
			out = append(out, raw[i])
		case 'n':
			out = append(out, '\n')
		case 'r':
			out = append(out, '\r')
		case 't':
			out = append(out, '\t')
		case 'b':
			out = append(out, '\b')
		case 'f':
			out = append(out, '\f')
		case 'u':
			unit, ok := hex4(raw, i+1)
			if !ok {
				return nil, fmt.Errorf(`a \u that four hex digits do not follow, in the string at byte %d`, at)
			}
			i += 4
			char := rune(unit)
			if utf16.IsSurrogate(char) {
				// the second half of a pair follows as its own \u
				if low, ok := hex4(raw, i+3); ok && i+2 < len(raw) && raw[i+1] == '\\' && raw[i+2] == 'u' {
					if pair := utf16.DecodeRune(char, rune(low)); pair != utf8.RuneError {
						char = pair
						i += 6
					}
				}
				if utf16.IsSurrogate(char) {
					char = utf8.RuneError
				}
			}
			out = utf8.AppendRune(out, char)
		default:
			return nil, fmt.Errorf(`\%c is not an escape, in the string at byte %d`, raw[i], at)
		}
	}
	return out, nil
}

// hex4 reads the four hex digits at raw[i:].
func hex4(raw []byte, i int) (uint16, bool) {
	if i < 0 || i+4 > len(raw) {
		return 0, false
	}
	var n uint16
	for _, c := range raw[i : i+4] {
		switch {
		case c >= '0' && c <= '9':
			n = n<<4 | uint16(c-'0')
		case c >= 'a' && c <= 'f':
			n = n<<4 | uint16(c-'a'+10)
		case c >= 'A' && c <= 'F':
			n = n<<4 | uint16(c-'A'+10)
		default:
			return 0, false
		}
	}
	return n, true
}

// text reads a string and answers what the string holds. The answer is the reader's own bytes when the string
// has no backslash: a caller that keeps the answer copies it.
func (r *JSONReader) text(wanted string) ([]byte, error) {
	at := r.i
	raw, escaped, err := r.raw(wanted)
	if err != nil || !escaped {
		return raw, err
	}
	return unescape(raw, at)
}

func (r *JSONReader) Str() (string, error) {
	text, err := r.text("a string")
	return string(text), err
}

// Bytes reads a string of base64.
func (r *JSONReader) Bytes() ([]byte, error) {
	at := r.i
	text, err := r.text("a string of base64")
	if err != nil {
		return nil, err
	}
	out := make([]byte, base64.StdEncoding.DecodedLen(len(text)))
	n, err := base64.StdEncoding.Decode(out, text)
	if err != nil {
		return nil, fmt.Errorf("the string at byte %d is not base64: %v", at, err)
	}
	return out[:n], nil
}

// ArrayOpen reads the opening of an array. ArrayMore is next, before each value.
func (r *JSONReader) ArrayOpen() error { return r.open('[', "an array") }

// ArrayMore says whether the array has another value, and reads up to that value: the comma before it, or the
// array's close when there is none. first: whether the value would be the array's first, which this sets false.
func (r *JSONReader) ArrayMore(first *bool) (bool, error) {
	return r.more(first, ']', "a value or the end of the array")
}

func (r *JSONReader) more(first *bool, closing byte, wanted string) (bool, error) {
	r.space()
	if r.i < len(r.b) && r.b[r.i] == closing {
		r.i++
		r.depth--
		return false, nil
	}
	if !*first {
		if r.i >= len(r.b) || r.b[r.i] != ',' {
			return false, r.not("a comma or " + string(closing))
		}
		r.i++
	}
	*first = false
	if r.i >= len(r.b) {
		return false, r.not(wanted)
	}
	return true, nil
}

// MapOpen reads the opening of a Map: a list of [key, value] pairs. MapMore is next.
func (r *JSONReader) MapOpen() error {
	return r.open('[', "a Map, which is a list of [key, value] pairs")
}

// MapMore says whether the Map has another pair, and reads up to that pair's key. The key is next, then
// PairValue, the value and PairEnd.
func (r *JSONReader) MapMore(first *bool) (bool, error) {
	more, err := r.more(first, ']', "a [key, value] pair or the end of the Map")
	if err != nil || !more {
		return false, err
	}
	return true, r.open('[', "a [key, value] pair")
}

// PairValue reads from a pair's key up to the pair's value.
func (r *JSONReader) PairValue() error { return r.punct(',', "a comma and the pair's value") }

// PairEnd reads the close of a pair.
func (r *JSONReader) PairEnd() error { return r.close(']', "the end of the pair: a key and a value") }

// ObjectOpen reads the opening of an object. Key is next, before each value.
func (r *JSONReader) ObjectOpen() error { return r.open('{', "an object") }

// name reads the next member's name and the colon, or the object's close.
func (r *JSONReader) name(first *bool) ([]byte, bool, error) {
	more, err := r.more(first, '}', "a name or the end of the object")
	if err != nil || !more {
		return nil, false, err
	}
	text, err := r.text("a name")
	if err != nil {
		return nil, false, err
	}
	if err := r.punct(':', "a colon"); err != nil {
		return nil, false, err
	}
	return text, true, nil
}

// Key reads the name of a record's next field, in lower case: a field's name is matched without regard to case.
// The answer is false at the object's close. The name is the reader's own bytes, good until the next Key: a
// generated ReadJSON switches on it. first: as ArrayMore's.
func (r *JSONReader) Key(first *bool) ([]byte, bool, error) {
	text, more, err := r.name(first)
	if err != nil || !more {
		return nil, more, err
	}
	r.written = text
	r.key = r.key[:0]
	for _, c := range text {
		if c >= 'A' && c <= 'Z' {
			c += 'a' - 'A'
		}
		r.key = append(r.key, c)
	}
	return r.key, true, nil
}

// Skip reads past one value of any kind: the value of a field the record does not have. The value is held to
// JSON's grammar, so text that is not JSON is refused wherever in a message the text is, and to the limit on how deep
// the message nests.
func (r *JSONReader) Skip() error { return r.skip(r.limit) }

// skip is Skip with a limit of its own.
func (r *JSONReader) skip(limit int) error {
	r.space()
	start := r.i
	if err := r.span(limit); err != nil {
		return err
	}
	if !json.Valid(r.b[start:r.i]) {
		return fmt.Errorf("the value at byte %d is not JSON", start)
	}
	return nil
}

// span reads to the end of one value by its brackets and quotes alone.
func (r *JSONReader) span(limit int) error {
	depth := 0
	for {
		r.space()
		if r.i >= len(r.b) {
			return r.not("a value")
		}
		switch c := r.b[r.i]; {
		case c == '{' || c == '[':
			if r.depth+depth >= limit {
				return &depthError{limit, r.i}
			}
			depth++
			r.i++
		case c == '}' || c == ']':
			if depth == 0 {
				return r.not("a value")
			}
			depth--
			r.i++
		case c == ',' || c == ':':
			if depth == 0 {
				return r.not("a value")
			}
			r.i++
		case c == '"':
			if _, _, err := r.raw("a string"); err != nil {
				return err
			}
		case c == '-' || (c >= '0' && c <= '9'):
			if _, err := r.number(); err != nil {
				return err
			}
		default:
			if !r.word("true") && !r.word("false") && !r.word("null") {
				return r.not("a value")
			}
		}
		if depth == 0 {
			return nil
		}
	}
}

// Done is an error when anything but space follows the message.
func (r *JSONReader) Done() error {
	r.space()
	if r.i != len(r.b) {
		return fmt.Errorf("%d bytes follow the end of the message, from byte %d", len(r.b)-r.i, r.i)
	}
	return nil
}

// JSONMissing is the error of an object that does not hold a field that has no default. path: the record and
// the field.
func JSONMissing(path string) error {
	return fmt.Errorf("%s: the field is missing and has no default", path)
}

// JSONTwice is the error of an object that holds one field twice: under one name, or under two that differ
// only in case.
func JSONTwice(path string) error {
	return fmt.Errorf("%s: the object holds the field twice", path)
}

// index is the place in names of the name or the index that is next. what: "a case" or "a member".
func (r *JSONReader) index(names []string, name string, what string) (int, error) {
	r.space()
	if r.i >= len(r.b) || r.b[r.i] != '"' {
		return 0, At(r.not(what+" by name"), name)
	}
	text, err := r.text("a name")
	if err != nil {
		return 0, At(err, name)
	}
	return nameIndex(text, names, name, what)
}

func nameIndex(text []byte, names []string, name string, what string) (int, error) {
	for i, known := range names {
		if strings.EqualFold(known, string(text)) {
			return i, nil
		}
	}
	return 0, fmt.Errorf("%s: %q is not %s of %s (%s)", name, text, what, name, strings.Join(names, ", "))
}

// Unknown is what a generated ReadJSON does with the name Key last answered when the record has no field of
// that name: the name and its value are read past when the reader passes unknown names over, and refused
// otherwise. record: the record. fields: the record's fields, for the error to list.
func (r *JSONReader) Unknown(record string, fields string) error {
	if r.PassUnknown {
		if err := r.Skip(); err != nil {
			return At(err, record)
		}
		return nil
	}
	return fmt.Errorf("%s: the text has the member %q, and %s has no field of that name: the fields of %s are %s", record, r.written, record, record, fields)
}

// Case reads the case of the enum `name`, whose cases have no fields: the case's name without regard to case.
// names: the cases in the order of their indexes.
func (r *JSONReader) Case(names []string, name string) (int, error) {
	return r.index(names, name, "a case")
}

// Tag reads which member of the union `name` is next, up to the value: {"name": . The value is next, and
// TagEnd after the value. names: the members in the order of their indexes.
func (r *JSONReader) Tag(names []string, name string) (int, error) {
	if err := r.open('{', "an object with one name, a member of "+name); err != nil {
		return 0, At(err, name)
	}
	first := true
	text, more, err := r.name(&first)
	if err != nil {
		return 0, At(err, name)
	}
	if !more {
		return 0, fmt.Errorf("%s: expected an object with one name, a member of %s, and found an empty object", name, name)
	}
	return nameIndex(text, names, name, "a member")
}

// TagEnd reads the close of what Tag opened.
func (r *JSONReader) TagEnd() error {
	return r.close('}', "the end of the object: one name and its value")
}

// CaseTag reads which case of the enum `name`, an enum with a case that has fields, is next:
//
//	the name alone              bare is true, and the case is read.
//	{"case": name, ...fields}   the member "case" is found wherever the object has it, and the reader is left at
//	                            the object's opening. The case's fields are read from there as a record, which
//	                            passes over "case"; CaseSkip reads past a case with none.
//
// names: the cases in the order of their indexes.
func (r *JSONReader) CaseTag(names []string, name string) (index int, bare bool, err error) {
	r.space()
	if r.i >= len(r.b) || r.b[r.i] != '{' {
		index, err = r.index(names, name, "a case")
		return index, true, err
	}
	if r.depth >= r.limit {
		return 0, false, At(&depthError{r.limit, r.i}, name)
	}
	open := r.i
	r.i++
	r.depth++
	first := true
	for {
		text, more, err := r.name(&first)
		if err != nil {
			return 0, false, At(err, name)
		}
		if !more {
			return 0, false, fmt.Errorf("%s: the object at byte %d has no member \"case\", which names a case of %s (%s)", name, open, name, strings.Join(names, ", "))
		}
		if strings.EqualFold(string(text), "case") {
			index, err := r.index(names, name, "a case")
			r.i = open
			r.depth--
			return index, false, err
		}
		// With no limit: what is passed over is read again as what it is, and may be a Json, whose inside has none.
		if err := r.skip(math.MaxInt); err != nil {
			return 0, false, At(err, name)
		}
	}
}

// CaseSkip reads past a case that has no fields and is written as an object all the same: {"case": "Ok"} is
// the case Ok.
func (r *JSONReader) CaseSkip(bare bool) error {
	if bare {
		return nil
	}
	return r.Skip()
}

// JSONNoValue is the error of an enum's case that has fields written as the name alone. path: the
// enum and the case.
func JSONNoValue(path string) error {
	return fmt.Errorf("%s: the case has fields, and the text has the case with none", path)
}
