package encode

import (
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"sort"
	"strconv"
	"strings"
)

// A Descriptor says all of a type (spec/README.md, section 8): what the canonical text says, and the three
// things the JSON form needs that the canonical text does not hold: a field's name as the model writes the
// name, the name of each member of a union, and the value of each default.
//
// A Descriptor is data. Compile makes the Schema that reads and writes values of the type.
type Descriptor struct {
	// Types are the records, the enums and the types over a carrier, each declared once.
	Types []Declared
	// Root is the type the Descriptor describes.
	Root Type
}

// Declared is one type of a Descriptor's Types, named where the type is used.
type Declared struct {
	Name string
	Is   Shape
}

type ShapeKind int

const (
	ShapeRecord ShapeKind = iota
	ShapeEnum
	// ShapeOver is a type of the model's own over a carrier: an opaque type, a named union.
	ShapeOver
)

// Shape is what a Declared is: a record's Fields, an enum's Cases, or the Carrier of a type over a carrier.
type Shape struct {
	Kind    ShapeKind
	Fields  []Field
	Cases   []Case
	Carrier Type
}

type TypeKind int

const (
	TStr TypeKind = iota
	TInt
	TNum
	TBool
	TBytes
	TTimestamp
	TDuration
	TJson
	TDate
	TTime
	TMoney
	TNull
	TList
	TMap
	TUnion
	TNamed
)

// typeWords are a TypeKind's name in a descriptor, in the order of the kinds. The first eleven in lower case are
// the kind's canonical text.
var typeWords = []string{"Str", "Int", "Num", "Bool", "Bytes", "Timestamp", "Duration", "Json", "Date", "Time", "Money", "Null", "List", "Map", "Union", "Named"}

// Type is a type where a type is used. Of: a list's element. Key and Value: a map's. Members: a union's.
// Name: the Declared a TNamed names.
type Type struct {
	Kind    TypeKind
	Of      *Type
	Key     *Type
	Value   *Type
	Members []Type
	Name    string
}

// Field is a field of a record or of an enum's case. Default is nil for a field that has none. Aliases are the
// names the field had before a rename (spec/README.md, section 12); they are not in the canonical text.
type Field struct {
	Name    string
	Type    Type
	Default *Default
	Aliases []string
}

// Default is a field's default: the value in the JSON form of the field's type.
type Default struct {
	Value Json
}

// Case is a case of an enum. HasFields: the case has fields, and Fields holds them.
type Case struct {
	Name      string
	HasFields bool
	Fields    []Field
}

// Schema reads and writes the values of one type with no generated code: the type's Descriptor, compiled.
type Schema struct {
	root *node
	text string
	hash [32]byte
}

// CanonicalText is the type's canonical text (spec/README.md, section 2).
func (s *Schema) CanonicalText() string { return s.text }

// Hash is the type's schema hash: the SHA-256 of the canonical text.
func (s *Schema) Hash() [32]byte { return s.hash }

// HashHex is the schema hash as 64 hex digits.
func (s *Schema) HashHex() string { return hex.EncodeToString(s.hash[:]) }

type nodeKind int

const (
	nPrim nodeKind = iota
	nList
	nMap
	nRecord
	nEnum
	nUnion
	// nNullable is T?: one type, or null.
	nNullable
)

// node is one type of a compiled Schema.
type node struct {
	kind nodeKind
	// name is what an error calls the type: the declared name, or the type's words.
	name string
	prim TypeKind // nPrim
	elem *node    // nList: the element. nMap: the value. nNullable: the type.
	key  *node    // nMap

	// nRecord. fields are in the order the model declares them, which is the order a JSON writer writes;
	// wire holds the fields' indexes in the order of the msgpack form.
	fields []nodeField
	wire   []int
	// byLower holds each field's names, its name and its aliases, in lower case.
	byLower   map[string]int
	fieldList string

	// nEnum. cases are in the order of the msgpack form's indexes.
	cases     []nodeCase
	caseNames []string
	anyFields bool

	// nUnion. members are the members that are not null, in the order of the msgpack form's indexes.
	members     []*node
	memberNames []string
	nullable    bool
}

type nodeField struct {
	name  string
	lower string
	// aliases are the field's aliases in lower case.
	aliases    []string
	member     string // the name as JSON, and the colon
	tpe        *node
	hasDefault bool
	def        Value
}

type nodeCase struct {
	name string
	// record holds the case's fields; nil for a case with none.
	record *node
}

