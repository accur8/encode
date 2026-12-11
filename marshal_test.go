package encode

import (
	"context"
	"errors"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"
)

// Two schemas of one message, Order, from vectors/resolve/fields.json: the writer's has a field the reader's does
// not, and the reader's two the writer's does not.
const (
	orderWriterDescriptor = `{"types":[{"name":"Order","is":{"case":"Record","fields":[{"name":"id","type":"Str","default":null},{"name":"note","type":{"case":"Union","members":["Str","Null"]},"default":null},{"name":"qty","type":"Int","default":null},{"name":"legacy","type":"Str","default":null}]}}],"root":{"case":"Named","name":"Order"}}`
	orderReaderDescriptor = `{"types":[{"name":"Order","is":{"case":"Record","fields":[{"name":"id","type":"Str","default":null},{"name":"note","type":{"case":"Union","members":["Str","Null"]},"default":null},{"name":"qty","type":"Int","default":null},{"name":"priority","type":"Int","default":{"value":3}},{"name":"tags","type":{"case":"Union","members":[{"case":"List","of":"Str"},"Null"]},"default":null}]}}],"root":{"case":"Named","name":"Order"}}`
)

// valueCodec is a Codec of a Value by a descriptor, as generated code is a Codec of a struct.
func valueCodec(t *testing.T, descriptor string) Codec[Value] {
	t.Helper()
	d, err := ReadDescriptorJSON([]byte(descriptor))
	if err != nil {
		t.Fatal(err)
	}
	s, err := Compile(d)
	if err != nil {
		t.Fatal(err)
	}
	return Codec[Value]{
		Name:       "Order",
		Schema:     s.HashHex(),
		Append:     func(m *Value, b []byte) ([]byte, error) { return s.root.append(b, *m) },
		Read:       func(m *Value, r *Reader) (err error) { *m, err = s.root.read(r); return err },
		Descriptor: descriptor,
	}
}

// fakeRegistry is a Resolver over a map, which counts its calls and can be made to fail or to hold.
type fakeRegistry struct {
	mu        sync.Mutex
	kept      map[string][]byte
	resolves  int
	registers int
	fail      error
	hold      chan struct{} // when set, Register waits for it to close
	told      [][]string    // each Seen call's hashes, sorted
	failSeen  error
}

func (f *fakeRegistry) Seen(ctx context.Context, hashes []string) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.failSeen != nil {
		return f.failSeen
	}
	f.told = append(f.told, slices.Sorted(slices.Values(hashes)))
	return nil
}

func (f *fakeRegistry) seenCalls() [][]string {
	f.mu.Lock()
	defer f.mu.Unlock()
	return slices.Clone(f.told)
}

func (f *fakeRegistry) Resolve(ctx context.Context, hashes []string) (map[string][]byte, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.resolves++
	if f.fail != nil {
		return nil, f.fail
	}
	out := map[string][]byte{}
	for _, h := range hashes {
		if d, ok := f.kept[h]; ok {
			out[h] = d
		}
	}
	return out, nil
}

func (f *fakeRegistry) Register(ctx context.Context, descriptors [][]byte) error {
	if f.hold != nil {
		select {
		case <-f.hold:
		case <-ctx.Done():
			return ctx.Err()
		}
	}
	f.mu.Lock()
	defer f.mu.Unlock()
	f.registers++
	if f.fail != nil {
		return f.fail
	}
	for _, d := range descriptors {
		desc, err := ReadDescriptorJSON(d)
		if err != nil {
			return err
		}
		s, err := Compile(desc)
		if err != nil {
			return err
		}
		f.kept[s.HashHex()] = d
	}
	return nil
}

func (f *fakeRegistry) counts() (int, int) {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.resolves, f.registers
}

func writeOrder(t *testing.T, c Codec[Value]) []byte {
	t.Helper()
	s, err := c.CompileDescriptor()
	if err != nil {
		t.Fatal(err)
	}
	v, err := s.DecodeJSON([]byte(`{"id":"A1","note":null,"qty":2,"legacy":"x"}`), false)
	if err != nil {
		t.Fatal(err)
	}
	b, err := c.Encode(&v)
	if err != nil {
		t.Fatal(err)
	}
	return b
}

func readerJSON(t *testing.T, c Codec[Value], v *Value) string {
	t.Helper()
	s, err := c.CompileDescriptor()
	if err != nil {
		t.Fatal(err)
	}
	text, err := s.EncodeJSON(*v)
	if err != nil {
		t.Fatal(err)
	}
	return string(text)
}

