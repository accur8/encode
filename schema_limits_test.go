package encode

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"os"
	"regexp"
	"runtime"
	"strconv"
	"strings"
	"testing"
)

// numbered is a long text by a rule, as repeatedText is: {i} in a part is the number of the repetition, from 0, and
// {i+1} the next.
func (r repeatedText) numbered() []byte {
	var b strings.Builder
	for _, part := range r {
		if part.Times == nil {
			b.WriteString(part.Text)
			continue
		}
		number := regexp.MustCompile(`\{i(\+1)?\}`)
		for i := 0; i < *part.Times; i++ {
			b.WriteString(number.ReplaceAllStringFunc(part.Text, func(m string) string {
				if m == "{i}" {
					return strconv.Itoa(i)
				}
				return strconv.Itoa(i + 1)
			}))
		}
	}
	return []byte(b.String())
}

func readVectors(t *testing.T, file string, into any) {
	t.Helper()
	raw, err := os.ReadFile(file)
	if err == nil {
		err = json.Unmarshal(raw, into)
	}
	if err != nil {
		t.Fatalf("%s: %v", file, err)
	}
}

// refusedAs: an error ends with what a vector says, and with no more before it than the place.
func refusedAs(t *testing.T, where string, err error, want string) {
	t.Helper()
	if want == "" && err != nil || want != "" && (err == nil || !strings.HasSuffix(err.Error(), want)) {
		t.Errorf("%s: %s; want the refusal %q", where, short(err), want)
	}
}

// TestLimitVectors runs vectors/limits/, which hold every library to the same refusals of a schema and of a pair.
func TestLimitVectors(t *testing.T) {
	var descriptors []struct {
		About, Hash, Refused string
		Descriptor           repeatedText
	}
	readVectors(t, "vectors/limits/descriptors.json", &descriptors)
	compiled := func(text repeatedText) (*Schema, error) {
		d, err := ReadDescriptorJSON(text.numbered())
		if err != nil {
			return nil, err
		}
		return Compile(d)
	}
	for _, v := range descriptors {
		s, err := compiled(v.Descriptor)
		refusedAs(t, v.About, err, v.Refused)
		if err == nil && s.HashHex() != v.Hash {
			t.Errorf("%s: the hash %s; want %s", v.About, s.HashHex(), v.Hash)
		}
	}
	var pairs []struct {
		About, Refused string
		Writer, Reader repeatedText
		Messages       []struct {
			About, Refused string
			Msgpack        repeatedText
		}
	}
	readVectors(t, "vectors/limits/pairs.json", &pairs)
	for _, v := range pairs {
		writer, err := compiled(v.Writer)
		if err != nil {
			t.Fatal(err)
		}
		reader, err := compiled(v.Reader)
		if err != nil {
			t.Fatal(err)
		}
		tc, err := NewTranscoder(writer, reader)
		refusedAs(t, v.About, err, v.Refused)
		for _, m := range v.Messages {
			out, err := tc.Transcode(m.Msgpack.bytes(t))
			refusedAs(t, v.About+": "+m.About, err, m.Refused)
			if err == nil {
				if _, err := reader.Decode(out); err != nil {
					t.Errorf("%s: %s: the reader: %s", v.About, m.About, short(err))
				}
			}
		}
	}
}

func record(name string, fields ...Field) Declared {
	return Declared{name, Shape{Kind: ShapeRecord, Fields: fields}}
}

func field(name string, t Type) Field { return Field{Name: name, Type: t} }

func orNull(t Type) Type { return Type{Kind: TUnion, Members: []Type{t, {Kind: TNull}}} }

func withDefault(f Field, text string) Field {
	f.Default = &Default{Value: Json(text)}
	return f
}

// doubling is n records, each of two fields of the one before: a text that doubles with each.
func doubling(n int) *Descriptor {
	d := &Descriptor{Root: named(fmt.Sprintf("T%d", n-1)), Types: []Declared{record("T0", field("a", Type{Kind: TInt}))}}
	for i := 1; i < n; i++ {
		before := named(fmt.Sprintf("T%d", i-1))
		d.Types = append(d.Types, record(fmt.Sprintf("T%d", i), field("a", before), field("b", before)))
	}
	return d
}

// chain is n records, each of one field of the one before, the root's first.
func chain(n int) *Descriptor {
	d := &Descriptor{Root: named("T0")}
	for i := 0; i < n-1; i++ {
		d.Types = append(d.Types, record(fmt.Sprintf("T%d", i), field("a", named(fmt.Sprintf("T%d", i+1)))))
	}
	d.Types = append(d.Types, record(fmt.Sprintf("T%d", n-1)))
	return d
}