type compiler struct {
	declared map[string]*Declared
	names    map[string]string // lower case to the name as declared
	nodes    map[string]*node
	// resolving holds the types over a carrier being resolved, to refuse one that is over itself.
	resolving map[string]bool
	defaults  []pendingDefault
}

type pendingDefault struct {
	field *nodeField
	text  Json
	path  string
}

// Compile checks a Descriptor and makes the Schema of the Descriptor's root.
func Compile(d *Descriptor) (*Schema, error) {
	c := &compiler{declared: map[string]*Declared{}, names: map[string]string{}, nodes: map[string]*node{}, resolving: map[string]bool{}}
	for i := range d.Types {
		t := &d.Types[i]
		if t.Name == "" {
			return nil, fmt.Errorf("the descriptor declares a type with no name")
		}
		lower := strings.ToLower(t.Name)
		if other, twice := c.names[lower]; twice {
			return nil, fmt.Errorf("the descriptor declares %s and %s, which are one name", other, t.Name)
		}
		for _, word := range typeWords {
			if strings.EqualFold(word, t.Name) {
				return nil, fmt.Errorf("the descriptor declares %s, which is a type's own word", t.Name)
			}
		}
		c.names[lower] = t.Name
		c.declared[lower] = t
	}
	root, err := c.compile(&d.Root)
	if err != nil {
		return nil, err
	}
	// A default is read by the field's own type, which is whole only now.
	for _, p := range c.defaults {
		r := newJSONReader(p.text, DefaultMaxDepth)
		v, err := p.field.tpe.readJSON(r)
		if err == nil {
			err = r.Done()
		}
		if err != nil {
			return nil, fmt.Errorf("%s: the default %s: %w", p.path, p.text, err)
		}
		p.field.def = v
	}
	var text strings.Builder
	if err := writeText(&text, root, nil); err != nil {
		return nil, err
	}
	s := &Schema{root: root, text: text.String()}
	s.hash = sha256.Sum256([]byte(s.text))
	return s, nil
}

func (c *compiler) compile(t *Type) (*node, error) {
	switch t.Kind {
	case TStr, TInt, TNum, TBool, TBytes, TTimestamp, TDuration, TJson, TDate, TTime, TMoney:
		return &node{kind: nPrim, prim: t.Kind, name: typeWords[t.Kind]}, nil
	case TNull:
		return nil, fmt.Errorf("Null is a type only as a member of a union")
	case TList:
		if t.Of == nil {
			return nil, fmt.Errorf("a List with no type of element")
		}
		elem, err := c.compile(t.Of)
		if err != nil {
			return nil, err
		}
		return &node{kind: nList, elem: elem, name: "[" + elem.name + "]"}, nil
	case TMap:
		if t.Key == nil || t.Value == nil {
			return nil, fmt.Errorf("a Map with no type of key or of value")
		}
		key, err := c.compile(t.Key)
		if err != nil {
			return nil, err
		}
		if key.kind != nPrim || (key.prim != TStr && key.prim != TInt) {
			return nil, fmt.Errorf("a Map's key is Str or Int, not %s", key.name)
		}
		value, err := c.compile(t.Value)
		if err != nil {
			return nil, err
		}
		return &node{kind: nMap, key: key, elem: value, name: "Map[" + key.name + ", " + value.name + "]"}, nil
	case TUnion:
		return c.compileUnion(t)
	case TNamed:
		return c.named(t.Name)
	}
	return nil, fmt.Errorf("%d is not a kind of type", t.Kind)
}

