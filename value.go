package encode

import (
	"fmt"
	"time"
)

// A Value is a value of a Schema's type, held with no generated code:
//
//	Str        string
//	Int        int64
//	Num        Num
//	Bool       bool
//	Bytes      []byte
//	Timestamp  Timestamp
//	Duration   Duration
//	Json       Json
//	Date       Date
//	Time       Time
//	Money      Money
//	null       nil
//	a list     []Value
//	a Map      []Entry, in the order read
//	a record   *Record
//	an enum    *CaseValue
//	a union    *MemberValue
//
// The Schema's readers answer these, and the Schema's writers take these and refuse anything else. This is the
// path of a test vector and of a tool; a generated codec reads a message straight into the message's own type.
type Value any

// Entry is one key and value of a Map.
type Entry struct {
	Key   Value
	Value Value
}

// Record is a record's fields, in the order the model declares them.
type Record struct {
	Fields []Value
}

// CaseValue is an enum's case: the case's index in the msgpack form, and the case's fields when the case has
// fields.
type CaseValue struct {
	Index  int
	Fields *Record
}

// MemberValue is a union's member: the member's index in the msgpack form, and the value.
type MemberValue struct {
	Index int
	Value Value
}

// DecodeJSON reads one value from JSON text. unknown: what the reader does with a name a record does not have.
func (s *Schema) DecodeJSON(text []byte, unknown UnknownFields) (Value, error) {
	return s.decodeJSON(text, unknown, shared.depth())
}

func (s *Schema) decodeJSON(text []byte, unknown UnknownFields, limit int) (Value, error) {
	r := newJSONReader(text, limit)
	r.PassUnknown = bool(unknown)
	v, err := s.root.readJSON(r)
	if err != nil {
		return nil, err
	}
	return v, r.Done()
}

// EncodeJSON is the value in the JSON form.
func (s *Schema) EncodeJSON(v Value) ([]byte, error) { return s.root.appendJSON(nil, v) }

// Decode reads one value from the msgpack form.
func (s *Schema) Decode(b []byte) (Value, error) { return s.decode(b, shared.depth()) }

func (s *Schema) decode(b []byte, limit int) (Value, error) {
	r := newReader(b, limit)
	v, err := s.root.read(r)
	if err != nil {
		return nil, err
	}
	return v, r.Done()
}

// Encode is the value in the msgpack form.
func (s *Schema) Encode(v Value) ([]byte, error) { return s.root.append(nil, v) }

// ValueCodec is a Codec of a Value by a descriptor in the JSON form (section 8): the codec of a message a process
// knows only by the message's descriptor, as generated code is the Codec of a struct. A server of an endpoint whose
// messages are declared at run time (an endpoint a checkpoint program publishes) holds one for the request and one
// for the response. name is the message's name, for an error to say. The codec's schema hash is the descriptor's.
func ValueCodec(name string, descriptor []byte) (Codec[Value], error) {
	d, err := ReadDescriptorJSON(descriptor)
	if err != nil {
		return Codec[Value]{}, fmt.Errorf("%s: the descriptor: %w", name, err)
	}
	s, err := Compile(d)
	if err != nil {
		return Codec[Value]{}, fmt.Errorf("%s: the descriptor: %w", name, err)
	}
	return Codec[Value]{
		Name:       name,
		Schema:     s.HashHex(),
		Append:     func(m *Value, b []byte) ([]byte, error) { return s.root.append(b, *m) },
		Read:       func(m *Value, r *Reader) (err error) { *m, err = s.root.read(r); return err },
		AppendJSON: func(m *Value, b []byte) ([]byte, error) { return s.root.appendJSON(b, *m) },
		ReadJSON:   func(m *Value, r *JSONReader) (err error) { *m, err = s.root.readJSON(r); return err },
		Descriptor: string(descriptor),
	}, nil
}

func notA(n *node, v Value) error {
	return fmt.Errorf("%s: the value is a %T, which is not how a %s is held", n.name, v, n.name)
}

// --- JSON ---

