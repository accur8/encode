package encode

import (
	"fmt"
	"slices"
	"strings"
)

// A Transcoder rewrites a message written in the msgpack form of one schema, the writer's, into the msgpack form
// of another, the reader's (spec/README.md, section 10). The reader's generated code, or the reader's Schema,
// then reads the rewritten message as one written under the reader's own schema.
//
// NewTranscoder compares the two schemas once and refuses a pair it cannot rewrite, naming the type and the
// field. Transcode then follows that plan for each message:
//
//   - a field is matched by name, or by an alias on either side, so fields can be added, dropped, moved and
//     renamed under an alias;
//   - a field the reader has and the writer does not is given the reader's default, or null when the field is
//     nullable;
//   - a field the writer has and the reader does not is passed over;
//   - an enum's case and a union's member are matched by name, so cases and members can be added;
//   - a part whose canonical text is the same in both schemas is copied as bytes.
//
// What the plan refuses: a field the reader needs with no default and not nullable, a field whose type changed,
// and a field that was nullable for the writer and is not for the reader. What Transcode refuses, at the message:
// a case or a member the writer has and the reader does not, when the message holds one.
type Transcoder struct {
	writer, reader *Schema
	root           *plan
	same           bool
	// size is what the transcoder holds, in proportion: the sizes of the two schemas and of the plan.
	size int
}

// NewTranscoder makes the plan that rewrites messages of the writer's schema into the reader's. What the two schemas may
// take to compare goes by the MaxSchemaText of the shared context, Marshal.
func NewTranscoder(writer, reader *Schema) (*Transcoder, error) {
	return newTranscoder(writer, reader, shared.schemaText())
}

func newTranscoder(writer, reader *Schema, maxText int) (*Transcoder, error) {
	t := &Transcoder{writer: writer, reader: reader, size: writer.size + reader.size}
	if writer.hash == reader.hash {
		t.same = true
		return t, nil
	}
	p := &planner{plans: map[[2]*node]*plan{}, limit: planSteps * maxText, room: planSteps * maxText}
	root, err := p.plan(writer.root, reader.root)
	if err != nil {
		return nil, err
	}
	t.root = root
	t.size += p.parts * partSteps
	return t, nil
}

// Transcode rewrites one message of the writer's schema into the reader's. A message of two schemas with one
// hash is answered as it is.
func (t *Transcoder) Transcode(msg []byte) ([]byte, error) {
	return t.transcode(msg, shared.depth())
}

func (t *Transcoder) transcode(msg []byte, limit int) ([]byte, error) {
	if t.same {
		return msg, nil
	}
	r := newReader(msg, limit)
	most := defaultsBytes + defaultsPerByte*len(msg)
	r.room = &defaultsRoom{limit: most, left: most}
	out, err := t.root.run(r, make([]byte, 0, len(msg)))
	if err != nil {
		return nil, err
	}
	if err := r.Done(); err != nil {
		return nil, err
	}
	return out, nil
}

type planKind int

const (
	// pCopy: the two types are one on the wire; the value is copied as bytes.
	pCopy planKind = iota
	pNullable
	pList
	pMap
	pRecord
	pEnum
	pUnion
)

// plan is how one value of the writer's type becomes a value of the reader's type.
type plan struct {
	kind planKind
	// writer and reader are the two types, for an error to name.
	writer, reader *node
	// elem: pNullable's type, pList's element, pMap's value.
	elem *plan

	// pRecord: for each of the reader's fields in the order of the msgpack form, where its value comes from.
	fields       []fieldPlan
	writerFields int

	// pEnum and pUnion: for each of the writer's cases or members, the reader's, or -1 for none.
	to []int
	// pEnum: for each of the writer's cases, how the case's fields become the reader's case's fields; nil for a
	// case whose fields the reader's case does not have (fields are dropped) or for a case with no fields on
	// either side.
	cases []*plan
	// pUnion: for each of the writer's members, the plan to the reader's member.
	members []*plan
}

// fieldPlan is one field of the reader's record: the writer's field at position `from` in the writer's msgpack
// form, read by `plan`; or, with from -1, null, which the reader reads as the field's default or as null.
type fieldPlan struct {
	from int
	plan *plan
	// writerField: a writer may write nil for a field with a default, and Transcode then rewrites the writer's
	// default in its place.
	writerField *nodeField
	readerField *nodeField
}

// planSteps is how many steps two schemas may take to compare, for each byte their text may be long. A step is a type
// met or a byte of a name compared, and a part of the plan is partSteps of them. Each pair of types is compared apart
// from the others, and two schemas that hold themselves can have as many pairs as the one's types times the other's.
const (
	planSteps = 64
	partSteps = 32
)