func (c *compiler) compileUnion(t *Type) (*node, error) {
	type member struct {
		name string
		node *node
	}
	var members []member
	nullable := false
	unnamed := ""
	seen := map[string]string{}
	for i := range t.Members {
		m := &t.Members[i]
		var name string
		switch m.Kind {
		case TNull:
			if nullable {
				return nil, fmt.Errorf("a union with Null twice")
			}
			nullable = true
			continue
		case TUnion:
			return nil, fmt.Errorf("a union is a member of a union only through a declared type")
		case TList, TMap:
			// No name: good as the one type of T?, and refused below among other members.
		case TNamed:
			name = c.names[strings.ToLower(m.Name)]
			if name == "" {
				name = m.Name
			}
		default:
			if int(m.Kind) >= len(typeWords) || m.Kind < 0 {
				return nil, fmt.Errorf("%d is not a kind of type", m.Kind)
			}
			name = typeWords[m.Kind]
		}
		n, err := c.compile(m)
		if err != nil {
			return nil, err
		}
		if n.kind == nUnion || n.kind == nNullable {
			return nil, fmt.Errorf("the member %s of a union is itself a union", name)
		}
		if name == "" {
			unnamed = n.name
		}
		lower := strings.ToLower(name)
		if other, twice := seen[lower]; twice {
			return nil, fmt.Errorf("a union with the members %s and %s, which are one name", other, name)
		}
		seen[lower] = name
		members = append(members, member{name, n})
	}
	switch {
	case len(members) == 0:
		return nil, fmt.Errorf("a union with no member that is not Null")
	case len(members) == 1 && !nullable:
		return nil, fmt.Errorf("a union of the one member %s", members[0].name)
	case len(members) == 1:
		return &node{kind: nNullable, elem: members[0].node, name: members[0].node.name + "?"}, nil
	}
	if unnamed != "" {
		return nil, fmt.Errorf("%s is a member of a union only through a declared type, which gives the member a name", unnamed)
	}
	sort.Slice(members, func(i, j int) bool { return strings.ToLower(members[i].name) < strings.ToLower(members[j].name) })
	u := &node{kind: nUnion, nullable: nullable}
	for _, m := range members {
		u.members = append(u.members, m.node)
		u.memberNames = append(u.memberNames, m.name)
	}
	u.name = strings.Join(u.memberNames, " | ")
	return u, nil
}

func (c *compiler) named(name string) (*node, error) {
	lower := strings.ToLower(name)
	if n, ok := c.nodes[lower]; ok {
		return n, nil
	}
	d, ok := c.declared[lower]
	if !ok {
		return nil, fmt.Errorf("the descriptor names the type %s and does not declare it", name)
	}
	switch d.Is.Kind {
	case ShapeOver:
		if c.resolving[lower] {
			return nil, fmt.Errorf("the type %s is over itself", d.Name)
		}
		c.resolving[lower] = true
		n, err := c.compile(&d.Is.Carrier)
		delete(c.resolving, lower)
		if err != nil {
			return nil, At(err, d.Name)
		}
		if n.kind == nUnion || n.kind == nNullable {
			// A union the model names is called by the name.
			named := *n
			named.name = d.Name
			n = &named
		}
		c.nodes[lower] = n
		return n, nil
	case ShapeRecord:
		n := &node{kind: nRecord, name: d.Name}
		c.nodes[lower] = n
		return n, c.fields(n, d.Is.Fields)
	case ShapeEnum:
		n := &node{kind: nEnum, name: d.Name}
		c.nodes[lower] = n
		if len(d.Is.Cases) == 0 {
			return nil, fmt.Errorf("%s: an enum with no case", d.Name)
		}
		seen := map[string]bool{}
		for i := range d.Is.Cases {
			k := &d.Is.Cases[i]
			lower := strings.ToLower(k.Name)
			if k.Name == "" || seen[lower] {
				return nil, fmt.Errorf("%s: the case %q is declared twice, or has no name", d.Name, k.Name)
			}
			seen[lower] = true
			nc := nodeCase{name: k.Name}
			if k.HasFields {
				if len(k.Fields) == 0 {
					return nil, fmt.Errorf("%s.%s: a case that has fields has one field at the least", d.Name, k.Name)
				}
				nc.record = &node{kind: nRecord, name: d.Name + "." + k.Name}
				if err := c.fields(nc.record, k.Fields); err != nil {
					return nil, err
				}
				n.anyFields = true
			}
			n.cases = append(n.cases, nc)
		}
		sort.Slice(n.cases, func(i, j int) bool { return strings.ToLower(n.cases[i].name) < strings.ToLower(n.cases[j].name) })
		for _, k := range n.cases {
			n.caseNames = append(n.caseNames, k.name)
		}
		return n, nil
	}
	return nil, fmt.Errorf("%s: %d is not a kind of declared type", d.Name, d.Is.Kind)
}

