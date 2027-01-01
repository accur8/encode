package encode

import (
	"crypto/sha256"
	"encoding/hex"
	"errors"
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
	// size is the bytes the schema is made from, its canonical text and its descriptor in JSON: what it takes to hold is
	// in proportion.
	size int
}

// maxOpenTypes is how many types may be open at once, a type being open while the types inside it are compiled or
// written: the compiler, the writer of the text and a transcoder's planner call themselves for each. The same in every
// library (spec/README.md, section 8).
const maxOpenTypes = 64

// maxTypeName is how many bytes long a declared type's name may be: the name is in the name of each list, Map and T? of
// the type, and of each of an enum's cases.
const maxTypeName = 256

// maxDescriptorDepth is how many levels deep a descriptor may nest as a message, in either form, and a default with each
// record in it filled, whatever the context's MaxDepth: a caller of a server sends a descriptor, and the libraries of the
// JVM read one on a thread's stack. Only a type written inside another nests a descriptor, as a list of lists does, and
// not one that is named: a descriptor with every type named is some 15 levels.
const maxDescriptorDepth = 100

var errOpenTypes = fmt.Errorf("the types nest deeper than the limit of %d", maxOpenTypes)

// errDefaults ends the reading of a default that has no room; pendingDefault.read words the refusal.
var errDefaults = errors.New("the schema's defaults are too long, or nest too deep")

// defaultsRead is what a schema's defaults may still come to while they are read, and how deep the one being read nests
// with each record in it filled.
type defaultsRead struct {
	left, deepest int
}

// takes counts size more, which nests to the level given, and says whether there was room.
func (d *defaultsRead) takes(size, level int) bool {
	d.left -= size
	d.deepest = max(d.deepest, level)
	return d.left >= 0 && d.deepest <= maxDescriptorDepth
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
	// defSize is what the default counts of the room for the schema's defaults, and defDepth how deep it nests
	// (pendingDefault.read).
	defSize, defDepth int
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
	// open is how many types are being compiled, each inside the one before.
	open int
}

type pendingDefault struct {
	field *nodeField
	text  Json
	path  string
}

// Compile checks a Descriptor and makes the Schema of the Descriptor's root. The schema is held to the MaxSchemaText of
// the shared context, Marshal.
func Compile(d *Descriptor) (*Schema, error) { return compile(d, shared.schemaText()) }