func (n *node) readJSON(r *JSONReader) (Value, error) {
	switch n.kind {
	case nPrim:
		switch n.prim {
		case TStr:
			return r.Str()
		case TInt:
			return r.Int()
		case TNum:
			return r.Num()
		case TBool:
			return r.Bool()
		case TBytes:
			return r.Bytes()
		case TTimestamp:
			return r.Timestamp()
		case TDuration:
			return r.Duration()
		case TJson:
			return r.Json()
		case TDate:
			return r.Date()
		case TTime:
			return r.Time()
		case TMoney:
			return r.Money()
		}
	case nNullable:
		if r.Null() {
			return nil, nil
		}
		return n.elem.readJSON(r)
	case nList:
		if err := r.ArrayOpen(); err != nil {
			return nil, err
		}
		list := []Value{}
		first := true
		for {
			more, err := r.ArrayMore(&first)
			if err != nil {
				return nil, err
			}
			if !more {
				return list, nil
			}
			v, err := n.elem.readJSON(r)
			if err != nil {
				return nil, At(err, fmt.Sprintf("[%d]", len(list)))
			}
			list = append(list, v)
		}
	case nMap:
		if err := r.MapOpen(); err != nil {
			return nil, err
		}
		entries := []Entry{}
		first := true
		for {
			more, err := r.MapMore(&first)
			if err != nil {
				return nil, err
			}
			if !more {
				return entries, nil
			}
			key, err := n.key.readJSON(r)
			if err != nil {
				return nil, err
			}
			if err := r.PairValue(); err != nil {
				return nil, err
			}
			value, err := n.elem.readJSON(r)
			if err != nil {
				return nil, At(err, fmt.Sprintf("[%v]", key))
			}
			if err := r.PairEnd(); err != nil {
				return nil, err
			}
			entries = append(entries, Entry{key, value})
		}
	case nRecord:
		return n.readJSONRecord(r, false)
	case nEnum:
		if !n.anyFields {
			i, err := r.Case(n.caseNames, n.name)
			if err != nil {
				return nil, err
			}
			return &CaseValue{Index: i}, nil
		}
		i, bare, err := r.CaseTag(n.caseNames, n.name)
		if err != nil {
			return nil, err
		}
		k := &n.cases[i]
		if k.record == nil {
			return &CaseValue{Index: i}, r.CaseSkip(bare)
		}
		if bare {
			return nil, JSONNoValue(k.record.name)
		}
		fields, err := k.record.readJSONRecord(r, true)
		if err != nil {
			return nil, err
		}
		return &CaseValue{Index: i, Fields: fields}, nil
	case nUnion:
		if n.nullable && r.Null() {
			return nil, nil
		}
		i, err := r.Tag(n.memberNames, n.name)
		if err != nil {
			return nil, err
		}
		v, err := n.members[i].readJSON(r)
		if err != nil {
			return nil, At(err, n.name)
		}
		return &MemberValue{Index: i, Value: v}, r.TagEnd()
	}
	return nil, fmt.Errorf("%s: not a type a reader reads", n.name)
}

// readJSONRecord reads an object as the record's fields. caseFields: the object is an enum's case, whose
// member "case" is not a field.
func (n *node) readJSONRecord(r *JSONReader, caseFields bool) (*Record, error) {
	if err := r.ObjectOpen(); err != nil {
		return nil, At(err, n.name)
	}
	level := r.depth
	if r.room != nil && !r.room.takes(len(n.fields), level) {
		return nil, errDefaults
	}
	values := make([]Value, len(n.fields))
	seen := make([]bool, len(n.fields))
	first := true
	for {
		key, more, err := r.Key(&first)
		if err != nil {
			return nil, At(err, n.name)
		}
		if !more {
			break
		}
		i, ok := n.byLower[string(key)]
		if !ok {
			if caseFields && string(key) == "case" {
				if err := r.Skip(); err != nil {
					return nil, At(err, n.name)
				}
				continue
			}
			if err := r.Unknown(n.name, n.fieldList); err != nil {
				return nil, err
			}
			continue
		}
		f := &n.fields[i]
		if seen[i] {
			return nil, JSONTwice(n.name + "." + f.name)
		}
		seen[i] = true
		if values[i], err = f.tpe.readJSON(r); err != nil {
			return nil, At(err, n.name+"."+f.name)
		}
	}
	for i := range n.fields {
		if seen[i] {
			continue
		}
		f := &n.fields[i]
		switch {
		case f.hasDefault:
			if r.room != nil && !r.room.takes(f.defSize, level+f.defDepth) {
				return nil, errDefaults
			}
			values[i] = f.def
		case f.tpe.kind == nNullable || (f.tpe.kind == nUnion && f.tpe.nullable):
		default:
			return nil, JSONMissing(n.name + "." + f.name)
		}
	}
	return &Record{Fields: values}, nil
}