// The writer's defaults that Transcode puts in the place of nils may come to defaultsBytes bytes in a message, and
// defaultsPerByte more for each byte of the message: a nil is one byte, and a default as long as the schema's text may
// be.
const (
	defaultsBytes   = 1 << 20
	defaultsPerByte = 16
)

// defaultsRoom is what the writer's defaults may come to in one message, and what is left of that.
type defaultsRoom struct{ limit, left int }

func (d *defaultsRoom) take(size int) error {
	if d.left -= size; d.left < 0 {
		return fmt.Errorf("the writer's defaults are longer than the limit of %d bytes in this message", d.limit)
	}
	return nil
}

type planner struct {
	plans map[[2]*node]*plan
	// limit is the steps the plan may take, and room those it has left.
	limit, room int
	// parts counts the plans, and the fields, the cases and the members in them.
	parts int
	// open is how many plans are being made, each inside the one before.
	open int
	// writer and reader hold the records and enums open in the two types being compared, outermost first, and comparing
	// counts them and the types around them that have no name. tooDeep: a type standing alone nests past maxOpenTypes.
	writer, reader []*node
	comparing      int
	tooDeep        bool
}

// same says whether two types have one canonical text, each standing alone: then they are one on the wire. Neither text
// is made, and the first difference ends the comparing, as no room for a step does.
func (p *planner) same(w, r *node) bool {
	p.room--
	if p.room < 0 || w.kind != r.kind {
		return false
	}
	if p.comparing == maxOpenTypes {
		p.tooDeep = true
		return false
	}
	p.comparing++
	same := p.sameKind(w, r)
	p.comparing--
	return same
}

func (p *planner) sameKind(w, r *node) bool {
	switch w.kind {
	case nPrim:
		return w.prim == r.prim
	case nList, nNullable:
		return p.same(w.elem, r.elem)
	case nMap:
		return p.same(w.key, r.key) && p.same(w.elem, r.elem)
	case nUnion:
		if w.nullable != r.nullable || len(w.members) != len(r.members) {
			return false
		}
		for i := range w.members {
			if !p.sameName(strings.ToLower(w.memberNames[i]), strings.ToLower(r.memberNames[i])) || !p.same(w.members[i], r.members[i]) {
				return false
			}
		}
		return true
	}
	at, other := outward(p.writer, w), outward(p.reader, r)
	if at >= 0 || other >= 0 {
		return at == other
	}
	p.writer, p.reader = append(p.writer, w), append(p.reader, r)
	var same bool
	if w.kind == nRecord {
		same = p.sameFields(w, r)
	} else {
		same = p.sameCases(w, r)
	}
	p.writer, p.reader = p.writer[:len(p.writer)-1], p.reader[:len(p.reader)-1]
	return same
}

func (p *planner) sameName(w, r string) bool {
	p.room -= len(w)
	return w == r
}

func (p *planner) sameFields(w, r *node) bool {
	if len(w.wire) != len(r.wire) {
		return false
	}
	for i := range w.wire {
		wf, rf := &w.fields[w.wire[i]], &r.fields[r.wire[i]]
		if wf.hasDefault != rf.hasDefault || !p.sameName(wf.lower, rf.lower) || !p.same(wf.tpe, rf.tpe) {
			return false
		}
	}
	return true
}

func (p *planner) sameCases(w, r *node) bool {
	if len(w.cases) != len(r.cases) {
		return false
	}
	for i := range w.cases {
		wk, rk := &w.cases[i], &r.cases[i]
		if (wk.record == nil) != (rk.record == nil) || !p.sameName(strings.ToLower(wk.name), strings.ToLower(rk.name)) {
			return false
		}
		if wk.record != nil && !p.sameFields(wk.record, rk.record) {
			return false
		}
	}
	return true
}

// takes counts a plan of so many parts, and refuses one there is no room for.
func (p *planner) takes(parts int) error {
	p.parts += parts
	p.room -= parts * partSteps
	if p.room < 0 {
		return fmt.Errorf("the two schemas take more than the limit of %d steps to compare", p.limit)
	}
	return nil
}

func describe(n *node) string {
	if n.kind == nPrim {
		return typeWords[n.prim]
	}
	return n.name
}

