package encode

import (
	"context"
	"fmt"
	"sync"
	"sync/atomic"
	"time"
)

// Resolver is where a program's schemas are kept by schema hash beyond the program: a schema registry
// (spec/README.md, section 11). An app gives one to the MarshalContext; what is behind it (a table, an endpoint, a
// file) is the app's. The library checks every descriptor a Resolver answers against the hash it was asked for,
// so a Resolver needs no trust.
type Resolver interface {
	// Resolve answers the descriptor, in the JSON form, of each hash the registry holds, keyed by the hash in hex.
	// A hash the registry does not hold is left out: unknown is an answer. An error is a failure: the registry
	// could not answer.
	Resolve(ctx context.Context, hashes []string) (map[string][]byte, error)
	// Register keeps descriptors in the JSON form. The registry computes each one's hash itself.
	Register(ctx context.Context, descriptors [][]byte) error
	// Seen tells the registry the program wrote or read messages under these hashes (in hex) since it last said
	// so: the registry keeps the last time each hash was used. A hash the registry does not hold is ignored.
	Seen(ctx context.Context, hashes []string) error
}

// UnknownSchema is what reading a message does when nothing resolves the hash it was written under.
type UnknownSchema int

const (
	// RefuseUnknownSchema refuses the message with an UnknownSchemaError, which names the hash. The default.
	RefuseUnknownSchema UnknownSchema = iota
	// PassUnknownSchema answers the message's bytes and the hash undecoded, for a reader that stores or forwards
	// what it reads.
	PassUnknownSchema
)

// DefaultRegistryTimeout is how long one call to a Resolver may take when MarshalConfig.Timeout is not set.
const DefaultRegistryTimeout = 5 * time.Second

// DefaultRegisterRetry is how long after a failed registration the next is tried when MarshalConfig.RetryAfter is
// not set.
const DefaultRegisterRetry = time.Minute

// DefaultSeenEvery is how often a context reports the hashes it used when MarshalConfig.SeenEvery is not set.
const DefaultSeenEvery = time.Hour

// DefaultMaxDepth is how many levels deep a message may nest when MarshalConfig.MaxDepth is not set: the same in every
// library, so a message within it is read by each. 256 is under half of what overflowed a 512 KB stack in the libraries of
// the JVM, measured on Linux (576 levels), and some twenty times the deepest message measured (13).
const DefaultMaxDepth = 256

// MaxDepthLimit is the greatest MarshalConfig.MaxDepth, which no setting passes, and is this library's own
// (spec/README.md, section 11). No reader overflowed its stack at 32,768 levels, the deepest tried: what holds it down is
// memory, as an error holds its place at each level. Refusing one ErrorNode of 2,048 levels takes some 9 MB, by
// calculation, and the memory grows with the square of the depth.
const MaxDepthLimit = 2048

// DefaultMaxSchemaText is how many bytes long a schema's canonical text may be when MarshalConfig.MaxSchemaText is not
// set.
const DefaultMaxSchemaText = 64 << 10

// MaxSchemaTextLimit is the greatest MarshalConfig.MaxSchemaText: a descriptor of a few kilobytes can describe a text of
// any length, and the text is made whole to be hashed, so no setting passes this one number, the same in every library.
const MaxSchemaTextLimit = 1 << 20