func (n *node) appendJSON(b []byte, v Value) ([]byte, error) {
	switch n.kind {
	case nPrim:
		switch x := v.(type) {
		case string:
			if n.prim == TStr {
				return AppendJSONStr(b, x), nil
			}
		case int64:
			if n.prim == TInt {
				return AppendJSONInt(b, x), nil
			}
		case Num:
			if n.prim == TNum {
				return AppendJSONNum(b, x), nil
			}
		case bool:
			if n.prim == TBool {
				return AppendJSONBool(b, x), nil
			}
		case []byte:
			if n.prim == TBytes {
				return AppendJSONBytes(b, x), nil
			}
		case time.Time:
			if n.prim == TTimestamp {
				return AppendJSONTimestamp(b, x)
			}
		case time.Duration:
			if n.prim == TDuration {
				return AppendJSONDuration(b, x), nil
			}
		case Json:
			if n.prim == TJson {
				return AppendJSONJson(b, x), nil
			}
		case Date:
			if n.prim == TDate {
				return AppendJSONDate(b, x), nil
			}
		case Time:
			if n.prim == TTime {
				return AppendJSONTime(b, x), nil
			}
		case Money:
			if n.prim == TMoney {
				return AppendJSONMoney(b, x), nil
			}
		}
	case nNullable:
		if v == nil {
			return AppendJSONNull(b), nil
		}
		return n.elem.appendJSON(b, v)
	case nList:
		list, ok := v.([]Value)
		if !ok {
			break
		}
		b = append(b, '[')
		var err error
		for i, x := range list {
			if i > 0 {
				b = append(b, ',')
			}
			if b, err = n.elem.appendJSON(b, x); err != nil {
				return nil, At(err, fmt.Sprintf("[%d]", i))
			}
		}
		return append(b, ']'), nil
	case nMap:
		entries, ok := v.([]Entry)
		if !ok {
			break
		}
		b = append(b, '[')
		first := true
		var err error
		for _, e := range entries {
			b = AppendJSONPair(b, &first)
			if b, err = n.key.appendJSON(b, e.Key); err != nil {
				return nil, err
			}
			b = append(b, ',')
			if b, err = n.elem.appendJSON(b, e.Value); err != nil {
				return nil, At(err, fmt.Sprintf("[%v]", e.Key))
			}
			b = append(b, ']')
		}
		return append(b, ']'), nil
	case nRecord:
		rec, ok := v.(*Record)
		if !ok || rec == nil {
			break
		}
		return n.appendJSONRecord(b, rec)
	case nEnum:
		c, ok := v.(*CaseValue)
		if !ok || c == nil {
			break
		}
		k, err := n.caseOf(c)
		if err != nil {
			return nil, err
		}
		if k.record == nil {
			return AppendJSONStr(b, k.name), nil
		}
		b = AppendJSONCaseFields(b, k.name)
		at := len(b)
		if b, err = k.record.appendJSONRecord(b, c.Fields); err != nil {
			return nil, err
		}
		return AppendJSONCaseEnd(b, at), nil
	case nUnion:
		if v == nil && n.nullable {
			return AppendJSONNull(b), nil
		}
		m, ok := v.(*MemberValue)
		if !ok || m == nil {
			break
		}
		if m.Index < 0 || m.Index >= len(n.members) {
			return nil, NoCase(n.name, int64(m.Index), "a member")
		}
		b = AppendJSONTag(b, n.memberNames[m.Index])
		b, err := n.members[m.Index].appendJSON(b, m.Value)
		if err != nil {
			return nil, At(err, n.name)
		}
		return AppendJSONTagEnd(b), nil
	}
	return nil, notA(n, v)
}

