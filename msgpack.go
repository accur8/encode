// Package encode is what a generated message codec runs on: the msgpack a codec writes and reads, and the
// Codec and Endpoint a generated package states for each message and endpoint. spec/README.md is the spec.
//
// The wire form of a value:
//
//	Str, Int, Bool   msgpack str, int, bool
//	Bytes            msgpack bin
//	null             msgpack nil
//	a list           msgpack array
//	a record         msgpack array of the record's fields, in the order of the fields' names in lower case
//	a Map            msgpack map
//	an enum's case   the case's index, the cases in the order of their names in lower case; a case with fields
//	                 is the array [index, the case's fields as a record]
//	a union          the array [index, value], the members in the order of their names in lower case
//	                 (spec/README.md, section 2)
//
// A field's name is not on the wire: the writer and the reader hold the same schema hash, which says they agree
// on the fields and their order.
package encode

import (
	"encoding/binary"
	"fmt"
	"math"
)

func AppendNil(b []byte) []byte { return append(b, 0xc0) }

func AppendBool(b []byte, v bool) []byte {
	if v {
		return append(b, 0xc3)
	}
	return append(b, 0xc2)
}

// AppendInt writes i in the shortest msgpack integer that holds i.
func AppendInt(b []byte, i int64) []byte {
	switch {
	case i >= -32 && i < 128:
		return append(b, byte(i))
	case i >= 0 && i < 1<<8:
		return append(b, 0xcc, byte(i))
	case i >= 0 && i < 1<<16:
		return append(b, 0xcd, byte(i>>8), byte(i))
	case i >= 0 && i < 1<<32:
		return append(b, 0xce, byte(i>>24), byte(i>>16), byte(i>>8), byte(i))
	case i < 0 && i >= math.MinInt8:
		return append(b, 0xd0, byte(i))
	case i < 0 && i >= math.MinInt16:
		return append(b, 0xd1, byte(i>>8), byte(i))
	case i < 0 && i >= math.MinInt32:
		return append(b, 0xd2, byte(i>>24), byte(i>>16), byte(i>>8), byte(i))
	default:
		return binary.BigEndian.AppendUint64(append(b, 0xd3), uint64(i))
	}
}

func AppendStr(b []byte, s string) []byte {
	n := len(s)
	switch {
	case n < 32:
		b = append(b, 0xa0|byte(n))
	case n < 1<<8:
		b = append(b, 0xd9, byte(n))
	case n < 1<<16:
		b = append(b, 0xda, byte(n>>8), byte(n))
	default:
		b = append(b, 0xdb, byte(n>>24), byte(n>>16), byte(n>>8), byte(n))
	}
	return append(b, s...)
}

func AppendBytes(b []byte, v []byte) []byte {
	n := len(v)
	switch {
	case n < 1<<8:
		b = append(b, 0xc4, byte(n))
	case n < 1<<16:
		b = append(b, 0xc5, byte(n>>8), byte(n))
	default:
		b = append(b, 0xc6, byte(n>>24), byte(n>>16), byte(n>>8), byte(n))
	}
	return append(b, v...)
}

// AppendArrayLen opens an array of n values: a list of n elements, or a record of n fields.
func AppendArrayLen(b []byte, n int) []byte {
	switch {
	case n < 16:
		return append(b, 0x90|byte(n))
	case n < 1<<16:
		return append(b, 0xdc, byte(n>>8), byte(n))
	default:
		return append(b, 0xdd, byte(n>>24), byte(n>>16), byte(n>>8), byte(n))
	}
}

// AppendMapLen opens a map of n entries: n keys, each followed by its value.
func AppendMapLen(b []byte, n int) []byte {
	switch {
	case n < 16:
		return append(b, 0x80|byte(n))
	case n < 1<<16:
		return append(b, 0xde, byte(n>>8), byte(n))
	default:
		return append(b, 0xdf, byte(n>>24), byte(n>>16), byte(n>>8), byte(n))
	}
}