// allocated is the bytes f allocates, all told.
func allocated(f func()) uint64 {
	var before, after runtime.MemStats
	runtime.ReadMemStats(&before)
	f()
	runtime.ReadMemStats(&after)
	return after.TotalAlloc - before.TotalAlloc
}

const textRefusal = "%s: the canonical text is longer than the limit of %d bytes"

// TestSchemaTextLimit: a text as long as the limit is written, one a byte longer is refused, and the refusal comes
// while the text is written: what is held is never past the limit, whatever the whole would be.
func TestSchemaTextLimit(t *testing.T) {
	small, err := compile(doubling(6), DefaultMaxSchemaText)
	if err != nil {
		t.Fatal(err)
	}
	size := len(small.text)
	if s, err := compile(doubling(6), size); err != nil || s.text != small.text || s.hash != small.hash {
		t.Errorf("a text as long as the limit: %v", err)
	}
	_, err = compile(doubling(6), size-1)
	wantError(t, "a byte past the limit", err, fmt.Sprintf(textRefusal, "T5", size-1))

	c, err := compile(doubling(6), DefaultMaxSchemaText)
	if err != nil {
		t.Fatal(err)
	}
	for limit := 1; limit < size; limit++ {
		w := textWriter{limit: limit}
		if w.write(c.root); w.err == nil || w.b.Len() > limit {
			t.Fatalf("the limit %d: %d bytes are held, %v", limit, w.b.Len(), w.err)
		}
	}
	// 15 types are a text of 426 KB.
	if used := allocated(func() { _, err = compile(doubling(15), 2048) }); used > 100_000 {
		t.Errorf("refusing 15 types at 2 KB allocated %d bytes", used)
	}
	wantError(t, "15 types", err, fmt.Sprintf(textRefusal, "T14", 2048))
}

// TestSchemaTextDefault: 15 types at the most, whose text is 426 KB, so that a library that lost the limit fails the test
// and does not take the memory of the machine that runs it.
func TestSchemaTextDefault(t *testing.T) {
	for _, n := range []int{13, 15} {
		var err error
		if used := allocated(func() { _, err = Compile(doubling(n)) }); used > 1_000_000 {
			t.Errorf("refusing %d types allocated %d bytes", n, used)
		}
		wantError(t, fmt.Sprint(n, " types"), err, fmt.Sprintf(textRefusal, fmt.Sprintf("T%d", n-1), DefaultMaxSchemaText))
	}
}

// TestSchemaTextBytes: the limit is of bytes and not of characters.
func TestSchemaTextBytes(t *testing.T) {
	d := &Descriptor{Root: named("R"), Types: []Declared{record("R", field("é€", Type{Kind: TInt}))}}
	size := len("record{é€:int}")
	if _, err := compile(d, size); err != nil {
		t.Error(err)
	}
	_, err := compile(d, size-1)
	wantError(t, "a byte past", err, fmt.Sprintf(textRefusal, "R", size-1))
}

// TestMaxSchemaTextSetting: a context's setting holds for the schemas it compiles, and the shared one's for a schema
// compiled with no context. The descriptor's own schema is read under any setting.
func TestMaxSchemaTextSetting(t *testing.T) {
	descriptor := func(n int) []byte {
		b, err := doubling(n).JSON()
		if err != nil {
			t.Fatal(err)
		}
		return b
	}
	s, err := Compile(doubling(6))
	if err != nil {
		t.Fatal(err)
	}
	size := len(s.text)
	codec := Codec[Value]{Name: "T5", Schema: s.HashHex(), Descriptor: string(descriptor(6))}
	ctx := context.Background()
	for _, limit := range []int{1, size - 1, size, MaxSchemaTextLimit} {
		m := NewMarshalContext(MarshalConfig{MaxSchemaText: limit})
		_, own := Own(m, codec)
		_, sent := m.Schema(ctx, s.HashHex(), descriptor(6))
		resolved := NewMarshalContext(MarshalConfig{MaxSchemaText: limit, Resolver: &fakeRegistry{kept: map[string][]byte{s.HashHex(): descriptor(6)}}})
		_, answer, _ := resolved.find(ctx, s.HashHex(), nil)
		if limit >= size {
			if own != nil || sent != nil || answer != nil {
				t.Errorf("the limit %d: %v, %v, %v", limit, own, sent, answer)
			}
			continue
		}
		want := "the descriptor: " + fmt.Sprintf(textRefusal, "T5", limit)
		wantError(t, "own", own, "T5: "+want)
		wantError(t, "sent", sent, want)
		wantError(t, "resolved", answer, "the schema registry's answer: "+want)
	}
	defer Marshal().Configure(Marshal().Config())
	Marshal().Configure(MarshalConfig{MaxSchemaText: size - 1})
	want := fmt.Sprintf(textRefusal, "T5", size-1)
	_, err = Compile(doubling(6))
	wantError(t, "compiled with no context", err, want)
	_, err = codec.CompileDescriptor()
	wantError(t, "a codec", err, "the descriptor: "+want)
	_, err = ValueCodec("V", descriptor(6))
	wantError(t, "a value's codec", err, "V: the descriptor: "+want)
}