// MarshalConfig is an app's choice of how its MarshalContext behaves.
type MarshalConfig struct {
	// Resolver is the app's schema registry; nil for none: a schema is then only what the program holds and what
	// a caller sends.
	Resolver Resolver
	// WaitForRegister: the first write of a message under a schema waits until the registry confirms the
	// schema, and fails when the registry cannot. Otherwise the schema is registered in the background and the
	// write goes on. A registration that fails is tried again at the first write RetryAfter or more later.
	WaitForRegister bool
	// RetryAfter is how long after a failed registration the next is tried; 0 is DefaultRegisterRetry. A registry
	// that is down, or an environment with none, is not asked again at every write.
	RetryAfter time.Duration
	// Timeout bounds each call to the Resolver; 0 is DefaultRegistryTimeout.
	Timeout time.Duration
	// Unknown is what reading does with a writer's hash nothing resolves.
	Unknown UnknownSchema
	// SeenEvery is how often the context tells the Resolver the hashes the program wrote or read since it last
	// did (Resolver.Seen); 0 is DefaultSeenEvery. The first is told at once.
	SeenEvery time.Duration
	// MaxDepth is how many levels deep a message may nest (spec/README.md, sections 3 and 4): one that nests deeper is
	// refused. 0 is DefaultMaxDepth. NewMarshalContext and Configure panic on one below 1 or past MaxDepthLimit. A
	// reader made with no context (NewReader, Codec.Decode) takes the setting of the shared one, Marshal.
	MaxDepth int
	// MaxSchemaText is how many bytes long a schema's canonical text may be (spec/README.md, section 8): a descriptor
	// whose text is longer is refused, and so is one whose defaults are (section 11). 0 is DefaultMaxSchemaText.
	// NewMarshalContext and Configure panic on one below 1 or past MaxSchemaTextLimit. A schema compiled with no context
	// (Compile, CompileDescriptorJSON) takes the setting of the shared one, Marshal.
	MaxSchemaText int
}

// maxDepth is the MaxDepth the configuration sets, and panics on one a reader cannot have.
func (c MarshalConfig) maxDepth() int64 {
	if c.MaxDepth == 0 {
		return DefaultMaxDepth
	}
	if c.MaxDepth < 1 || c.MaxDepth > MaxDepthLimit {
		panic(fmt.Sprintf("encode: the MaxDepth %d is refused: a MaxDepth is from 1 to %d", c.MaxDepth, MaxDepthLimit))
	}
	return int64(c.MaxDepth)
}

// maxSchemaText is the MaxSchemaText the configuration sets, and panics on one a schema cannot have.
func (c MarshalConfig) maxSchemaText() int64 {
	if c.MaxSchemaText == 0 {
		return DefaultMaxSchemaText
	}
	if c.MaxSchemaText < 1 || c.MaxSchemaText > MaxSchemaTextLimit {
		panic(fmt.Sprintf("encode: the MaxSchemaText %d is refused: a MaxSchemaText is from 1 to %d", c.MaxSchemaText, MaxSchemaTextLimit))
	}
	return int64(c.MaxSchemaText)
}

// maxSentSchemas bounds the schemas a process keeps from descriptors that callers send with their calls, which
// are untrusted input. Past it a sent descriptor is compiled for the call and not kept.
const maxSentSchemas = 4096

// maxSentBytes bounds them by their size too (Schema.size), and the transcoders by theirs: 4,096 of the largest would be
// gigabytes.
const maxSentBytes = 8 << 20

// MarshalContext holds what a process knows of schemas: its own, those it resolved and those callers sent, each
// compiled once, the transcoders between them, and which of its own it has registered. One per process, shared:
// Marshal. Safe for use by many goroutines.
type MarshalContext struct {
	mu          sync.Mutex
	config      MarshalConfig
	schemas     map[string]*Schema // the program's own and those the resolver answered, for the life of the process
	sent        map[string]*Schema // from descriptors callers sent, at most maxSentSchemas and maxSentBytes
	transcoders map[[2]string]*Transcoder
	registered  map[string]*registration
	seen        map[string]struct{} // hashes written or read since the last report to the Resolver
	seenAt      time.Time           // when the last report started
	reporting   bool                // a report is under way
	maxDepth    atomic.Int64        // config's MaxDepth, which every reader takes: read with no lock
	maxText     atomic.Int64        // config's MaxSchemaText

	// the sizes of sent and of transcoders, added up
	sentBytes, transcoderBytes int
}

type registration struct {
	done     chan struct{} // closed when the registry has answered
	err      error
	failedAt time.Time // when the registry failed; zero while waiting and once confirmed. Guarded by mu.
}