func (p *planner) plan(w, r *node) (*plan, error) {
	key := [2]*node{w, r}
	if pl, ok := p.plans[key]; ok {
		return pl, nil
	}
	same := p.same(w, r)
	if p.tooDeep {
		return nil, errOpenTypes
	}
	if err := p.takes(1 + len(w.byLower) + len(r.byLower) + len(w.cases) + len(r.cases) + len(w.members) + len(r.members)); err != nil {
		return nil, err
	}
	if same {
		pl := &plan{kind: pCopy, writer: w, reader: r}
		p.plans[key] = pl
		return pl, nil
	}
	if p.open == maxOpenTypes {
		return nil, errOpenTypes
	}
	// A plan is in the map before its parts are made, so a type that holds itself finds its own plan.
	pl := &plan{writer: w, reader: r}
	p.plans[key] = pl
	p.open++
	err := p.fill(pl, w, r)
	p.open--
	if err != nil {
		delete(p.plans, key)
		return nil, err
	}
	return pl, nil
}

func (p *planner) fill(pl *plan, w, r *node) error {
	changed := func() error {
		return fmt.Errorf("the writer's type is %s and the reader's is %s", describe(w), describe(r))
	}
	if r.kind == nNullable {
		if w.kind == nNullable {
			pl.kind = pNullable
			elem, err := p.plan(w.elem, r.elem)
			pl.elem = elem
			return err
		}
		// A type that is nullable for the reader and not for the writer: the writer's value as it is.
		pl.kind = pNullable
		elem, err := p.plan(w, r.elem)
		pl.elem = elem
		return err
	}
	if w.kind == nNullable {
		if nullable(r) {
			return changed()
		}
		return fmt.Errorf("the writer's type is %s, which may be null, and the reader's is %s, which may not", describe(w), describe(r))
	}
	if w.kind != r.kind {
		return changed()
	}
	switch w.kind {
	case nPrim:
		// Two prims of different texts are different prims.
		return changed()
	case nList:
		pl.kind = pList
		elem, err := p.plan(w.elem, r.elem)
		pl.elem = elem
		return err
	case nMap:
		if w.key.prim != r.key.prim {
			return changed()
		}
		pl.kind = pMap
		elem, err := p.plan(w.elem, r.elem)
		pl.elem = elem
		return err
	case nRecord:
		pl.kind = pRecord
		return p.fillRecord(pl, w, r)
	case nEnum:
		pl.kind = pEnum
		return p.fillEnum(pl, w, r)
	case nUnion:
		pl.kind = pUnion
		return p.fillUnion(pl, w, r)
	}
	return changed()
}

// nullable says whether a reader takes null for a value of the type.
func nullable(n *node) bool {
	return n.kind == nNullable || (n.kind == nUnion && n.nullable)
}

func (p *planner) fillRecord(pl *plan, w, r *node) error {
	// The writer's fields by each of their names, the name and the aliases, at their positions in the writer's
	// msgpack form. A record's names are distinct, so each name is one field's.
	position := map[string]int{}
	for at, i := range w.wire {
		position[w.fields[i].lower] = at
		for _, a := range w.fields[i].aliases {
			position[a] = at
		}
	}
	// claimed: for each of the writer's positions, the reader's field that matched the field there.
	claimed := map[int]*nodeField{}
	pl.writerFields = len(w.fields)
	for _, i := range r.wire {
		rf := &r.fields[i]
		// The writer's fields that share a name with rf (spec/README.md, section 12), in the writer's order.
		var matches []int
		for _, name := range append([]string{rf.lower}, rf.aliases...) {
			if j, ok := position[name]; ok && !slices.Contains(matches, j) {
				matches = append(matches, j)
			}
		}
		slices.Sort(matches)
		if len(matches) > 1 {
			return fmt.Errorf("%s: the reader's %s matches two of the writer's fields, %s and %s", r.name, rf.name, w.fields[w.wire[matches[0]]].name, w.fields[w.wire[matches[1]]].name)
		}
		if len(matches) == 0 {
			if rf.hasDefault || nullable(rf.tpe) {
				pl.fields = append(pl.fields, fieldPlan{from: -1, readerField: rf})
				continue
			}
			return fmt.Errorf("%s: the reader needs %s, the writer's schema has no %s, and %s has no default", r.name, rf.name, rf.name, rf.name)
		}
		at := matches[0]
		wf := &w.fields[w.wire[at]]
		if other, ok := claimed[at]; ok {
			return fmt.Errorf("%s: the writer's %s matches two of the reader's fields, %s and %s", r.name, wf.name, other.name, rf.name)
		}
		claimed[at] = rf
		fp, err := p.plan(wf.tpe, rf.tpe)
		if err != nil {
			return At(err, r.name+"."+rf.name)
		}
		pl.fields = append(pl.fields, fieldPlan{from: at, plan: fp, writerField: wf, readerField: rf})
	}
	return nil
}