// Reader reads the values of one message in the order the message's schema has them.
//
// The reader counts the arrays and maps that are open, by the values each has left, and refuses one that opens past
// the limit (MarshalConfig.MaxDepth): the code that calls a Reader calls itself for each level of a type that holds
// itself.
type Reader struct {
	b []byte
	i int
	// left is the values not read yet of the innermost container of outer and more. A value read takes one from left and
	// does nothing else, so left goes below zero when the container has ended and values after it have been read: each
	// of those is the container's around it. open puts that right, before the next container opens.
	left int
	// depth is how many containers are open, and limit how many may be. base is those of depth that were open around
	// this reader when it was made (inner), which it does not close.
	depth, base, limit int
	// outer and more hold left of each container around the innermost, the outermost first: more, those past outer.
	outer [8]int
	more  []int
	// held is the sum of outer and more: with left, every value the message still owes.
	held int
	// room is what the writer's defaults may still add to the message a transcoder rewrites; nil for any other reader.
	room *defaultsRoom
}

// NewReader is a Reader held to the shared context's MaxDepth.
func NewReader(b []byte) *Reader { return newReader(b, shared.depth()) }

func newReader(b []byte, limit int) *Reader { return &Reader{b: b, limit: limit} }

// inner is a Reader of b from i on, of a value that has depth containers open around it. They count toward the limit,
// and the Reader does not close them.
func (r *Reader) inner(b []byte, i int, depth int) *Reader {
	return &Reader{b: b, i: i, depth: depth, base: depth, limit: r.limit, room: r.room}
}

// open closes each container that has ended, and counts one of n values whose opening, at byte at, has been read. One
// past the limit is refused, and the reader is left at its opening. One is refused too when its values, with those
// every container around it still has to come, are more than the bytes left: a value is a byte at the least. Each
// count alone is held to the bytes left before open, and would let lists inside lists each claim the same bytes.
func (r *Reader) open(n, at int) error {
	left, depth := r.left, r.depth
	for left <= 0 && depth > r.base {
		depth--
		outer := *r.around(depth)
		left += outer
		r.held -= outer
	}
	if depth >= r.limit {
		r.left, r.depth = left, depth
		r.i = at
		return &depthError{r.limit, at}
	}
	left-- // the container is a value of the one around it, which stays open however few that one has left
	if n > 0 {
		if depth == r.base {
			left = 0 // no container is open, and the values read before this one are owed to none
		}
		if r.held += left; r.held+n > len(r.b)-r.i {
			return &owedError{r.held + n, r.i, len(r.b) - r.i}
		}
		*r.around(depth) = left
		depth++
		left = n
	}
	r.left, r.depth = left, depth
	return nil
}

// around is where left is held of the container around the one that is depth containers in.
func (r *Reader) around(depth int) *int {
	if at := uint(depth - r.base); at < uint(len(r.outer)) {
		return &r.outer[at]
	}
	return r.far(depth)
}

// far is around past outer, which is the rare message: apart, so that around is inlined.
func (r *Reader) far(depth int) *int {
	at := depth - r.base - len(r.outer)
	if at == len(r.more) {
		r.more = append(r.more, 0)
	}
	return &r.more[at]
}

// depthError is the error of an array, a map or an object that opens past the limit, in both forms.
type depthError struct{ limit, at int }

func (e *depthError) Error() string {
	return fmt.Sprintf("the message nests deeper than the limit of %d levels at byte %d", e.limit, e.at)
}

// owedError is the error of an array or a map that opens when the message cannot back its values and those still to come
// around it.
type owedError struct{ owed, at, left int }

func (e *owedError) Error() string {
	return fmt.Sprintf("%d values are still to come at byte %d, and the message has %d bytes left", e.owed, e.at, e.left)
}

// refused says whether err is open's, which says more than what was expected there.
func refused(err error) bool {
	switch err.(type) {
	case *depthError, *owedError:
		return true
	}
	return false
}

// kindName is what the next value on the wire is, for an error to say.
func (r *Reader) kindName() string {
	if r.i >= len(r.b) {
		return "the end of the message"
	}
	c := r.b[r.i]
	switch {
	case c < 0x80, c >= 0xe0, c >= 0xcc && c <= 0xd3:
		return "an integer"
	case c&0xf0 == 0x90, c == 0xdc, c == 0xdd:
		return "an array"
	case c&0xe0 == 0xa0, c >= 0xd9 && c <= 0xdb:
		return "a string"
	case c == 0xc0:
		return "nil"
	case c == 0xc2, c == 0xc3:
		return "a boolean"
	case c >= 0xc4 && c <= 0xc6:
		return "bytes"
	case c&0xf0 == 0x80, c == 0xde, c == 0xdf:
		return "a map"
	case c == 0xca, c == 0xcb:
		return "a float"
	}
	return fmt.Sprintf("the msgpack byte 0x%02x", c)
}