// NewMarshalContext is a MarshalContext of its own; a program uses the shared one, Marshal. It panics on a MaxDepth or a
// MaxSchemaText that is refused.
func NewMarshalContext(config MarshalConfig) *MarshalContext {
	m := &MarshalContext{
		config:      config,
		schemas:     map[string]*Schema{},
		sent:        map[string]*Schema{},
		transcoders: map[[2]string]*Transcoder{},
		registered:  map[string]*registration{},
		seen:        map[string]struct{}{},
	}
	m.maxDepth.Store(config.maxDepth())
	m.maxText.Store(config.maxSchemaText())
	return m
}

// depth is how many levels deep a message this context reads may nest.
func (m *MarshalContext) depth() int { return int(m.maxDepth.Load()) }

// schemaText is how many bytes long the canonical text of a schema this context compiles may be.
func (m *MarshalContext) schemaText() int { return int(m.maxText.Load()) }

var shared = NewMarshalContext(MarshalConfig{})

// Marshal is the process's MarshalContext, shared by everything in the process that reads or writes messages.
func Marshal() *MarshalContext { return shared }

// Configure sets the context's configuration. What the context holds is kept: a schema does not change. It
// panics on a MaxDepth or a MaxSchemaText that is refused, and the configuration stays as it was.
func (m *MarshalContext) Configure(config MarshalConfig) {
	depth, text := config.maxDepth(), config.maxSchemaText()
	m.mu.Lock()
	m.config = config
	m.maxDepth.Store(depth)
	m.maxText.Store(text)
	m.mu.Unlock()
}

// Config is the context's configuration.
func (m *MarshalContext) Config() MarshalConfig {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.config
}

func (m *MarshalContext) timeout() time.Duration {
	if t := m.Config().Timeout; t > 0 {
		return t
	}
	return DefaultRegistryTimeout
}

// Own is the schema of a codec the program holds, compiled from the codec's descriptor once.
func Own[T any](m *MarshalContext, c Codec[T]) (*Schema, error) {
	return m.own(c.Name, c.Schema, c.Descriptor)
}

func (m *MarshalContext) own(name, hash, descriptor string) (*Schema, error) {
	m.mu.Lock()
	s := m.schemas[hash]
	m.mu.Unlock()
	if s != nil {
		return s, nil
	}
	if descriptor == "" {
		return nil, fmt.Errorf("%s: the codec has no descriptor", name)
	}
	s, err := compileDescriptorJSON([]byte(descriptor), hash, m.schemaText())
	if err != nil {
		return nil, At(err, name)
	}
	m.mu.Lock()
	m.schemas[hash] = s
	m.mu.Unlock()
	return s, nil
}

// Schema answers the schema of `hash` (64 hex digits), looked for in this order: what the context holds (the
// program's own schemas and those resolved before), `sent` (a descriptor a caller sent with the call, refused
// unless it has that hash), then the Resolver. nil and no error: none of them has it, or the Resolver failed or
// passed its timeout; a server then asks the caller for its descriptors.
func (m *MarshalContext) Schema(ctx context.Context, hash string, sent []byte) (*Schema, error) {
	s, _, err := m.find(ctx, hash, sent)
	return s, err
}

// find is Schema, and the Resolver's failure when there was one.
func (m *MarshalContext) find(ctx context.Context, hash string, sent []byte) (s *Schema, resolverErr, err error) {
	m.mu.Lock()
	s = m.schemas[hash]
	if s == nil {
		s = m.sent[hash]
	}
	resolver := m.config.Resolver
	m.mu.Unlock()
	if s != nil {
		return s, nil, nil
	}
	if len(sent) > 0 {
		if s, err = compileDescriptorJSON(sent, hash, m.schemaText()); err != nil {
			return nil, nil, err
		}
		m.mu.Lock()
		if m.sent[hash] == nil && len(m.sent) < maxSentSchemas && m.sentBytes+s.size <= maxSentBytes {
			m.sent[hash] = s
			m.sentBytes += s.size
		}
		m.mu.Unlock()
		return s, nil, nil
	}
	if resolver == nil {
		return nil, nil, nil
	}
	rctx, cancel := context.WithTimeout(ctx, m.timeout())
	defer cancel()
	answered, err := resolver.Resolve(rctx, []string{hash})
	if err != nil {
		return nil, fmt.Errorf("the schema registry: %w", err), nil
	}
	text, ok := answered[hash]
	if !ok {
		return nil, nil, nil
	}
	if s, err = compileDescriptorJSON(text, hash, m.schemaText()); err != nil {
		return nil, fmt.Errorf("the schema registry's answer: %w", err), nil
	}
	m.mu.Lock()
	m.schemas[hash] = s
	m.mu.Unlock()
	return s, nil, nil
}