// A writer registers its schema on first use, once; a reader of another schema resolves the writer's from the
// registry, once, and reads the message transcoded.
func TestMarshalRegistersOnFirstUseAndResolves(t *testing.T) {
	ctx := context.Background()
	writer, reader := valueCodec(t, orderWriterDescriptor), valueCodec(t, orderReaderDescriptor)
	registry := &fakeRegistry{kept: map[string][]byte{}}

	writing := NewMarshalContext(MarshalConfig{Resolver: registry, WaitForRegister: true})
	for range 3 {
		if err := Writing(ctx, writing, writer); err != nil {
			t.Fatal(err)
		}
	}
	if _, registers := registry.counts(); registers != 1 {
		t.Fatalf("registered %d times, not once", registers)
	}
	msg := writeOrder(t, writer)

	reading := NewMarshalContext(MarshalConfig{Resolver: registry})
	for range 2 {
		v, undecoded, err := DecodeFrom(ctx, reading, reader, writer.Schema, msg)
		if err != nil || undecoded != nil {
			t.Fatalf("DecodeFrom: %v %v", undecoded, err)
		}
		if got, want := readerJSON(t, reader, v), `{"id":"A1","note":null,"qty":2,"priority":3,"tags":null}`; got != want {
			t.Fatalf("read %s, not %s", got, want)
		}
	}
	if resolves, _ := registry.counts(); resolves != 1 {
		t.Fatalf("resolved %d times, not once: a resolved schema is kept", resolves)
	}
}

// A message under the reader's own hash is read as it is, and the registry is not asked.
func TestMarshalOwnHashNeedsNoRegistry(t *testing.T) {
	writer := valueCodec(t, orderWriterDescriptor)
	registry := &fakeRegistry{kept: map[string][]byte{}}
	m := NewMarshalContext(MarshalConfig{Resolver: registry})
	if _, _, err := DecodeFrom(context.Background(), m, writer, writer.Schema, writeOrder(t, writer)); err != nil {
		t.Fatal(err)
	}
	if resolves, _ := registry.counts(); resolves != 0 {
		t.Fatalf("resolved %d times for the reader's own hash", resolves)
	}
}

// A hash nothing resolves is refused, naming the hash, by default; passed undecoded by setting.
func TestMarshalUnknownSchema(t *testing.T) {
	ctx := context.Background()
	writer, reader := valueCodec(t, orderWriterDescriptor), valueCodec(t, orderReaderDescriptor)
	msg := writeOrder(t, writer)
	registry := &fakeRegistry{kept: map[string][]byte{}}

	_, _, err := DecodeFrom(ctx, NewMarshalContext(MarshalConfig{Resolver: registry}), reader, writer.Schema, msg)
	var unknown *UnknownSchemaError
	if !errors.As(err, &unknown) || unknown.Hash != writer.Schema || !strings.Contains(err.Error(), writer.Schema) {
		t.Fatalf("not refused naming the hash: %v", err)
	}

	v, undecoded, err := DecodeFrom(ctx, NewMarshalContext(MarshalConfig{Resolver: registry, Unknown: PassUnknownSchema}), reader, writer.Schema, msg)
	if err != nil || v != nil || undecoded == nil || undecoded.Hash != writer.Schema || string(undecoded.Bytes) != string(msg) {
		t.Fatalf("not passed undecoded: %v %v %v", v, undecoded, err)
	}

	registry.fail = errors.New("the registry is down")
	_, _, err = DecodeFrom(ctx, NewMarshalContext(MarshalConfig{Resolver: registry}), reader, writer.Schema, msg)
	if !errors.As(err, &unknown) || !strings.Contains(err.Error(), "the registry is down") {
		t.Fatalf("a failed registry is not named: %v", err)
	}
}

// A descriptor that does not have the hash asked for is not trusted, from a caller or from a registry.
func TestMarshalRefusesADescriptorOfAnotherHash(t *testing.T) {
	ctx := context.Background()
	writer, reader := valueCodec(t, orderWriterDescriptor), valueCodec(t, orderReaderDescriptor)
	m := NewMarshalContext(MarshalConfig{})
	if _, err := m.Schema(ctx, writer.Schema, []byte(orderReaderDescriptor)); err == nil {
		t.Fatal("a sent descriptor of another hash was taken")
	}
	lying := &fakeRegistry{kept: map[string][]byte{writer.Schema: []byte(orderReaderDescriptor)}}
	m = NewMarshalContext(MarshalConfig{Resolver: lying})
	if s, err := m.Schema(ctx, writer.Schema, nil); s != nil || err != nil {
		t.Fatalf("a registry's descriptor of another hash was taken: %v %v", s, err)
	}
	_, _, err := DecodeFrom(ctx, m, reader, writer.Schema, writeOrder(t, writer))
	if err == nil || !strings.Contains(err.Error(), "the schema registry's answer") {
		t.Fatalf("not refused as the registry's answer: %v", err)
	}
}

// The lookup order: a descriptor the caller sent is used before the registry is asked, and kept.
func TestMarshalSentBeforeRegistry(t *testing.T) {
	writer := valueCodec(t, orderWriterDescriptor)
	registry := &fakeRegistry{kept: map[string][]byte{}}
	m := NewMarshalContext(MarshalConfig{Resolver: registry})
	if s, err := m.Schema(context.Background(), writer.Schema, []byte(orderWriterDescriptor)); s == nil || err != nil {
		t.Fatalf("the sent descriptor: %v %v", s, err)
	}
	if s, err := m.Schema(context.Background(), writer.Schema, nil); s == nil || err != nil {
		t.Fatalf("the sent descriptor was not kept: %v %v", s, err)
	}
	if resolves, _ := registry.counts(); resolves != 0 {
		t.Fatalf("the registry was asked %d times", resolves)
	}
}