func (r *Reader) not(wanted string) error {
	return fmt.Errorf("expected %s and found %s at byte %d", wanted, r.kindName(), r.i)
}

// take answers the next n bytes, or false when the message ends first.
func (r *Reader) take(n int) ([]byte, bool) {
	if n < 0 || len(r.b)-r.i < n {
		return nil, false
	}
	out := r.b[r.i : r.i+n]
	r.i += n
	return out, true
}

// length reads a big-endian length of size bytes that follows the byte at r.i.
func (r *Reader) length(size int, wanted string) (int, error) {
	if len(r.b)-r.i < 1+size {
		return 0, fmt.Errorf("the message ends inside %s at byte %d", wanted, r.i)
	}
	n := 0
	for _, c := range r.b[r.i+1 : r.i+1+size] {
		n = n<<8 | int(c)
	}
	r.i += 1 + size
	return n, nil
}

// Nil reads a nil when a nil is next, and says whether one was.
func (r *Reader) Nil() bool {
	if r.i < len(r.b) && r.b[r.i] == 0xc0 {
		r.i++
		r.left--
		return true
	}
	return false
}

func (r *Reader) Bool() (bool, error) {
	if r.i < len(r.b) {
		switch r.b[r.i] {
		case 0xc2:
			r.i++
			r.left--
			return false, nil
		case 0xc3:
			r.i++
			r.left--
			return true, nil
		}
	}
	return false, r.not("a boolean")
}

// Int reads an integer written in any msgpack integer form. An unsigned value past the largest Int is refused.
func (r *Reader) Int() (int64, error) {
	if r.i >= len(r.b) {
		return 0, r.not("an integer")
	}
	c := r.b[r.i]
	switch {
	case c < 0x80:
		r.i++
		r.left--
		return int64(c), nil
	case c >= 0xe0:
		r.i++
		r.left--
		return int64(int8(c)), nil
	case c >= 0xcc && c <= 0xd3:
		size := 1 << ((c - 0xcc) & 3)
		if len(r.b)-r.i < 1+size {
			return 0, fmt.Errorf("the message ends inside an integer at byte %d", r.i)
		}
		raw := r.b[r.i+1 : r.i+1+size]
		var u uint64
		for _, x := range raw {
			u = u<<8 | uint64(x)
		}
		if c <= 0xcf {
			if u > math.MaxInt64 {
				return 0, fmt.Errorf("the integer %d at byte %d is past the largest Int", u, r.i)
			}
			r.i += 1 + size
			r.left--
			return int64(u), nil
		}
		r.i += 1 + size
		r.left--
		switch size {
		case 1:
			return int64(int8(u)), nil
		case 2:
			return int64(int16(u)), nil
		case 4:
			return int64(int32(u)), nil
		}
		return int64(u), nil
	}
	return 0, r.not("an integer")
}

func (r *Reader) Str() (string, error) {
	if r.i >= len(r.b) {
		return "", r.not("a string")
	}
	c := r.b[r.i]
	var n int
	var err error
	switch {
	case c&0xe0 == 0xa0:
		n = int(c & 0x1f)
		r.i++
	case c >= 0xd9 && c <= 0xdb:
		n, err = r.length(1<<(c-0xd9), "a string")
	default:
		return "", r.not("a string")
	}
	if err != nil {
		return "", err
	}
	raw, ok := r.take(n)
	if !ok {
		return "", fmt.Errorf("the message ends inside a string of %d bytes at byte %d", n, r.i)
	}
	r.left--
	return string(raw), nil
}

// Bytes reads a bin. The answer is a copy: the reader's buffer can be used again.
func (r *Reader) Bytes() ([]byte, error) {
	if r.i >= len(r.b) || r.b[r.i] < 0xc4 || r.b[r.i] > 0xc6 {
		return nil, r.not("bytes")
	}
	n, err := r.length(1<<(r.b[r.i]-0xc4), "bytes")
	if err != nil {
		return nil, err
	}
	raw, ok := r.take(n)
	if !ok {
		return nil, fmt.Errorf("the message ends inside %d bytes at byte %d", n, r.i)
	}
	r.left--
	return append(make([]byte, 0, n), raw...), nil
}