// TestMaxSchemaTextRefused: a setting past the hard maximum or below one byte is refused where it is configured.
func TestMaxSchemaTextRefused(t *testing.T) {
	for _, size := range []int{MaxSchemaTextLimit + 1, 1 << 40, -1} {
		want := fmt.Sprintf("encode: the MaxSchemaText %d is refused: a MaxSchemaText is from 1 to 1048576", size)
		m := NewMarshalContext(MarshalConfig{MaxSchemaText: 9, MaxDepth: 8})
		for what, f := range map[string]func(){
			"made":       func() { NewMarshalContext(MarshalConfig{MaxSchemaText: size}) },
			"configured": func() { m.Configure(MarshalConfig{MaxSchemaText: size, MaxDepth: 7}) },
		} {
			func() {
				defer func() {
					if got := recover(); got != want {
						t.Errorf("%s with %d: %v; want %q", what, size, got, want)
					}
				}()
				f()
			}()
		}
		if m.Config().MaxSchemaText != 9 || m.depth() != 8 || m.schemaText() != 9 {
			t.Errorf("the refused configuration is kept: %v", m.Config())
		}
	}
}

// TestOpenTypes: no more than maxOpenTypes types are open at once, met on the first way to a type or on a later one.
func TestOpenTypes(t *testing.T) {
	refusal := fmt.Sprintf("the types nest deeper than the limit of %d", maxOpenTypes)
	ends := func(what string, d *Descriptor, start string) {
		t.Helper()
		if _, err := Compile(d); err == nil || !strings.HasPrefix(err.Error(), start) || !strings.HasSuffix(err.Error(), ": "+refusal) {
			t.Errorf("%s: %s", what, short(err))
		}
	}
	if _, err := Compile(chain(maxOpenTypes)); err != nil {
		t.Error(short(err))
	}
	ends("records", chain(maxOpenTypes+1), "T0.a: T1.a: ")
	ends("many records", chain(5000), "T0.a: T1.a: ")

	lists := func(n int) *Descriptor {
		of := Type{Kind: TStr}
		for i := 0; i < n; i++ {
			of = listOf(of)
		}
		return &Descriptor{Root: named("R"), Types: []Declared{record("R", field("a", of))}}
	}
	if _, err := Compile(lists(maxOpenTypes - 2)); err != nil {
		t.Error(short(err))
	}
	ends("lists", lists(maxOpenTypes-1), "R.a")

	over := &Descriptor{Root: named("O0")}
	for i := 0; i < maxOpenTypes; i++ {
		over.Types = append(over.Types, Declared{fmt.Sprintf("O%d", i), Shape{Kind: ShapeOver, Carrier: named(fmt.Sprintf("O%d", i+1))}})
	}
	over.Types = append(over.Types, record(fmt.Sprintf("O%d", maxOpenTypes)))
	ends("types over a carrier", over, "O0: O1: ")

	// Each type is met first at the root, its own fields compiled already, so only the text goes down the chain.
	flat := func(n int) *Descriptor {
		d := chain(n)
		var fields []Field
		for i := n - 1; i >= 0; i-- {
			fields = append(fields, field(fmt.Sprintf("f%d", i), named(fmt.Sprintf("T%d", i))))
		}
		d.Types = append(d.Types, record("R", fields...))
		d.Root = named("R")
		return d
	}
	if _, err := compile(flat(maxOpenTypes-1), MaxSchemaTextLimit); err != nil {
		t.Error(short(err))
	}
	_, err := compile(flat(maxOpenTypes), MaxSchemaTextLimit)
	wantError(t, "a chain met from its end", err, "R: "+refusal)
}