// Transcoder answers the transcoder from the writer's schema to the reader's, made once per pair.
func (m *MarshalContext) Transcoder(writer, reader *Schema) (*Transcoder, error) {
	key := [2]string{writer.HashHex(), reader.HashHex()}
	m.mu.Lock()
	t := m.transcoders[key]
	m.mu.Unlock()
	if t != nil {
		return t, nil
	}
	t, err := newTranscoder(writer, reader, m.schemaText())
	if err != nil {
		return nil, err
	}
	m.mu.Lock()
	if m.transcoders[key] == nil && len(m.transcoders) < maxSentSchemas && m.transcoderBytes+t.size <= maxSentBytes {
		m.transcoders[key] = t
		m.transcoderBytes += t.size
	}
	m.mu.Unlock()
	return t, nil
}

// Writing is what a program does before the first write of a message under a codec's schema, and may do before
// every write: the schema is registered once per process (MarshalConfig.WaitForRegister says whether the write
// waits for the registry). With no Resolver, or a codec with no descriptor, there is nothing to register.
func Writing[T any](ctx context.Context, m *MarshalContext, c Codec[T]) error {
	return m.writing(ctx, c.Name, c.Schema, c.Descriptor)
}

func (m *MarshalContext) writing(ctx context.Context, name, hash, descriptor string) error {
	m.Seen(hash)
	m.mu.Lock()
	config := m.config
	r := m.registered[hash]
	if r != nil && !r.failedAt.IsZero() && time.Since(r.failedAt) >= retryAfter(config) {
		r = nil // failed long enough ago: try again
	}
	if r == nil && config.Resolver != nil && descriptor != "" {
		r = &registration{done: make(chan struct{})}
		m.registered[hash] = r
		m.mu.Unlock()
		if _, err := m.own(name, hash, descriptor); err != nil {
			m.finish(hash, r, err)
			return err
		}
		if config.WaitForRegister {
			m.register(ctx, config.Resolver, hash, descriptor, r)
		} else {
			go m.register(context.WithoutCancel(ctx), config.Resolver, hash, descriptor, r)
			return nil
		}
	} else {
		m.mu.Unlock()
	}
	if r == nil || !config.WaitForRegister {
		return nil
	}
	select {
	case <-r.done:
	case <-ctx.Done():
		return ctx.Err()
	}
	if r.err != nil {
		return fmt.Errorf("%s: the schema %s is not registered: %w", name, hash, r.err)
	}
	return nil
}

func (m *MarshalContext) register(ctx context.Context, resolver Resolver, hash, descriptor string, r *registration) {
	ctx, cancel := context.WithTimeout(ctx, m.timeout())
	defer cancel()
	m.finish(hash, r, resolver.Register(ctx, [][]byte{[]byte(descriptor)}))
}

// finish records a registration's outcome. A failed one is kept with the time it failed, so a write RetryAfter or
// more later tries again and the writes before that do not.
func (m *MarshalContext) finish(hash string, r *registration, err error) {
	r.err = err
	if err != nil {
		m.mu.Lock()
		r.failedAt = time.Now()
		m.mu.Unlock()
	}
	close(r.done)
}

func retryAfter(c MarshalConfig) time.Duration {
	if c.RetryAfter > 0 {
		return c.RetryAfter
	}
	return DefaultRegisterRetry
}