func (p *planner) fillEnum(pl *plan, w, r *node) error {
	byName := map[string]int{}
	for i, k := range r.cases {
		byName[strings.ToLower(k.name)] = i
	}
	pl.to = make([]int, len(w.cases))
	pl.cases = make([]*plan, len(w.cases))
	// A case's fields are not a type of their own: the plan of them is not counted as open beside the enum's.
	p.open--
	defer func() { p.open++ }()
	for i, k := range w.cases {
		j, ok := byName[strings.ToLower(k.name)]
		if !ok {
			pl.to[i] = -1
			continue
		}
		pl.to[i] = j
		rk := r.cases[j]
		switch {
		case rk.record == nil:
			// The reader's case has no fields: the writer's fields, if any, are dropped.
		case k.record == nil:
			// The reader's case has fields and the writer's has none: each of the reader's fields is given its
			// default or null.
			cp, err := p.plan(&node{kind: nRecord, name: w.name + "." + k.name, byLower: map[string]int{}}, rk.record)
			if err != nil {
				return err
			}
			pl.cases[i] = cp
		default:
			cp, err := p.plan(k.record, rk.record)
			if err != nil {
				return err
			}
			pl.cases[i] = cp
		}
	}
	return nil
}

func (p *planner) fillUnion(pl *plan, w, r *node) error {
	if w.nullable && !r.nullable {
		return fmt.Errorf("the writer's type is %s, which may be null, and the reader's is %s, which may not", describe(w), describe(r))
	}
	byName := map[string]int{}
	for i, name := range r.memberNames {
		byName[strings.ToLower(name)] = i
	}
	pl.to = make([]int, len(w.members))
	pl.members = make([]*plan, len(w.members))
	for i, name := range w.memberNames {
		j, ok := byName[strings.ToLower(name)]
		if !ok {
			pl.to[i] = -1
			continue
		}
		mp, err := p.plan(w.members[i], r.members[j])
		if err != nil {
			return At(err, r.name+"."+r.memberNames[j])
		}
		pl.to[i] = j
		pl.members[i] = mp
	}
	return nil
}

// run reads one value of the writer's type from rd and appends the reader's form of the value to b.
func (pl *plan) run(rd *Reader, b []byte) ([]byte, error) {
	switch pl.kind {
	case pCopy:
		start := rd.i
		if err := rd.Skip(); err != nil {
			return nil, At(err, describe(pl.writer))
		}
		return append(b, rd.b[start:rd.i]...), nil
	case pNullable:
		if rd.Nil() {
			return AppendNil(b), nil
		}
		return pl.elem.run(rd, b)
	case pList:
		count, err := rd.ArrayLen()
		if err != nil {
			return nil, At(err, describe(pl.writer))
		}
		b = AppendArrayLen(b, count)
		for i := 0; i < count; i++ {
			if b, err = pl.elem.run(rd, b); err != nil {
				return nil, At(err, fmt.Sprintf("[%d]", i))
			}
		}
		return b, nil
	case pMap:
		count, err := rd.MapLen()
		if err != nil {
			return nil, At(err, describe(pl.writer))
		}
		b = AppendMapLen(b, count)
		for i := 0; i < count; i++ {
			start := rd.i
			if err := rd.Skip(); err != nil {
				return nil, err
			}
			b = append(b, rd.b[start:rd.i]...)
			if b, err = pl.elem.run(rd, b); err != nil {
				return nil, At(err, fmt.Sprintf("[%d]", i))
			}
		}
		return b, nil
	case pRecord:
		return pl.runRecord(rd, b)
	case pEnum:
		return pl.runEnum(rd, b)
	case pUnion:
		return pl.runUnion(rd, b)
	}
	return nil, fmt.Errorf("%s: not a plan a transcoder runs", describe(pl.reader))
}