// In the background, a write does not wait for the registry, and a failed registration is tried again at a write
// RetryAfter or more later, not before. Waiting, a write fails when the registry does.
func TestMarshalRegisterInTheBackground(t *testing.T) {
	ctx := context.Background()
	writer := valueCodec(t, orderWriterDescriptor)

	registry := &fakeRegistry{kept: map[string][]byte{}, hold: make(chan struct{})}
	m := NewMarshalContext(MarshalConfig{Resolver: registry})
	if err := Writing(ctx, m, writer); err != nil {
		t.Fatal(err)
	}
	close(registry.hold)
	waitFor(t, func() bool { _, r := registry.counts(); return r == 1 })

	failing := &fakeRegistry{kept: map[string][]byte{}, fail: errors.New("refused")}
	m = NewMarshalContext(MarshalConfig{Resolver: failing, RetryAfter: 50 * time.Millisecond})
	if err := Writing(ctx, m, writer); err != nil {
		t.Fatal(err)
	}
	waitFor(t, func() bool { _, r := failing.counts(); return r == 1 })
	waitFor(t, func() bool {
		m.mu.Lock()
		defer m.mu.Unlock()
		return !m.registered[writer.Schema].failedAt.IsZero()
	})
	// Writes soon after the failure do not ask the registry again.
	for range 5 {
		if err := Writing(ctx, m, writer); err != nil {
			t.Fatal(err)
		}
	}
	if _, r := failing.counts(); r != 1 {
		t.Fatalf("asked the registry %d times within RetryAfter of a failure", r)
	}
	time.Sleep(60 * time.Millisecond)
	if err := Writing(ctx, m, writer); err != nil {
		t.Fatal(err)
	}
	waitFor(t, func() bool { _, r := failing.counts(); return r == 2 })

	m = NewMarshalContext(MarshalConfig{Resolver: failing, WaitForRegister: true})
	if err := Writing(ctx, m, writer); err == nil || !strings.Contains(err.Error(), "refused") {
		t.Fatalf("a waiting write did not fail with the registry: %v", err)
	}
}

// What a program writes and reads is told to the registry with Seen: the first at once, then at most once per
// SeenEvery, each hash once per report; what a failed report did not tell goes with the next.
func TestMarshalSeen(t *testing.T) {
	ctx := context.Background()
	writer := valueCodec(t, orderWriterDescriptor)
	reader := valueCodec(t, orderReaderDescriptor)
	registry := &fakeRegistry{kept: map[string][]byte{}}
	m := NewMarshalContext(MarshalConfig{Resolver: registry, SeenEvery: 50 * time.Millisecond})

	if err := Writing(ctx, m, writer); err != nil {
		t.Fatal(err)
	}
	waitFor(t, func() bool { return len(registry.seenCalls()) == 1 })
	if got := registry.seenCalls()[0]; !slices.Equal(got, []string{writer.Schema}) {
		t.Fatalf("first report %v, want the written hash", got)
	}
	// Within SeenEvery nothing is told; the next note after it tells every hash noted since, once each: here
	// the writer's hash, noted only by reading (DecodeFrom), twice, and one noted by hand.
	msg := writeOrder(t, writer)
	for range 2 {
		if _, _, err := DecodeFrom(ctx, m, reader, writer.Schema, msg); err != nil {
			t.Fatal(err)
		}
	}
	m.Seen("cc")
	if n := len(registry.seenCalls()); n != 1 {
		t.Fatalf("%d reports within SeenEvery, want 1", n)
	}
	time.Sleep(60 * time.Millisecond)
	m.Seen()
	waitFor(t, func() bool { return len(registry.seenCalls()) == 2 })
	if got, want := registry.seenCalls()[1], slices.Sorted(slices.Values([]string{writer.Schema, "cc"})); !slices.Equal(got, want) {
		t.Fatalf("second report %v, want %v", got, want)
	}

	// A failed report's hashes are told with the next.
	failing := &fakeRegistry{kept: map[string][]byte{}, failSeen: errors.New("down")}
	m = NewMarshalContext(MarshalConfig{Resolver: failing, SeenEvery: 50 * time.Millisecond})
	m.Seen("aa")
	waitFor(t, func() bool { m.mu.Lock(); defer m.mu.Unlock(); return !m.reporting && len(m.seen) == 1 })
	failing.mu.Lock()
	failing.failSeen = nil
	failing.mu.Unlock()
	time.Sleep(60 * time.Millisecond)
	m.Seen("bb")
	waitFor(t, func() bool { return len(failing.seenCalls()) == 1 })
	if got := failing.seenCalls()[0]; !slices.Equal(got, []string{"aa", "bb"}) {
		t.Fatalf("report after a failure %v, want [aa bb]", got)
	}
}

func waitFor(t *testing.T, ok func() bool) {
	t.Helper()
	for deadline := time.Now().Add(5 * time.Second); time.Now().Before(deadline); time.Sleep(time.Millisecond) {
		if ok() {
			return
		}
	}
	t.Fatal("timed out")
}
