package encode

import (
	"fmt"
	"strings"
	"sync"
)

// A Descriptor is itself a message (spec/README.md, section 8): a value of the type Descriptor, which
// descriptorOfDescriptor describes. A Descriptor is read and written by that type's Schema, in the JSON form
// and in the msgpack form, as any message is.

func named(name string) Type { return Type{Kind: TNamed, Name: name} }
func listOf(t Type) Type     { return Type{Kind: TList, Of: &t} }

// descriptorOfDescriptor is the Descriptor of the type Descriptor.
func descriptorOfDescriptor() *Descriptor {
	str := Type{Kind: TStr}
	bare := func(names ...string) []Case {
		var cases []Case
		for _, n := range names {
			cases = append(cases, Case{Name: n})
		}
		return cases
	}
	with := func(name string, fields ...Field) Case { return Case{Name: name, HasFields: true, Fields: fields} }
	return &Descriptor{
		Root: named("Descriptor"),
		Types: []Declared{
			{"Descriptor", Shape{Kind: ShapeRecord, Fields: []Field{
				{Name: "types", Type: listOf(named("Declared"))},
				{Name: "root", Type: named("Type")},
			}}},
			{"Declared", Shape{Kind: ShapeRecord, Fields: []Field{
				{Name: "name", Type: str},
				{Name: "is", Type: named("Shape")},
			}}},
			{"Shape", Shape{Kind: ShapeEnum, Cases: []Case{
				with("Record", Field{Name: "fields", Type: listOf(named("Field"))}),
				with("Enum", Field{Name: "cases", Type: listOf(named("Case"))}),
				with("Over", Field{Name: "carrier", Type: named("Type")}),
			}}},
			{"Type", Shape{Kind: ShapeEnum, Cases: append(
				bare(typeWords[:TList]...),
				with("List", Field{Name: "of", Type: named("Type")}),
				with("Map", Field{Name: "key", Type: named("Type")}, Field{Name: "value", Type: named("Type")}),
				with("Union", Field{Name: "members", Type: listOf(named("Type"))}),
				with("Named", Field{Name: "name", Type: str}),
			)}},
			{"Field", Shape{Kind: ShapeRecord, Fields: []Field{
				{Name: "name", Type: str},
				{Name: "type", Type: named("Type")},
				{Name: "default", Type: Type{Kind: TUnion, Members: []Type{named("Default"), {Kind: TNull}}}},
				{Name: "aliases", Type: Type{Kind: TUnion, Members: []Type{listOf(str), {Kind: TNull}}}},
			}}},
			{"Default", Shape{Kind: ShapeRecord, Fields: []Field{
				{Name: "value", Type: Type{Kind: TJson}},
			}}},
			{"Case", Shape{Kind: ShapeRecord, Fields: []Field{
				{Name: "name", Type: str},
				{Name: "fields", Type: Type{Kind: TUnion, Members: []Type{listOf(named("Field")), {Kind: TNull}}}},
			}}},
		},
	}
}

var descriptorSchema = sync.OnceValue(func() *Schema {
	// Under the default and not the shared context's setting: a program that sets a low one still reads descriptors.
	s, err := compile(descriptorOfDescriptor(), DefaultMaxSchemaText)
	if err != nil {
		panic("encode: the descriptor of Descriptor does not compile: " + err.Error())
	}
	return s
})

// DescriptorSchema is the Schema of the type Descriptor.
func DescriptorSchema() *Schema { return descriptorSchema() }

// ReadDescriptorJSON reads a Descriptor from the JSON form.
func ReadDescriptorJSON(text []byte) (*Descriptor, error) {
	v, err := DescriptorSchema().decodeJSON(text, RefuseUnknown, maxDescriptorDepth)
	if err != nil {
		return nil, err
	}
	return descriptorOf(v), nil
}