func (c *compiler) fields(n *node, fields []Field) error {
	n.byLower = map[string]int{}
	n.fields = make([]nodeField, len(fields))
	names := make([]string, len(fields))
	for i := range fields {
		f := &fields[i]
		lower := strings.ToLower(f.Name)
		if _, twice := n.byLower[lower]; twice || f.Name == "" {
			return fmt.Errorf("%s: the field %q is declared twice, or has no name", n.name, f.Name)
		}
		if lower == "case" {
			return fmt.Errorf("%s: case is not a field's name", n.name)
		}
		tpe, err := c.compile(&f.Type)
		if err != nil {
			return At(err, n.name+"."+f.Name)
		}
		n.byLower[lower] = i
		n.fields[i] = nodeField{name: f.Name, lower: lower, member: string(AppendJSONStr(nil, f.Name)) + ":", tpe: tpe}
		if f.Default != nil {
			n.fields[i].hasDefault = true
			c.defaults = append(c.defaults, pendingDefault{field: &n.fields[i], text: f.Default.Value, path: n.name + "." + f.Name})
		}
		names[i] = f.Name
		n.wire = append(n.wire, i)
	}
	// Every name is in byLower before the aliases, so an alias that is a later field's name is refused too.
	for i := range fields {
		f := &fields[i]
		for _, a := range f.Aliases {
			lower := strings.ToLower(a)
			if lower == "case" {
				return fmt.Errorf("%s: case is not a field's alias", n.name)
			}
			if _, taken := n.byLower[lower]; taken || a == "" {
				return fmt.Errorf("%s: the field %s's alias \"%s\" is already a name of a field of %s, or is empty", n.name, f.Name, a, n.name)
			}
			n.byLower[lower] = i
			n.fields[i].aliases = append(n.fields[i].aliases, lower)
		}
	}
	sort.Slice(n.wire, func(i, j int) bool { return n.fields[n.wire[i]].lower < n.fields[n.wire[j]].lower })
	n.fieldList = strings.Join(names, ", ")
	return nil
}

// writeText writes a node's canonical text. open holds the records and enums being written, outermost first.
func writeText(b *strings.Builder, n *node, open []*node) error {
	switch n.kind {
	case nPrim:
		b.WriteString(strings.ToLower(typeWords[n.prim]))
	case nList:
		b.WriteByte('[')
		if err := writeText(b, n.elem, open); err != nil {
			return err
		}
		b.WriteByte(']')
	case nMap:
		b.WriteString("map[")
		if err := writeText(b, n.key, open); err != nil {
			return err
		}
		b.WriteByte(',')
		if err := writeText(b, n.elem, open); err != nil {
			return err
		}
		b.WriteByte(']')
	case nNullable:
		if err := writeText(b, n.elem, open); err != nil {
			return err
		}
		b.WriteString("|null")
	case nUnion:
		for i, m := range n.members {
			if i > 0 {
				b.WriteByte('|')
			}
			if m.kind != nPrim {
				b.WriteString(strings.ToLower(n.memberNames[i]))
				b.WriteByte('=')
			} else if !strings.EqualFold(n.memberNames[i], typeWords[m.prim]) {
				// A type over Str is a member by the type's own name.
				b.WriteString(strings.ToLower(n.memberNames[i]))
				b.WriteByte('=')
			}
			if err := writeText(b, m, open); err != nil {
				return err
			}
		}
		if n.nullable {
			b.WriteString("|null")
		}
	case nRecord, nEnum:
		for i := len(open) - 1; i >= 0; i-- {
			if open[i] == n {
				b.WriteByte('^')
				b.WriteString(strconv.Itoa(len(open) - 1 - i))
				return nil
			}
		}
		open = append(open, n)
		if n.kind == nRecord {
			b.WriteString("record{")
			if err := writeFields(b, n, open); err != nil {
				return err
			}
			b.WriteByte('}')
			return nil
		}
		b.WriteString("enum{")
		for i, k := range n.cases {
			if i > 0 {
				b.WriteByte(',')
			}
			b.WriteString(strings.ToLower(k.name))
			if k.record != nil {
				b.WriteByte('(')
				// A case's fields are not a record of their own in the text: ^n counts the enum.
				if err := writeFields(b, k.record, open); err != nil {
					return err
				}
				b.WriteByte(')')
			}
		}
		b.WriteByte('}')
	}
	return nil
}

func writeFields(b *strings.Builder, n *node, open []*node) error {
	for at, i := range n.wire {
		f := &n.fields[i]
		if at > 0 {
			b.WriteByte(',')
		}
		b.WriteString(f.lower)
		if f.hasDefault {
			b.WriteByte('?')
		}
		b.WriteByte(':')
		if err := writeText(b, f.tpe, open); err != nil {
			return err
		}
	}
	return nil
}