func (pl *plan) runRecord(rd *Reader, b []byte) ([]byte, error) {
	if err := rd.Record(pl.writerFields, pl.writer.name); err != nil {
		return nil, err
	}
	depth := rd.depth
	// Where each of the writer's fields starts: the reader's order is not the writer's.
	starts := make([]int, pl.writerFields)
	for i := range starts {
		starts[i] = rd.i
		if err := rd.Skip(); err != nil {
			return nil, At(err, pl.writer.name+"."+pl.writer.fields[pl.writer.wire[i]].name)
		}
	}
	end := rd.i
	b = AppendArrayLen(b, len(pl.fields))
	for _, f := range pl.fields {
		if f.from < 0 {
			b = AppendNil(b)
			continue
		}
		// A reader of its own at the field's place, as deep as the field is: rd has read past the whole record.
		field := rd.inner(rd.b, starts[f.from], depth)
		if f.writerField.hasDefault && field.Nil() {
			// A nil for a field with a default is the writer's default (spec/README.md, section 3), which may
			// not be the reader's: the writer's default, in the writer's form, is rewritten in its place.
			def, err := f.writerField.tpe.append(nil, f.writerField.def)
			if err == nil {
				err = rd.room.take(len(def))
			}
			if err != nil {
				return nil, At(err, pl.reader.name+"."+f.readerField.name)
			}
			field = rd.inner(def, 0, depth)
		}
		var err error
		if b, err = f.plan.run(field, b); err != nil {
			return nil, At(err, pl.reader.name+"."+f.readerField.name)
		}
	}
	rd.i = end
	return b, nil
}

func (pl *plan) runEnum(rd *Reader, b []byte) ([]byte, error) {
	w := pl.writer
	tagged := rd.IsArray()
	var i int64
	var err error
	if tagged {
		i, err = rd.Tagged()
	} else {
		i, err = rd.Int()
	}
	if err != nil {
		return nil, At(err, w.name)
	}
	if i < 0 || i >= int64(len(w.cases)) || (w.cases[i].record != nil) != tagged {
		what := "a case without fields"
		if tagged {
			what = "a case with fields"
		}
		return nil, NoCase(w.name, i, what)
	}
	j := pl.to[i]
	if j < 0 {
		return nil, fmt.Errorf("%s: the writer's case %s is not a case of the reader's %s", w.name, w.cases[i].name, pl.reader.name)
	}
	rk := pl.reader.cases[j]
	if rk.record == nil {
		if tagged {
			if err := rd.Skip(); err != nil {
				return nil, At(err, w.name+"."+w.cases[i].name)
			}
		}
		return AppendInt(b, int64(j)), nil
	}
	b = AppendInt(AppendArrayLen(b, 2), int64(j))
	if tagged {
		return pl.cases[i].run(rd, b)
	}
	// The writer's case has no fields: an empty record stands for them, which is not the message's and is no level of
	// it.
	return pl.cases[i].run(NewReader([]byte{0x90}), b)
}

func (pl *plan) runUnion(rd *Reader, b []byte) ([]byte, error) {
	w := pl.writer
	if w.nullable && rd.Nil() {
		return AppendNil(b), nil
	}
	i, err := rd.Tagged()
	if err != nil {
		return nil, At(err, w.name)
	}
	if i < 0 || i >= int64(len(w.members)) {
		return nil, NoCase(w.name, i, "a member")
	}
	j := pl.to[i]
	if j < 0 {
		return nil, fmt.Errorf("%s: the writer's member %s is not a member of the reader's %s", w.name, w.memberNames[i], pl.reader.name)
	}
	b = AppendInt(AppendArrayLen(b, 2), int64(j))
	if b, err = pl.members[i].run(rd, b); err != nil {
		return nil, At(err, w.name)
	}
	return b, nil
}

// Skip reads past one value of any type the msgpack form has. The values still to be read past are a count and not
// calls inside calls: a goroutine whose stack passes its limit ends the process, and nesting costs a sender a byte
// a level. A value that nests past the limit is refused, as by any read.
func (r *Reader) Skip() error {
	for left := int64(1); left > 0; left-- {
		if r.i >= len(r.b) {
			return r.not("a value")
		}
		c := r.b[r.i]
		switch {
		case c < 0x80, c >= 0xe0, c == 0xc0, c == 0xc2, c == 0xc3:
			r.i++
			r.left--
		case c >= 0xcc && c <= 0xd3:
			if _, err := r.Int(); err != nil {
				return err
			}
		case c&0xe0 == 0xa0, c >= 0xd9 && c <= 0xdb:
			if _, err := r.Str(); err != nil {
				return err
			}
		case c >= 0xc4 && c <= 0xc6:
			n, err := r.length(1<<(c-0xc4), "bytes")
			if err != nil {
				return err
			}
			if _, ok := r.take(n); !ok {
				return fmt.Errorf("the message ends inside %d bytes at byte %d", n, r.i)
			}
			r.left--
		case c&0xf0 == 0x90, c == 0xdc, c == 0xdd:
			n, err := r.ArrayLen()
			if err != nil {
				return err
			}
			left += int64(n)
		case c&0xf0 == 0x80, c == 0xde, c == 0xdf:
			n, err := r.MapLen()
			if err != nil {
				return err
			}
			left += 2 * int64(n)
		default:
			return r.not("a value")
		}
	}
	return nil
}