func compile(d *Descriptor, limit int) (*Schema, error) {
	c := &compiler{declared: map[string]*Declared{}, names: map[string]string{}, nodes: map[string]*node{}, resolving: map[string]bool{}}
	for i := range d.Types {
		t := &d.Types[i]
		if t.Name == "" {
			return nil, fmt.Errorf("the descriptor declares a type with no name")
		}
		if len(t.Name) > maxTypeName {
			return nil, fmt.Errorf("the descriptor declares a type with a name of %d bytes, and the limit is %d", len(t.Name), maxTypeName)
		}
		if !isName(t.Name, typeNameMarks) {
			return nil, fmt.Errorf("the descriptor declares a type named \"%s\", which is not a name: %s", t.Name, typeNameRule)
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
	room := defaultsRead{left: limit}
	for _, p := range c.defaults {
		if err := p.read(&room, limit); err != nil {
			return nil, err
		}
	}
	w := textWriter{limit: limit}
	if w.write(root); w.err != nil {
		return nil, At(w.err, root.name)
	}
	s := &Schema{root: root, text: w.b.String(), size: w.b.Len()}
	s.hash = sha256.Sum256([]byte(s.text))
	return s, nil
}

// read reads the default and takes its size from room, which is what the schema's defaults may still come to: the length
// of its text, one for each field of each record in it, and the size of each default that fills a field of those
// records. A default that fills another is held once and written each time, so the sizes can double from one default to
// the next.
func (p *pendingDefault) read(room *defaultsRead, limit int) error {
	before := room.left
	room.deepest = 0
	r := newJSONReader(p.text, maxDescriptorDepth)
	r.room = room
	var v Value
	var err error
	if room.takes(len(p.text), 0) {
		if v, err = p.field.tpe.readJSON(r); err == nil {
			err = r.Done()
		}
	}
	if room.left < 0 {
		return fmt.Errorf("%s: the schema's defaults are longer than the limit of %d, each record in them filled", p.path, limit)
	}
	if room.deepest > maxDescriptorDepth {
		return fmt.Errorf("%s: the default nests deeper than the limit of %d levels, each record in it filled", p.path, maxDescriptorDepth)
	}
	if err != nil {
		return fmt.Errorf("%s: the default %s: %w", p.path, p.text, err)
	}
	p.field.def = v
	p.field.defSize, p.field.defDepth = before-room.left, room.deepest
	return nil
}

const (
	nameRule     = "a name is a letter or _, then letters, digits and _"
	typeNameRule = "a type's name is a letter or _, then letters, digits and _ . $ -"
	// typeNameMarks are what a type's name may hold besides: checkpoint names a record of a program module.Record where two
	// modules have the record, and record$9 where the model gives it no name.
	typeNameMarks = ".$-"
)

// isName says whether a field or a case may have the name, or a type with typeNameMarks: what the checkpoint language
// takes for one. The
// canonical text writes a name as it is, so one that held the text's own punctuation would give two schemas one text, and
// one hash (spec/README.md, section 2).
func isName(s, marks string) bool {
	for i := 0; i < len(s); i++ {
		c := s[i]
		if !(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c == '_' || i > 0 && (c >= '0' && c <= '9' || strings.IndexByte(marks, c) >= 0)) {
			return false
		}
	}
	return s != ""
}

// compile makes the node of a type where the type is used.
func (c *compiler) compile(t *Type) (*node, error) {
	if c.open == maxOpenTypes {
		return nil, errOpenTypes
	}
	c.open++
	n, err := c.compileType(t)
	c.open--
	return n, err
}

func (c *compiler) compileType(t *Type) (*node, error) {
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
			if !isName(k.Name, "") {
				return nil, fmt.Errorf("%s: the case \"%s\" is not a name: %s", d.Name, k.Name, nameRule)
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
		if !isName(f.Name, "") {
			return fmt.Errorf("%s: the field \"%s\" is not a name: %s", n.name, f.Name, nameRule)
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

// textWriter writes the canonical text of a type. A type is written out at each place it is used, so the text can double
// with each type of a descriptor: nothing is written past the limit, and write goes no further once err is set.
type textWriter struct {
	b     strings.Builder
	limit int
	err   error
	// named holds the records and enums being written, outermost first, and open counts them and the types around them
	// that have no name.
	named []*node
	open  int
}

func (w *textWriter) put(s string) {
	if w.err != nil {
		return
	}
	if len(s) > w.limit-w.b.Len() {
		w.err = fmt.Errorf("the canonical text is longer than the limit of %d bytes", w.limit)
		return
	}
	w.b.WriteString(s)
}

func (w *textWriter) write(n *node) {
	if w.err != nil {
		return
	}
	if w.open == maxOpenTypes {
		w.err = errOpenTypes
		return
	}
	w.open++
	switch n.kind {
	case nPrim:
		w.put(strings.ToLower(typeWords[n.prim]))
	case nList:
		w.put("[")
		w.write(n.elem)
		w.put("]")
	case nMap:
		w.put("map[")
		w.write(n.key)
		w.put(",")
		w.write(n.elem)
		w.put("]")
	case nNullable:
		w.write(n.elem)
		w.put("|null")
	case nUnion:
		for i, m := range n.members {
			if w.err != nil {
				return
			}
			if i > 0 {
				w.put("|")
			}
			// A type over Str is a member by the type's own name.
			if m.kind != nPrim || !strings.EqualFold(n.memberNames[i], typeWords[m.prim]) {
				w.put(strings.ToLower(n.memberNames[i]))
				w.put("=")
			}
			w.write(m)
		}
		if n.nullable {
			w.put("|null")
		}
	case nRecord, nEnum:
		if out := outward(w.named, n); out >= 0 {
			w.put("^" + strconv.Itoa(out))
			break
		}
		w.named = append(w.named, n)
		if n.kind == nRecord {
			w.put("record{")
			w.fields(n)
		} else {
			w.put("enum{")
			for i, k := range n.cases {
				if w.err != nil {
					return
				}
				if i > 0 {
					w.put(",")
				}
				w.put(strings.ToLower(k.name))
				if k.record != nil {
					w.put("(")
					// A case's fields are not a record of their own in the text: ^n counts the enum.
					w.fields(k.record)
					w.put(")")
				}
			}
		}
		w.put("}")
		w.named = w.named[:len(w.named)-1]
	}
	w.open--
}

func (w *textWriter) fields(n *node) {
	for at, i := range n.wire {
		if w.err != nil {
			return
		}
		f := &n.fields[i]
		if at > 0 {
			w.put(",")
		}
		w.put(f.lower)
		if f.hasDefault {
			w.put("?")
		}
		w.put(":")
		w.write(f.tpe)
	}
}

// outward is how many of the open records and enums are inside n, which is the n of ^n, and -1 when n is not open.
func outward(open []*node, n *node) int {
	for i := len(open) - 1; i >= 0; i-- {
		if open[i] == n {
			return len(open) - 1 - i
		}
	}
	return -1
}