// ReadDescriptor reads a Descriptor from the msgpack form.
func ReadDescriptor(b []byte) (*Descriptor, error) {
	v, err := DescriptorSchema().decode(b, maxDescriptorDepth)
	if err != nil {
		return nil, err
	}
	return descriptorOf(v), nil
}

// JSON is the Descriptor in the JSON form.
func (d *Descriptor) JSON() ([]byte, error) {
	v, err := valueOfDescriptor(d)
	if err != nil {
		return nil, err
	}
	return DescriptorSchema().EncodeJSON(v)
}

// Msgpack is the Descriptor in the msgpack form.
func (d *Descriptor) Msgpack() ([]byte, error) {
	v, err := valueOfDescriptor(d)
	if err != nil {
		return nil, err
	}
	return DescriptorSchema().Encode(v)
}

// metaEnum is the enum `name` of the type Descriptor.
func metaEnum(name string) *node { return descriptorSchema().root.byName(name) }

// byName finds a declared record or enum under a node. The search is for descriptorOfDescriptor's own types.
func (n *node) byName(name string) *node {
	var found *node
	seen := map[*node]bool{}
	var walk func(n *node)
	walk = func(n *node) {
		if n == nil || seen[n] || found != nil {
			return
		}
		seen[n] = true
		if n.name == name {
			found = n
			return
		}
		walk(n.elem)
		walk(n.key)
		for i := range n.fields {
			walk(n.fields[i].tpe)
		}
		for i := range n.cases {
			walk(n.cases[i].record)
		}
		for _, m := range n.members {
			walk(m)
		}
	}
	walk(n)
	return found
}

func caseIndex(enum *node, name string) int {
	for i, known := range enum.caseNames {
		if known == name {
			return i
		}
	}
	panic("encode: " + enum.name + " has no case " + name)
}

// descriptorOf is the Descriptor a Value of the type Descriptor holds.
func descriptorOf(v Value) *Descriptor {
	rec := v.(*Record)
	d := &Descriptor{Root: typeOf(rec.Fields[1])}
	for _, x := range rec.Fields[0].([]Value) {
		t := x.(*Record)
		shape := t.Fields[1].(*CaseValue)
		decl := Declared{Name: t.Fields[0].(string)}
		switch metaEnum("Shape").caseNames[shape.Index] {
		case "Record":
			decl.Is = Shape{Kind: ShapeRecord, Fields: fieldsOf(shape.Fields.Fields[0])}
		case "Enum":
			decl.Is.Kind = ShapeEnum
			for _, c := range shape.Fields.Fields[0].([]Value) {
				k := c.(*Record)
				one := Case{Name: k.Fields[0].(string)}
				if k.Fields[1] != nil {
					one.HasFields = true
					one.Fields = fieldsOf(k.Fields[1])
				}
				decl.Is.Cases = append(decl.Is.Cases, one)
			}
		case "Over":
			decl.Is = Shape{Kind: ShapeOver, Carrier: typeOf(shape.Fields.Fields[0])}
		}
		d.Types = append(d.Types, decl)
	}
	return d
}

func fieldsOf(v Value) []Field {
	fields := []Field{}
	for _, x := range v.([]Value) {
		f := x.(*Record)
		field := Field{Name: f.Fields[0].(string), Type: typeOf(f.Fields[1])}
		if f.Fields[2] != nil {
			field.Default = &Default{Value: f.Fields[2].(*Record).Fields[0].(Json)}
		}
		if f.Fields[3] != nil {
			for _, a := range f.Fields[3].([]Value) {
				field.Aliases = append(field.Aliases, a.(string))
			}
		}
		fields = append(fields, field)
	}
	return fields
}

