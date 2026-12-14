package bench

import (
	"github.com/accur8/encode"
)

// The codec of Order, as a generator writes one: every value goes straight between the bytes and the struct.
// msgpack fields are in the order of the names: customer, id, lines, note, placed, priority, rush, status, tags.

func (m *Order) Append(b []byte) (_ []byte, err error) {
	b = encode.AppendArrayLen(b, 9)
	b = encode.AppendStr(b, m.Customer)
	b = encode.AppendStr(b, m.ID)
	b = encode.AppendArrayLen(b, len(m.Lines))
	for i := range m.Lines {
		l := &m.Lines[i]
		b = encode.AppendArrayLen(b, 3)
		b = encode.AppendInt(b, l.PriceCents)
		b = encode.AppendInt(b, l.Qty)
		b = encode.AppendStr(b, l.Sku)
	}
	if m.Note == nil {
		b = encode.AppendNil(b)
	} else {
		b = encode.AppendStr(b, *m.Note)
	}
	if b, err = encode.AppendTimestamp(b, m.Placed); err != nil {
		return nil, encode.At(err, "Order.placed")
	}
	b = encode.AppendInt(b, m.Priority)
	b = encode.AppendBool(b, m.Rush)
	b = encode.AppendInt(b, int64(m.Status))
	b = encode.AppendMapLen(b, len(m.Tags))
	for k, v := range m.Tags {
		b = encode.AppendStr(b, k)
		b = encode.AppendInt(b, v)
	}
	return b, nil
}

func (m *Order) Read(r *encode.Reader) error {
	var err error
	if err = r.Record(9, "Order"); err != nil {
		return err
	}
	if m.Customer, err = r.Str(); err != nil {
		return encode.At(err, "Order.customer")
	}
	if m.ID, err = r.Str(); err != nil {
		return encode.At(err, "Order.id")
	}
	n, err := r.ArrayLen()
	if err != nil {
		return encode.At(err, "Order.lines")
	}
	m.Lines = make([]Line, n)
	for i := range m.Lines {
		l := &m.Lines[i]
		if err = r.Record(3, "Line"); err != nil {
			return encode.At(err, "Order.lines")
		}
		if l.PriceCents, err = r.Int(); err != nil {
			return encode.At(err, "Line.priceCents")
		}
		if l.Qty, err = r.Int(); err != nil {
			return encode.At(err, "Line.qty")
		}
		if l.Sku, err = r.Str(); err != nil {
			return encode.At(err, "Line.sku")
		}
	}
	if r.Nil() {
		m.Note = nil
	} else {
		var s string
		if s, err = r.Str(); err != nil {
			return encode.At(err, "Order.note")
		}
		m.Note = &s
	}
	if m.Placed, err = r.Timestamp(); err != nil {
		return encode.At(err, "Order.placed")
	}
	if m.Priority, err = r.Int(); err != nil {
		return encode.At(err, "Order.priority")
	}
	if m.Rush, err = r.Bool(); err != nil {
		return encode.At(err, "Order.rush")
	}
	status, err := r.Int()
	if err != nil {
		return encode.At(err, "Order.status")
	}
	if status < 0 || status >= int64(len(statusNames)) {
		return encode.NoCase("Status", status, "a case")
	}
	m.Status = Status(status)
	if n, err = r.MapLen(); err != nil {
		return encode.At(err, "Order.tags")
	}
	m.Tags = make(map[string]int64, n)
	for i := 0; i < n; i++ {
		k, err := r.Str()
		if err != nil {
			return encode.At(err, "Order.tags")
		}
		if m.Tags[k], err = r.Int(); err != nil {
			return encode.At(err, "Order.tags")
		}
	}
	return nil
}

func (m *Order) AppendJSON(b []byte) (_ []byte, err error) {
	first := true
	b = append(b, '{')
	b = encode.AppendJSONStr(encode.AppendJSONField(b, &first, `"id":`), m.ID)
	b = encode.AppendJSONStr(encode.AppendJSONField(b, &first, `"customer":`), m.Customer)
	if b, err = encode.AppendJSONTimestamp(encode.AppendJSONField(b, &first, `"placed":`), m.Placed); err != nil {
		return nil, encode.At(err, "Order.placed")
	}
	b = encode.AppendJSONInt(encode.AppendJSONField(b, &first, `"priority":`), m.Priority)
	b = encode.AppendJSONBool(encode.AppendJSONField(b, &first, `"rush":`), m.Rush)
	b = encode.AppendJSONStr(encode.AppendJSONField(b, &first, `"status":`), statusNames[m.Status])
	b = encode.AppendJSONField(b, &first, `"note":`)
	if m.Note == nil {
		b = encode.AppendJSONNull(b)
	} else {
		b = encode.AppendJSONStr(b, *m.Note)
	}
	b = append(encode.AppendJSONField(b, &first, `"lines":`), '[')
	for i := range m.Lines {
		l := &m.Lines[i]
		if i > 0 {
			b = append(b, ',')
		}
		inner := true
		b = append(b, '{')
		b = encode.AppendJSONStr(encode.AppendJSONField(b, &inner, `"sku":`), l.Sku)
		b = encode.AppendJSONInt(encode.AppendJSONField(b, &inner, `"qty":`), l.Qty)
		b = encode.AppendJSONInt(encode.AppendJSONField(b, &inner, `"priceCents":`), l.PriceCents)
		b = append(b, '}')
	}
	b = append(b, ']')
	b = append(encode.AppendJSONField(b, &first, `"tags":`), '[')
	pair := true
	for k, v := range m.Tags {
		b = encode.AppendJSONPair(b, &pair)
		b = encode.AppendJSONStr(b, k)
		b = append(b, ',')
		b = encode.AppendJSONInt(b, v)
		b = append(b, ']')
	}
	b = append(b, ']')
	return append(b, '}'), nil
}

