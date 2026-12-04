// Package bench measures the Go library against encoding/json and protobuf on one message. The module is
// apart from the library's so the library takes on no dependency for a measurement.
package bench

import (
	"time"

	"github.com/accur8/encode"
)

// Order is the message measured. order_codec.go is the codec a generator writes for Order, written by hand.
type Order struct {
	ID       string           `json:"id"`
	Customer string           `json:"customer"`
	Placed   time.Time        `json:"placed"`
	Priority int64            `json:"priority"`
	Rush     bool             `json:"rush"`
	Status   Status           `json:"status"`
	Note     *string          `json:"note"`
	Lines    []Line           `json:"lines"`
	Tags     map[string]int64 `json:"tags"`
}

type Line struct {
	Sku        string `json:"sku"`
	Qty        int64  `json:"qty"`
	PriceCents int64  `json:"priceCents"`
}

// Status is an enum: the value is the case's index in the msgpack form (New, Paid, Shipped).
type Status int

var statusNames = []string{"New", "Paid", "Shipped"}

// OrderDescriptor is Order's descriptor, for the Schema's path.
func OrderDescriptor() *encode.Descriptor {
	str, i := encode.Type{Kind: encode.TStr}, encode.Type{Kind: encode.TInt}
	named := func(n string) encode.Type { return encode.Type{Kind: encode.TNamed, Name: n} }
	line := named("Line")
	return &encode.Descriptor{
		Root: named("Order"),
		Types: []encode.Declared{
			{Name: "Order", Is: encode.Shape{Kind: encode.ShapeRecord, Fields: []encode.Field{
				{Name: "id", Type: str},
				{Name: "customer", Type: str},
				{Name: "placed", Type: encode.Type{Kind: encode.TTimestamp}},
				{Name: "priority", Type: i},
				{Name: "rush", Type: encode.Type{Kind: encode.TBool}},
				{Name: "status", Type: named("Status")},
				{Name: "note", Type: encode.Type{Kind: encode.TUnion, Members: []encode.Type{str, {Kind: encode.TNull}}}},
				{Name: "lines", Type: encode.Type{Kind: encode.TList, Of: &line}},
				{Name: "tags", Type: encode.Type{Kind: encode.TMap, Key: &str, Value: &i}},
			}}},
			{Name: "Line", Is: encode.Shape{Kind: encode.ShapeRecord, Fields: []encode.Field{
				{Name: "sku", Type: str}, {Name: "qty", Type: i}, {Name: "priceCents", Type: i},
			}}},
			{Name: "Status", Is: encode.Shape{Kind: encode.ShapeEnum, Cases: []encode.Case{{Name: "New"}, {Name: "Paid"}, {Name: "Shipped"}}}},
		},
	}
}
