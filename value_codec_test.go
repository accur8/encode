package encode

import (
	"strings"
	"testing"
)

// A ValueCodec reads and writes both forms by the descriptor, and has the descriptor's hash.
func TestValueCodecRoundTrip(t *testing.T) {
	c, err := ValueCodec("Order", []byte(orderWriterDescriptor))
	if err != nil {
		t.Fatal(err)
	}
	s, err := c.CompileDescriptor()
	if err != nil {
		t.Fatal(err)
	}
	if c.Schema != s.HashHex() {
		t.Fatalf("the codec's hash %s is not the descriptor's %s", c.Schema, s.HashHex())
	}
	const text = `{"id":"A1","note":null,"qty":2,"legacy":"x"}`
	v, err := c.DecodeJSON([]byte(text), false)
	if err != nil {
		t.Fatal(err)
	}
	b, err := c.Encode(v)
	if err != nil {
		t.Fatal(err)
	}
	back, err := c.Decode(b)
	if err != nil {
		t.Fatal(err)
	}
	out, err := c.EncodeJSON(back)
	if err != nil {
		t.Fatal(err)
	}
	if string(out) != text {
		t.Fatalf("got %s, want %s", out, text)
	}
	if _, err := c.DecodeJSON([]byte(`{"id":"A1","qty":2,"legacy":"x","extra":1}`), false); err == nil || !strings.Contains(err.Error(), "extra") {
		t.Fatalf("a member the record does not have is refused, naming it; got %v", err)
	}
}

func TestValueCodecRefusesABadDescriptor(t *testing.T) {
	if _, err := ValueCodec("Order", []byte(`{"types":[],"root":{"case":"Named","name":"Order"}}`)); err == nil || !strings.HasPrefix(err.Error(), "Order: the descriptor") {
		t.Fatalf("a descriptor naming a type it does not declare is refused; got %v", err)
	}
}