func (m *Order) ReadJSON(r *encode.JSONReader) error {
	var err error
	if err = r.ObjectOpen(); err != nil {
		return encode.At(err, "Order")
	}
	var seen [9]bool
	first := true
	for {
		key, more, err := r.Key(&first)
		if err != nil {
			return encode.At(err, "Order")
		}
		if !more {
			break
		}
		switch string(key) {
		case "id":
			seen[0] = true
			if m.ID, err = r.Str(); err != nil {
				return encode.At(err, "Order.id")
			}
		case "customer":
			seen[1] = true
			if m.Customer, err = r.Str(); err != nil {
				return encode.At(err, "Order.customer")
			}
		case "placed":
			seen[2] = true
			if m.Placed, err = r.Timestamp(); err != nil {
				return encode.At(err, "Order.placed")
			}
		case "priority":
			seen[3] = true
			if m.Priority, err = r.Int(); err != nil {
				return encode.At(err, "Order.priority")
			}
		case "rush":
			seen[4] = true
			if m.Rush, err = r.Bool(); err != nil {
				return encode.At(err, "Order.rush")
			}
		case "status":
			seen[5] = true
			i, err := r.Case(statusNames, "Status")
			if err != nil {
				return encode.At(err, "Order.status")
			}
			m.Status = Status(i)
		case "note":
			seen[6] = true
			if r.Null() {
				m.Note = nil
			} else {
				s, err := r.Str()
				if err != nil {
					return encode.At(err, "Order.note")
				}
				m.Note = &s
			}
		case "lines":
			seen[7] = true
			if err = r.ArrayOpen(); err != nil {
				return encode.At(err, "Order.lines")
			}
			m.Lines = m.Lines[:0]
			one := true
			for {
				more, err := r.ArrayMore(&one)
				if err != nil {
					return encode.At(err, "Order.lines")
				}
				if !more {
					break
				}
				var l Line
				if err = l.readJSON(r); err != nil {
					return encode.At(err, "Order.lines")
				}
				m.Lines = append(m.Lines, l)
			}
		case "tags":
			seen[8] = true
			if err = r.MapOpen(); err != nil {
				return encode.At(err, "Order.tags")
			}
			m.Tags = map[string]int64{}
			one := true
			for {
				more, err := r.MapMore(&one)
				if err != nil {
					return encode.At(err, "Order.tags")
				}
				if !more {
					break
				}
				k, err := r.Str()
				if err != nil {
					return encode.At(err, "Order.tags")
				}
				if err = r.PairValue(); err != nil {
					return encode.At(err, "Order.tags")
				}
				if m.Tags[k], err = r.Int(); err != nil {
					return encode.At(err, "Order.tags")
				}
				if err = r.PairEnd(); err != nil {
					return encode.At(err, "Order.tags")
				}
			}
		default:
			if err = r.Unknown("Order", "id, customer, placed, priority, rush, status, note, lines, tags"); err != nil {
				return err
			}
		}
	}
	for i, name := range []string{"id", "customer", "placed", "priority", "rush", "status", "", "lines", "tags"} {
		if !seen[i] && name != "" {
			return encode.JSONMissing("Order." + name)
		}
	}
	return nil
}

func (l *Line) readJSON(r *encode.JSONReader) error {
	var err error
	if err = r.ObjectOpen(); err != nil {
		return encode.At(err, "Line")
	}
	var seen [3]bool
	first := true
	for {
		key, more, err := r.Key(&first)
		if err != nil {
			return encode.At(err, "Line")
		}
		if !more {
			break
		}
		switch string(key) {
		case "sku":
			seen[0] = true
			if l.Sku, err = r.Str(); err != nil {
				return encode.At(err, "Line.sku")
			}
		case "qty":
			seen[1] = true
			if l.Qty, err = r.Int(); err != nil {
				return encode.At(err, "Line.qty")
			}
		case "pricecents":
			seen[2] = true
			if l.PriceCents, err = r.Int(); err != nil {
				return encode.At(err, "Line.priceCents")
			}
		default:
			if err = r.Unknown("Line", "sku, qty, priceCents"); err != nil {
				return err
			}
		}
	}
	for i, name := range []string{"sku", "qty", "priceCents"} {
		if !seen[i] {
			return encode.JSONMissing("Line." + name)
		}
	}
	return nil
}
