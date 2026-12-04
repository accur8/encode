package encode

import (
	"bytes"
	"math"
	"strings"
	"testing"
)

// TestIntRoundTrip: every Int reads back as written, at each edge between two msgpack integer forms.
func TestIntRoundTrip(t *testing.T) {
	for _, i := range []int64{0, 1, 127, 128, 255, 256, 65535, 65536, 1<<32 - 1, 1 << 32, math.MaxInt64,
		-1, -32, -33, -128, -129, -32768, -32769, math.MinInt32, math.MinInt32 - 1, math.MinInt64} {
		r := NewReader(AppendInt(nil, i))
		got, err := r.Int()
		if err != nil || got != i || r.Done() != nil {
			t.Fatalf("%d read back as %d (%v)", i, got, err)
		}
	}
}

// TestIntReadsEveryForm: an Int another writer wrote in a longer form than needed is read, and an unsigned value
// past the largest Int is refused.
func TestIntReadsEveryForm(t *testing.T) {
	for _, c := range []struct {
		b    []byte
		want int64
	}{
		{[]byte{0xcf, 0, 0, 0, 0, 0, 0, 0, 5}, 5},
		{[]byte{0xd3, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xfb}, -5},
		{[]byte{0xd0, 0xfb}, -5},
		{[]byte{0xd1, 0xff, 0xfb}, -5},
		{[]byte{0xd2, 0xff, 0xff, 0xff, 0xfb}, -5},
	} {
		got, err := NewReader(c.b).Int()
		if err != nil || got != c.want {
			t.Fatalf("% x read as %d (%v), want %d", c.b, got, err, c.want)
		}
	}
	_, err := NewReader([]byte{0xcf, 0x80, 0, 0, 0, 0, 0, 0, 0}).Int()
	if err == nil || !strings.Contains(err.Error(), "is past the largest Int") {
		t.Fatalf("an unsigned value past the largest Int should be refused; got %v", err)
	}
}

// TestStrAndBytesRoundTrip: at each length where the msgpack form changes.
func TestStrAndBytesRoundTrip(t *testing.T) {
	for _, n := range []int{0, 1, 31, 32, 255, 256, 65535, 65536} {
		s := strings.Repeat("x", n)
		r := NewReader(AppendBytes(AppendStr(nil, s), []byte(s)))
		gotS, err := r.Str()
		if err != nil || gotS != s {
			t.Fatalf("a string of %d bytes did not read back (%v)", n, err)
		}
		gotB, err := r.Bytes()
		if err != nil || !bytes.Equal(gotB, []byte(s)) || r.Done() != nil {
			t.Fatalf("%d bytes did not read back (%v)", n, err)
		}
	}
}

// TestArrayLen: the count reads back, and a count the message cannot back is refused before anything is
// allocated for the count.
func TestArrayLen(t *testing.T) {
	for _, n := range []int{0, 15, 16, 65535, 65536} {
		b := AppendArrayLen(nil, n)
		got, err := NewReader(append(b, make([]byte, n)...)).ArrayLen()
		if err != nil || got != n {
			t.Fatalf("an array of %d read back as %d (%v)", n, got, err)
		}
	}
	_, err := NewReader([]byte{0xdd, 0x7f, 0xff, 0xff, 0xff}).ArrayLen()
	if err == nil || err.Error() != "an array of 2147483647 values at byte 5, and the message has 0 bytes left" {
		t.Fatalf("got %v", err)
	}
}

// TestMapLen: the count reads back, and a count the message cannot back is refused: an entry is two bytes at
// the least.
func TestMapLen(t *testing.T) {
	for _, n := range []int{0, 15, 16, 65535, 65536} {
		b := AppendMapLen(nil, n)
		got, err := NewReader(append(b, make([]byte, 2*n)...)).MapLen()
		if err != nil || got != n {
			t.Fatalf("a map of %d read back as %d (%v)", n, got, err)
		}
	}
	_, err := NewReader([]byte{0x82, 0x00, 0x00, 0x00}).MapLen()
	if err == nil || err.Error() != "a map of 2 entries at byte 1, and the message has 3 bytes left" {
		t.Fatalf("got %v", err)
	}
	if _, err = NewReader([]byte{0x90}).MapLen(); err == nil || err.Error() != "expected a map and found an array at byte 0" {
		t.Fatalf("got %v", err)
	}
}

// TestTagged: [index, value] answers the index and leaves the value next.
func TestTagged(t *testing.T) {
	r := NewReader([]byte{0x92, 0x03, 0xc3})
	if r.IsArray() != true {
		t.Fatal("an array is next")
	}
	index, err := r.Tagged()
	if err != nil || index != 3 {
		t.Fatalf("got %d (%v)", index, err)
	}
	if v, err := r.Bool(); err != nil || !v || r.Done() != nil {
		t.Fatalf("the value did not follow the index (%v)", err)
	}
	if NewReader([]byte{0x03}).IsArray() || NewReader(nil).IsArray() {
		t.Fatal("an integer and the end of the message are not arrays")
	}
	if _, err = NewReader([]byte{0x91, 0x03}).Tagged(); err == nil || err.Error() != "expected an index and a value and found an array of 1 values at byte 0" {
		t.Fatalf("got %v", err)
	}
	if _, err = NewReader([]byte{0x92, 0xa1, 'x', 0xc3}).Tagged(); err == nil || err.Error() != "expected an integer and found a string at byte 1" {
		t.Fatalf("got %v", err)
	}
}

// TestWrongKind: the error names what the schema has, what the wire has, and where.
func TestWrongKind(t *testing.T) {
	r := NewReader(AppendStr(AppendBool(nil, true), "x"))
	if _, err := r.Int(); err == nil || err.Error() != "expected an integer and found a boolean at byte 0" {
		t.Fatalf("got %v", err)
	}
	if v, err := r.Bool(); err != nil || !v {
		t.Fatalf("got %v %v", v, err)
	}
	if _, err := r.Bytes(); err == nil || err.Error() != "expected bytes and found a string at byte 1" {
		t.Fatalf("got %v", err)
	}
	if r.Nil() {
		t.Fatal("a string is not nil")
	}
	if _, err := NewReader(nil).Str(); err == nil || err.Error() != "expected a string and found the end of the message at byte 0" {
		t.Fatalf("got %v", err)
	}
}