// Seen notes that the program wrote or read messages under these hashes (in hex). The context tells its Resolver
// the hashes it noted, in the background, at once the first time and then at most once per SeenEvery; nothing waits
// on it, and hashes a failed report did not tell are told with the next. Writing and DecodeFrom note what they write
// and read; a program that reads by other means notes what it reads here.
func (m *MarshalContext) Seen(hashes ...string) {
	m.mu.Lock()
	for _, h := range hashes {
		m.seen[h] = struct{}{}
	}
	resolver := m.config.Resolver
	every := m.config.SeenEvery
	if every <= 0 {
		every = DefaultSeenEvery
	}
	if resolver == nil || m.reporting || len(m.seen) == 0 || (!m.seenAt.IsZero() && time.Since(m.seenAt) < every) {
		m.mu.Unlock()
		return
	}
	told := make([]string, 0, len(m.seen))
	for h := range m.seen {
		told = append(told, h)
	}
	m.seen = map[string]struct{}{}
	m.seenAt = time.Now()
	m.reporting = true
	m.mu.Unlock()
	go func() {
		ctx, cancel := context.WithTimeout(context.Background(), m.timeout())
		defer cancel()
		err := resolver.Seen(ctx, told)
		m.mu.Lock()
		m.reporting = false
		if err != nil {
			for _, h := range told {
				m.seen[h] = struct{}{}
			}
		}
		m.mu.Unlock()
	}()
}

// Undecoded is a message whose writer's schema nothing resolved, as written: PassUnknownSchema.
type Undecoded struct {
	Hash  string // the schema hash the message was written under, in hex
	Bytes []byte // the message in msgpack
}

// UnknownSchemaError refuses a message written under a schema hash nothing resolved: RefuseUnknownSchema.
type UnknownSchemaError struct {
	Message  string // the name of the message the reader reads
	Hash     string // the writer's schema hash, in hex
	Resolver error  // the Resolver's failure, when it failed rather than answered unknown
}

func (e *UnknownSchemaError) Error() string {
	if e.Resolver != nil {
		return fmt.Sprintf("%s: written under the schema %s, which neither this program nor the schema registry holds (%v)", e.Message, e.Hash, e.Resolver)
	}
	return fmt.Sprintf("%s: written under the schema %s, which neither this program nor the schema registry holds", e.Message, e.Hash)
}

// DecodeFrom reads a message in msgpack that was written under the schema hash `writer` (64 hex digits) as the
// codec's message: as it is when the hash is the codec's, and otherwise transcoded from the writer's schema,
// which the context looks for as Schema does (spec section 10). A writer's hash nothing resolves is refused with an
// UnknownSchemaError, or with PassUnknownSchema answered as Undecoded and no message. The message is held to m's
// MaxDepth, as it is written and as it is transcoded.
func DecodeFrom[T any](ctx context.Context, m *MarshalContext, c Codec[T], writer string, b []byte) (*T, *Undecoded, error) {
	m.Seen(writer)
	limit := m.depth()
	if writer == c.Schema {
		msg, err := c.decode(b, limit)
		return msg, nil, err
	}
	reader, err := Own(m, c)
	if err != nil {
		return nil, nil, fmt.Errorf("%s: written under the schema %s, and this program cannot read another schema: %w", c.Name, writer, err)
	}
	ws, resolverErr, err := m.find(ctx, writer, nil)
	if err != nil {
		return nil, nil, err
	}
	if ws == nil {
		if m.Config().Unknown == PassUnknownSchema {
			return nil, &Undecoded{Hash: writer, Bytes: b}, nil
		}
		return nil, nil, &UnknownSchemaError{Message: c.Name, Hash: writer, Resolver: resolverErr}
	}
	t, err := m.Transcoder(ws, reader)
	if err != nil {
		return nil, nil, fmt.Errorf("%s: written under the schema %s, which this program cannot read: %w", c.Name, writer, err)
	}
	body, err := t.transcode(b, limit)
	if err != nil {
		return nil, nil, At(err, c.Name)
	}
	msg, err := c.decode(body, limit)
	return msg, nil, err
}