func TestTypeNameLimit(t *testing.T) {
	d := func(name string) *Descriptor { return &Descriptor{Root: named(name), Types: []Declared{record(name)}} }
	if _, err := Compile(d(strings.Repeat("é", maxTypeName/2))); err != nil {
		t.Error(err)
	}
	_, err := Compile(d(strings.Repeat("é", maxTypeName/2) + "a"))
	wantError(t, "a name too long", err, fmt.Sprintf("the descriptor declares a type with a name of %d bytes, and the limit is %d", maxTypeName+1, maxTypeName))
}

const defaultsRefusal = "the schema's defaults are longer than the limit of %d, each record in them filled"

// TestDefaultsLimit: a default of a record is filled with the defaults of the record's fields, so defaults of a few
// bytes can be large, and they are held to the limit while they are read.
func TestDefaultsLimit(t *testing.T) {
	// Each field's default is filled with those before it: a size that doubles with each field.
	filled := func(n int) *Descriptor {
		var fields []Field
		for i := 0; i < n; i++ {
			fields = append(fields, withDefault(field(fmt.Sprintf("f%02d", i), orNull(named("R"))), "{}"))
		}
		return &Descriptor{Root: named("R"), Types: []Declared{record("R", fields...)}}
	}
	// n fields: each default is 2 bytes and n fields and the defaults before it, (2+n)*2^i.
	size := (2 + 8) * (1<<8 - 1)
	if _, err := compile(filled(8), size); err != nil {
		t.Error(err)
	}
	_, err := compile(filled(8), size-1)
	wantError(t, "one past the limit", err, "R.f07: "+fmt.Sprintf(defaultsRefusal, size-1))
	_, err = Compile(filled(14)) // 262,128 in all, which a library that lost the limit can hold
	wantError(t, "14 fields", err, "R.f12: "+fmt.Sprintf(defaultsRefusal, DefaultMaxSchemaText))

	// A list of empty records, each as wide as the record is.
	wide := func(records, width int) *Descriptor {
		var fields []Field
		for i := 0; i < width; i++ {
			fields = append(fields, field(fmt.Sprintf("f%d", i), orNull(Type{Kind: TInt})))
		}
		text := "[" + strings.TrimSuffix(strings.Repeat("{},", records), ",") + "]"
		return &Descriptor{Root: named("R"), Types: []Declared{record("W", fields...), record("R", withDefault(field("a", listOf(named("W"))), text))}}
	}
	if used := allocated(func() { _, err = compile(wide(200, 100), 2048) }); used > 400_000 {
		t.Errorf("refusing 200 records of 100 fields at 2 KB allocated %d bytes", used)
	}
	wantError(t, "wide records", err, "R.a: "+fmt.Sprintf(defaultsRefusal, 2048))
	if _, err := Compile(wide(200, 100)); err != nil {
		t.Error(err)
	}
}

// TestTranscodeDefaultsLimit: the writer's defaults that a transcoder puts in the place of nils are held to a limit.
func TestTranscodeDefaultsLimit(t *testing.T) {
	text := strings.Repeat("x", 1000)
	schema := func(extra ...Field) *Schema {
		s, err := Compile(&Descriptor{Root: listOf(named("R")), Types: []Declared{record("R", append([]Field{withDefault(field("a", Type{Kind: TStr}), `"`+text+`"`)}, extra...)...)}})
		if err != nil {
			t.Fatal(err)
		}
		return s
	}
	tc, err := NewTranscoder(schema(), schema(field("b", orNull(Type{Kind: TInt}))))
	if err != nil {
		t.Fatal(err)
	}
	message := func(n int) []byte { return append(AppendArrayLen(nil, n), bytes.Repeat([]byte{0x91, 0xc0}, n)...) }
	// Each default is 1,003 bytes, and the limit is 1 MB and 16 bytes for each of the message's.
	fits := 0
	for (fits+1)*1003 <= 1<<20+16*(2*(fits+1)+3) {
		fits++
	}
	out, err := tc.Transcode(message(fits))
	if err != nil || len(out) < fits*1003 {
		t.Errorf("%d records: %d bytes, %v", fits, len(out), err)
	}
	_, err = tc.Transcode(message(fits + 1))
	wantError(t, "one record more", err, fmt.Sprintf("[%d]: R.a: the writer's defaults are longer than the limit of %d bytes in this message", fits, 1<<20+16*(2*(fits+1)+3)))
}