// ArrayLen reads the opening of an array and answers how many values the array holds. A count greater than the
// bytes left is refused, so a reader never allocates for a count the message cannot back.
func (r *Reader) ArrayLen() (int, error) {
	if r.i >= len(r.b) {
		return 0, r.not("an array")
	}
	at := r.i
	c := r.b[at]
	var n int
	var err error
	switch {
	case c&0xf0 == 0x90:
		n = int(c & 0x0f)
		r.i++
	case c == 0xdc:
		n, err = r.length(2, "an array")
	case c == 0xdd:
		n, err = r.length(4, "an array")
	default:
		return 0, r.not("an array")
	}
	if err != nil {
		return 0, err
	}
	if n > len(r.b)-r.i {
		return 0, fmt.Errorf("an array of %d values at byte %d, and the message has %d bytes left", n, r.i, len(r.b)-r.i)
	}
	if err := r.open(n, at); err != nil {
		return 0, err
	}
	return n, nil
}

// IsArray says whether an array is next. Nothing is read.
func (r *Reader) IsArray() bool {
	if r.i >= len(r.b) {
		return false
	}
	c := r.b[r.i]
	return c&0xf0 == 0x90 || c == 0xdc || c == 0xdd
}

// MapLen reads the opening of a map and answers how many entries the map holds. A count the bytes left cannot
// back (an entry is two bytes at the least) is refused.
func (r *Reader) MapLen() (int, error) {
	if r.i >= len(r.b) {
		return 0, r.not("a map")
	}
	at := r.i
	c := r.b[r.i]
	var n int
	var err error
	switch {
	case c&0xf0 == 0x80:
		n = int(c & 0x0f)
		r.i++
	case c == 0xde:
		n, err = r.length(2, "a map")
	case c == 0xdf:
		n, err = r.length(4, "a map")
	default:
		return 0, r.not("a map")
	}
	if err != nil {
		return 0, err
	}
	if n > (len(r.b)-r.i)/2 {
		return 0, fmt.Errorf("a map of %d entries at byte %d, and the message has %d bytes left", n, r.i, len(r.b)-r.i)
	}
	if err := r.open(2*n, at); err != nil {
		return 0, err
	}
	return n, nil
}

// Tagged reads the opening of an index with a value, [index, value], and answers the index: a union's member,
// or an enum's case that has fields. The value is next.
func (r *Reader) Tagged() (int64, error) {
	at := r.i
	n, err := r.ArrayLen()
	if err != nil {
		return 0, err
	}
	if n != 2 {
		return 0, fmt.Errorf("expected an index and a value and found an array of %d values at byte %d", n, at)
	}
	return r.Int()
}

// Record reads the opening of the record `name`, which has `fields` fields.
func (r *Reader) Record(fields int, name string) error {
	n, err := r.ArrayLen()
	if err != nil {
		return At(err, name)
	}
	if n != fields {
		return fmt.Errorf("%s: the record on the wire has %d fields and %s has %d", name, n, name, fields)
	}
	return nil
}

// Done is an error when bytes follow the message.
func (r *Reader) Done() error {
	if r.i != len(r.b) {
		return fmt.Errorf("%d bytes follow the end of the message", len(r.b)-r.i)
	}
	return nil
}

// At says where in a message an error was met: the record, then the fields down to the value.
func At(err error, where string) error { return fmt.Errorf("%s: %w", where, err) }

// NotACase is the error of writing an enum or a union that holds no case: `held` is what the Go value holds, an
// int for an enum whose cases have no fields.
func NotACase(name string, held any) error {
	switch n := held.(type) {
	case nil:
		return fmt.Errorf("%s: no case is set", name)
	case int:
		if n == 0 {
			return fmt.Errorf("%s: no case is set", name)
		}
		return fmt.Errorf("%s: %d is not a case of %s", name, n, name)
	}
	return fmt.Errorf("%s: %T is not a case of %s (a case is held as a value, not as a pointer)", name, held, name)
}

// NoCase is the error of reading an index the enum or union `name` has nothing at. what: "a case",
// "a case without fields", "a case with fields", "a member".
func NoCase(name string, index int64, what string) error {
	return fmt.Errorf("%s: the index %d is not %s of %s", name, index, what, name)
}
