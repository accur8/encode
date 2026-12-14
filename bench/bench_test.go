package bench

import (
	"encoding/json"
	"reflect"
	"testing"
	"time"

	"github.com/accur8/encode"
	"github.com/accur8/encode/bench/orderpb"
	"google.golang.org/protobuf/proto"
)

func sample() *Order {
	note := "leave at the side door"
	o := &Order{
		ID: "ord_8f3a2c91d4", Customer: "Ada Lovelace", Placed: time.UnixMilli(1793111400123).UTC(),
		Priority: 3, Rush: true, Status: 1, Note: &note, Tags: map[string]int64{"gift": 1, "region": 44, "repeat": 7},
	}
	for i := 0; i < 8; i++ {
		o.Lines = append(o.Lines, Line{Sku: "SKU-" + string(rune('A'+i)) + "-1000", Qty: int64(i + 1), PriceCents: int64(1999 + 250*i)})
	}
	return o
}

func samplePB(o *Order) *orderpb.Order {
	p := &orderpb.Order{Id: o.ID, Customer: o.Customer, PlacedMillis: o.Placed.UnixMilli(), Priority: o.Priority,
		Rush: o.Rush, Status: orderpb.Status(o.Status), Note: o.Note, Tags: o.Tags}
	for _, l := range o.Lines {
		p.Lines = append(p.Lines, &orderpb.Line{Sku: l.Sku, Qty: l.Qty, PriceCents: l.PriceCents})
	}
	return p
}

func schema(tb testing.TB) *encode.Schema {
	s, err := encode.Compile(OrderDescriptor())
	if err != nil {
		tb.Fatal(err)
	}
	return s
}

// TestSameMessage: the codec written by hand and the Schema write the same bytes in both forms, and every
// reader reads the sample back.
func TestSameMessage(t *testing.T) {
	o, s := sample(), schema(t)
	// One tag: a Go map has no order, and the two writers must be held to one text.
	o.Tags = map[string]int64{"gift": 1}
	packed, text := mustAppend(o.Append(nil)), mustAppend(o.AppendJSON(nil))
	v, err := s.DecodeJSON(text, encode.RefuseUnknown)
	if err != nil {
		t.Fatal(err)
	}
	if got, err := s.Encode(v); err != nil || string(got) != string(packed) {
		t.Errorf("the Schema writes msgpack %x, %v; the codec writes %x", got, err, packed)
	}
	if got, err := s.EncodeJSON(v); err != nil || string(got) != string(text) {
		t.Errorf("the Schema writes JSON %s, %v; the codec writes %s", got, err, text)
	}
	var fromPacked, fromText Order
	r := encode.NewReader(packed)
	if err := fromPacked.Read(r); err != nil || r.Done() != nil || !reflect.DeepEqual(&fromPacked, o) {
		t.Errorf("msgpack read back %+v, %v", fromPacked, err)
	}
	jr := encode.NewJSONReader(text)
	if err := fromText.ReadJSON(jr); err != nil || jr.Done() != nil || !reflect.DeepEqual(&fromText, o) {
		t.Errorf("JSON read back %+v, %v", fromText, err)
	}
	t.Logf("msgpack %d bytes, JSON %d bytes", len(mustAppend(o.Append(nil))), len(text))
}

func BenchmarkEncode(b *testing.B) {
	o, s := sample(), schema(b)
	p := samplePB(o)
	v, err := s.Decode(mustAppend(o.Append(nil)))
	if err != nil {
		b.Fatal(err)
	}
	b.Run("encode-msgpack", func(b *testing.B) {
		b.ReportAllocs()
		buf := make([]byte, 0, 1024)
		for i := 0; i < b.N; i++ {
			if buf, err = o.Append(buf[:0]); err != nil {
				b.Fatal(err)
			}
		}
		b.SetBytes(int64(len(buf)))
	})
	b.Run("encode-json", func(b *testing.B) {
		b.ReportAllocs()
		buf := make([]byte, 0, 1024)
		for i := 0; i < b.N; i++ {
			if buf, err = o.AppendJSON(buf[:0]); err != nil {
				b.Fatal(err)
			}
		}
		b.SetBytes(int64(len(buf)))
	})
	b.Run("schema-msgpack", func(b *testing.B) {
		b.ReportAllocs()
		for i := 0; i < b.N; i++ {
			if _, err := s.Encode(v); err != nil {
				b.Fatal(err)
			}
		}
	})
	b.Run("schema-json", func(b *testing.B) {
		b.ReportAllocs()
		for i := 0; i < b.N; i++ {
			if _, err := s.EncodeJSON(v); err != nil {
				b.Fatal(err)
			}
		}
	})
	b.Run("protobuf", func(b *testing.B) {
		b.ReportAllocs()
		buf := make([]byte, 0, 1024)
		opts := proto.MarshalOptions{}
		for i := 0; i < b.N; i++ {
			buf, _ = opts.MarshalAppend(buf[:0], p)
		}
		b.SetBytes(int64(len(buf)))
	})
	b.Run("encoding-json", func(b *testing.B) {
		b.ReportAllocs()
		for i := 0; i < b.N; i++ {
			if _, err := json.Marshal(o); err != nil {
				b.Fatal(err)
			}
		}
	})
}

func BenchmarkDecode(b *testing.B) {
	o, s := sample(), schema(b)
	packed, text := mustAppend(o.Append(nil)), mustAppend(o.AppendJSON(nil))
	pb, _ := proto.Marshal(samplePB(o))
	std, _ := json.Marshal(o)
	b.Run("encode-msgpack", func(b *testing.B) {
		b.ReportAllocs()
		b.SetBytes(int64(len(packed)))
		for i := 0; i < b.N; i++ {
			var m Order
			if err := m.Read(encode.NewReader(packed)); err != nil {
				b.Fatal(err)
			}
		}
	})
	b.Run("encode-json", func(b *testing.B) {
		b.ReportAllocs()
		b.SetBytes(int64(len(text)))
		for i := 0; i < b.N; i++ {
			var m Order
			if err := m.ReadJSON(encode.NewJSONReader(text)); err != nil {
				b.Fatal(err)
			}
		}
	})
	b.Run("schema-msgpack", func(b *testing.B) {
		b.ReportAllocs()
		b.SetBytes(int64(len(packed)))
		for i := 0; i < b.N; i++ {
			if _, err := s.Decode(packed); err != nil {
				b.Fatal(err)
			}
		}
	})
	b.Run("schema-json", func(b *testing.B) {
		b.ReportAllocs()
		b.SetBytes(int64(len(text)))
		for i := 0; i < b.N; i++ {
			if _, err := s.DecodeJSON(text, encode.RefuseUnknown); err != nil {
				b.Fatal(err)
			}
		}
	})
	b.Run("protobuf", func(b *testing.B) {
		b.ReportAllocs()
		b.SetBytes(int64(len(pb)))
		for i := 0; i < b.N; i++ {
			var m orderpb.Order
			if err := proto.Unmarshal(pb, &m); err != nil {
				b.Fatal(err)
			}
		}
	})
	b.Run("encoding-json", func(b *testing.B) {
		b.ReportAllocs()
		b.SetBytes(int64(len(std)))
		for i := 0; i < b.N; i++ {
			var m Order
			if err := json.Unmarshal(std, &m); err != nil {
				b.Fatal(err)
			}
		}
	})
}

// mustAppend is the bytes an Append of the sample wrote: the sample is always written.
func mustAppend(b []byte, err error) []byte {
	if err != nil {
		panic(err)
	}
	return b
}