// caseOf is the case a CaseValue holds, when the enum has the case and the fields are held as the case has
// them.
func (n *node) caseOf(c *CaseValue) (*nodeCase, error) {
	if c.Index < 0 || c.Index >= len(n.cases) {
		return nil, NoCase(n.name, int64(c.Index), "a case")
	}
	k := &n.cases[c.Index]
	if (k.record == nil) != (c.Fields == nil) {
		return nil, fmt.Errorf("%s.%s: the value and the case do not agree on whether the case has fields", n.name, k.name)
	}
	return k, nil
}

func (n *node) appendJSONRecord(b []byte, rec *Record) ([]byte, error) {
	if len(rec.Fields) != len(n.fields) {
		return nil, fmt.Errorf("%s: the value has %d fields and %s has %d", n.name, len(rec.Fields), n.name, len(n.fields))
	}
	b = append(b, '{')
	first := true
	var err error
	for i := range n.fields {
		f := &n.fields[i]
		b = AppendJSONField(b, &first, f.member)
		if b, err = f.tpe.appendJSON(b, rec.Fields[i]); err != nil {
			return nil, At(err, n.name+"."+f.name)
		}
	}
	return append(b, '}'), nil
}

// --- msgpack ---

func (n *node) read(r *Reader) (Value, error) {
	switch n.kind {
	case nPrim:
		switch n.prim {
		case TStr:
			return r.Str()
		case TInt:
			return r.Int()
		case TNum:
			return r.Num()
		case TBool:
			return r.Bool()
		case TBytes:
			return r.Bytes()
		case TTimestamp:
			return r.Timestamp()
		case TDuration:
			return r.Duration()
		case TJson:
			return r.Json()
		case TDate:
			return r.Date()
		case TTime:
			return r.Time()
		case TMoney:
			return r.Money()
		}
	case nNullable:
		if r.Nil() {
			return nil, nil
		}
		return n.elem.read(r)
	case nList:
		count, err := r.ArrayLen()
		if err != nil {
			return nil, err
		}
		list := make([]Value, 0, count)
		for i := 0; i < count; i++ {
			v, err := n.elem.read(r)
			if err != nil {
				return nil, At(err, fmt.Sprintf("[%d]", i))
			}
			list = append(list, v)
		}
		return list, nil
	case nMap:
		count, err := r.MapLen()
		if err != nil {
			return nil, err
		}
		entries := make([]Entry, 0, count)
		for i := 0; i < count; i++ {
			key, err := n.key.read(r)
			if err != nil {
				return nil, err
			}
			value, err := n.elem.read(r)
			if err != nil {
				return nil, At(err, fmt.Sprintf("[%v]", key))
			}
			entries = append(entries, Entry{key, value})
		}
		return entries, nil
	case nRecord:
		return n.readRecord(r)
	case nEnum:
		if !r.IsArray() {
			i, err := r.Int()
			if err != nil {
				return nil, At(err, n.name)
			}
			if i < 0 || i >= int64(len(n.cases)) || n.cases[i].record != nil {
				return nil, NoCase(n.name, i, "a case without fields")
			}
			return &CaseValue{Index: int(i)}, nil
		}
		i, err := r.Tagged()
		if err != nil {
			return nil, At(err, n.name)
		}
		if i < 0 || i >= int64(len(n.cases)) || n.cases[i].record == nil {
			return nil, NoCase(n.name, i, "a case with fields")
		}
		fields, err := n.cases[i].record.readRecord(r)
		if err != nil {
			return nil, err
		}
		return &CaseValue{Index: int(i), Fields: fields}, nil
	case nUnion:
		if n.nullable && r.Nil() {
			return nil, nil
		}
		i, err := r.Tagged()
		if err != nil {
			return nil, At(err, n.name)
		}
		if i < 0 || i >= int64(len(n.members)) {
			return nil, NoCase(n.name, i, "a member")
		}
		v, err := n.members[i].read(r)
		if err != nil {
			return nil, At(err, n.name)
		}
		return &MemberValue{Index: int(i), Value: v}, nil
	}
	return nil, fmt.Errorf("%s: not a type a reader reads", n.name)
}