// TestPlanLimits: what two schemas cost to compare is bounded, and so is how deep the plan of them goes.
func TestPlanLimits(t *testing.T) {
	// A ring of n records, each holding the next or null, and the last the first.
	ring := func(n int, leaf TypeKind) *Schema {
		d := &Descriptor{Root: named("T0")}
		for i := 0; i < n; i++ {
			d.Types = append(d.Types, record(fmt.Sprintf("T%d", i), field("a", orNull(named(fmt.Sprintf("T%d", (i+1)%n)))), field("b", orNull(Type{Kind: leaf}))))
		}
		s, err := Compile(d)
		if err != nil {
			t.Fatal(err)
		}
		return s
	}
	if _, err := NewTranscoder(ring(5, TInt), ring(6, TInt)); err != nil {
		t.Error(short(err)) // 30 pairs, 60 types open
	}
	_, err := NewTranscoder(ring(20, TInt), ring(21, TInt))
	if want := fmt.Sprintf(": the types nest deeper than the limit of %d", maxOpenTypes); err == nil || !strings.HasPrefix(err.Error(), "T0.a: T1.a: ") || !strings.HasSuffix(err.Error(), want) {
		t.Errorf("rings of 20 and 21: %s", short(err))
	}

	// Each of m records holds the root, whose last field is not one type in the two schemas: each pair is compared as far
	// as the root's end.
	star := func(m int, last TypeKind) *Schema {
		fields := []Field{}
		d := &Descriptor{Root: named("R")}
		for i := 0; i < m; i++ {
			d.Types = append(d.Types, record(fmt.Sprintf("T%d", i), field("x", orNull(named("R")))))
			fields = append(fields, field(fmt.Sprintf("f%d", i), named(fmt.Sprintf("T%d", i))))
		}
		z := Type{Kind: TInt}
		if last == TList {
			z = orNull(z)
		}
		d.Types = append(d.Types, record("R", append(fields, field("z", z))...))
		s, err := Compile(d)
		if err != nil {
			t.Fatal(err)
		}
		return s
	}
	if _, err := NewTranscoder(star(100, TInt), star(100, TList)); err != nil {
		t.Error(short(err))
	}
	_, err = NewTranscoder(star(2000, TInt), star(2000, TList))
	if want := fmt.Sprintf(": the two schemas take more than the limit of %d steps to compare", 64*DefaultMaxSchemaText); err == nil || !strings.HasSuffix(err.Error(), want) {
		t.Errorf("2,000 records that each hold the root: %s", short(err))
	}
}

// TestSentSchemasBytes: the schemas and the transcoders a context keeps for callers are held to their bytes too.
func TestSentSchemasBytes(t *testing.T) {
	m := NewMarshalContext(MarshalConfig{})
	own, err := Compile(&Descriptor{Root: named("R"), Types: []Declared{record("R")}})
	if err != nil {
		t.Fatal(err)
	}
	long := strings.Repeat("x", 100_000)
	for i := 0; i < 100; i++ {
		f := field(fmt.Sprintf("f%d", i), Type{Kind: TInt})
		f.Aliases = []string{long}
		d := &Descriptor{Root: named("R"), Types: []Declared{record("R", f)}}
		s, err := Compile(d)
		if err != nil {
			t.Fatal(err)
		}
		text, err := d.JSON()
		if err != nil {
			t.Fatal(err)
		}
		for range 2 {
			sent, err := m.Schema(context.Background(), s.HashHex(), text)
			if err != nil || sent.HashHex() != s.HashHex() || sent.size != len(text)+len(s.text) {
				t.Fatalf("schema %d: %v", i, err)
			}
			if _, err := m.Transcoder(sent, own); err != nil {
				t.Fatal(err)
			}
		}
	}
	if len(m.sent) != 83 || len(m.transcoders) != 83 {
		t.Errorf("%d schemas and %d transcoders of 100 KB are held; want 83 in 8 MB", len(m.sent), len(m.transcoders))
	}
}

// TestPlanEnums: an enum is one type open in a plan as in a schema, so two schemas that nest as deep as may be are
// planned.
func TestPlanEnums(t *testing.T) {
	chain := func(end ...Field) *Schema {
		d := &Descriptor{Root: named("E0")}
		for i := 0; i < maxOpenTypes-2; i++ {
			next := fmt.Sprintf("E%d", i+1)
			if i == maxOpenTypes-3 {
				next = "End"
			}
			d.Types = append(d.Types, Declared{fmt.Sprintf("E%d", i), Shape{Kind: ShapeEnum, Cases: []Case{{Name: "Only", HasFields: true, Fields: []Field{field("a", named(next))}}}}})
		}
		d.Types = append(d.Types, record("End", end...))
		s, err := Compile(d)
		if err != nil {
			t.Fatal(short(err))
		}
		return s
	}
	if _, err := NewTranscoder(chain(), chain(withDefault(field("b", Type{Kind: TInt}), "1"))); err != nil {
		t.Error(short(err))
	}
}