func typeOf(v Value) Type {
	c := v.(*CaseValue)
	word := metaEnum("Type").caseNames[c.Index]
	var t Type
	for kind, known := range typeWords {
		if known == word {
			t.Kind = TypeKind(kind)
		}
	}
	switch t.Kind {
	case TList:
		of := typeOf(c.Fields.Fields[0])
		t.Of = &of
	case TMap:
		key, value := typeOf(c.Fields.Fields[0]), typeOf(c.Fields.Fields[1])
		t.Key, t.Value = &key, &value
	case TUnion:
		for _, m := range c.Fields.Fields[0].([]Value) {
			t.Members = append(t.Members, typeOf(m))
		}
	case TNamed:
		t.Name = c.Fields.Fields[0].(string)
	}
	return t
}

// valueOfDescriptor is the Descriptor as a Value of the type Descriptor.
func valueOfDescriptor(d *Descriptor) (Value, error) {
	types := []Value{}
	for i := range d.Types {
		t := &d.Types[i]
		var shape *CaseValue
		switch t.Is.Kind {
		case ShapeRecord:
			fields, err := valueOfFields(t.Is.Fields)
			if err != nil {
				return nil, At(err, t.Name)
			}
			shape = &CaseValue{Index: caseIndex(metaEnum("Shape"), "Record"), Fields: &Record{[]Value{fields}}}
		case ShapeEnum:
			cases := []Value{}
			for j := range t.Is.Cases {
				k := &t.Is.Cases[j]
				var fields Value
				if k.HasFields {
					var err error
					if fields, err = valueOfFields(k.Fields); err != nil {
						return nil, At(err, t.Name+"."+k.Name)
					}
				}
				cases = append(cases, &Record{[]Value{k.Name, fields}})
			}
			shape = &CaseValue{Index: caseIndex(metaEnum("Shape"), "Enum"), Fields: &Record{[]Value{cases}}}
		case ShapeOver:
			carrier, err := valueOfType(&t.Is.Carrier)
			if err != nil {
				return nil, At(err, t.Name)
			}
			shape = &CaseValue{Index: caseIndex(metaEnum("Shape"), "Over"), Fields: &Record{[]Value{carrier}}}
		default:
			return nil, fmt.Errorf("%s: %d is not a kind of declared type", t.Name, t.Is.Kind)
		}
		types = append(types, &Record{[]Value{t.Name, shape}})
	}
	root, err := valueOfType(&d.Root)
	if err != nil {
		return nil, err
	}
	return &Record{[]Value{types, root}}, nil
}

func valueOfFields(fields []Field) (Value, error) {
	out := []Value{}
	for i := range fields {
		f := &fields[i]
		tpe, err := valueOfType(&f.Type)
		if err != nil {
			return nil, At(err, f.Name)
		}
		var def Value
		if f.Default != nil {
			def = &Record{[]Value{f.Default.Value}}
		}
		var aliases Value
		if len(f.Aliases) > 0 {
			list := make([]Value, len(f.Aliases))
			for j, a := range f.Aliases {
				list[j] = a
			}
			aliases = list
		}
		out = append(out, &Record{[]Value{f.Name, tpe, def, aliases}})
	}
	return out, nil
}

func valueOfType(t *Type) (Value, error) {
	if t == nil || t.Kind < 0 || int(t.Kind) >= len(typeWords) {
		return nil, fmt.Errorf("a type is missing, or is of no kind")
	}
	c := &CaseValue{Index: caseIndex(metaEnum("Type"), typeWords[t.Kind])}
	var fields []Value
	var err error
	sub := func(t *Type) Value {
		v, e := valueOfType(t)
		if e != nil && err == nil {
			err = e
		}
		return v
	}
	switch t.Kind {
	case TList:
		fields = []Value{sub(t.Of)}
	case TMap:
		fields = []Value{sub(t.Key), sub(t.Value)}
	case TUnion:
		members := []Value{}
		for i := range t.Members {
			members = append(members, sub(&t.Members[i]))
		}
		fields = []Value{members}
	case TNamed:
		fields = []Value{t.Name}
	}
	if err != nil {
		return nil, At(err, strings.ToLower(typeWords[t.Kind]))
	}
	if fields != nil {
		c.Fields = &Record{fields}
	}
	return c, nil
}