func (n *node) readRecord(r *Reader) (*Record, error) {
	if err := r.Record(len(n.fields), n.name); err != nil {
		return nil, err
	}
	values := make([]Value, len(n.fields))
	for _, i := range n.wire {
		f := &n.fields[i]
		if f.hasDefault && r.Nil() {
			values[i] = f.def
			continue
		}
		var err error
		if values[i], err = f.tpe.read(r); err != nil {
			return nil, At(err, n.name+"."+f.name)
		}
	}
	return &Record{Fields: values}, nil
}

func (n *node) append(b []byte, v Value) ([]byte, error) {
	switch n.kind {
	case nPrim:
		switch x := v.(type) {
		case string:
			if n.prim == TStr {
				return AppendStr(b, x), nil
			}
		case int64:
			if n.prim == TInt {
				return AppendInt(b, x), nil
			}
		case Num:
			if n.prim == TNum {
				return AppendNum(b, x), nil
			}
		case bool:
			if n.prim == TBool {
				return AppendBool(b, x), nil
			}
		case []byte:
			if n.prim == TBytes {
				return AppendBytes(b, x), nil
			}
		case time.Time:
			if n.prim == TTimestamp {
				return AppendTimestamp(b, x)
			}
		case time.Duration:
			if n.prim == TDuration {
				return AppendDuration(b, x), nil
			}
		case Json:
			if n.prim == TJson {
				return AppendJson(b, x), nil
			}
		case Date:
			if n.prim == TDate {
				return AppendDate(b, x), nil
			}
		case Time:
			if n.prim == TTime {
				return AppendTime(b, x), nil
			}
		case Money:
			if n.prim == TMoney {
				return AppendMoney(b, x), nil
			}
		}
	case nNullable:
		if v == nil {
			return AppendNil(b), nil
		}
		return n.elem.append(b, v)
	case nList:
		list, ok := v.([]Value)
		if !ok {
			break
		}
		b = AppendArrayLen(b, len(list))
		var err error
		for i, x := range list {
			if b, err = n.elem.append(b, x); err != nil {
				return nil, At(err, fmt.Sprintf("[%d]", i))
			}
		}
		return b, nil
	case nMap:
		entries, ok := v.([]Entry)
		if !ok {
			break
		}
		b = AppendMapLen(b, len(entries))
		var err error
		for _, e := range entries {
			if b, err = n.key.append(b, e.Key); err != nil {
				return nil, err
			}
			if b, err = n.elem.append(b, e.Value); err != nil {
				return nil, At(err, fmt.Sprintf("[%v]", e.Key))
			}
		}
		return b, nil
	case nRecord:
		rec, ok := v.(*Record)
		if !ok || rec == nil {
			break
		}
		return n.appendRecord(b, rec)
	case nEnum:
		c, ok := v.(*CaseValue)
		if !ok || c == nil {
			break
		}
		k, err := n.caseOf(c)
		if err != nil {
			return nil, err
		}
		if k.record == nil {
			return AppendInt(b, int64(c.Index)), nil
		}
		b = AppendInt(AppendArrayLen(b, 2), int64(c.Index))
		return k.record.appendRecord(b, c.Fields)
	case nUnion:
		if v == nil && n.nullable {
			return AppendNil(b), nil
		}
		m, ok := v.(*MemberValue)
		if !ok || m == nil {
			break
		}
		if m.Index < 0 || m.Index >= len(n.members) {
			return nil, NoCase(n.name, int64(m.Index), "a member")
		}
		b = AppendInt(AppendArrayLen(b, 2), int64(m.Index))
		b, err := n.members[m.Index].append(b, m.Value)
		if err != nil {
			return nil, At(err, n.name)
		}
		return b, nil
	}
	return nil, notA(n, v)
}

func (n *node) appendRecord(b []byte, rec *Record) ([]byte, error) {
	if len(rec.Fields) != len(n.fields) {
		return nil, fmt.Errorf("%s: the value has %d fields and %s has %d", n.name, len(rec.Fields), n.name, len(n.fields))
	}
	b = AppendArrayLen(b, len(n.fields))
	var err error
	for _, i := range n.wire {
		f := &n.fields[i]
		if b, err = f.tpe.append(b, rec.Fields[i]); err != nil {
			return nil, At(err, n.name+"."+f.name)
		}
	}
	return b, nil
}
