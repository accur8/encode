package encode

import (
	"encoding/hex"
	"fmt"
)

// Codec is how one message type goes on the wire, and the hash of the schema the codec writes and reads.
// A generated package states one for each message.
type Codec[T any] struct {
	// Name is the message's name in the model, for an error to say. The name is not on the wire.
	Name string
	// Schema is the schema hash in hex (spec/README.md, section 2).
	Schema string
	// Append writes m after b. A message that holds an enum or a union with no case set cannot be written.
	Append func(m *T, b []byte) ([]byte, error)
	Read   func(m *T, r *Reader) error
	// AppendJSON writes m after b in JSON.
	AppendJSON func(m *T, b []byte) ([]byte, error)
	// ReadJSON reads m from JSON text, straight into m.
	ReadJSON func(m *T, r *JSONReader) error
	// JSONSchema is the message as a JSON Schema: `required` is the fields a writer must give, and a property's
	// `default` is what the field is when the message leaves the field out.
	JSONSchema string
	// Descriptor is the message's descriptor in the JSON form (spec/README.md, section 8): what a reader that
	// holds another schema of the message needs to transcode it (section 10). Empty in a codec generated before
	// descriptors were.
	Descriptor string
}

// CompileDescriptor is the Schema of the codec's Descriptor, and an error when the Descriptor is missing, does
// not compile, or does not have the codec's schema hash.
func (c Codec[T]) CompileDescriptor() (*Schema, error) {
	if c.Descriptor == "" {
		return nil, fmt.Errorf("%s: the codec has no descriptor", c.Name)
	}
	return CompileDescriptorJSON([]byte(c.Descriptor), c.Schema)
}

// CompileDescriptorJSON reads a descriptor in the JSON form and compiles it, and refuses one whose schema hash is
// not `hash` (64 hex digits): a descriptor is trusted for the hash it says it has only when it has that hash.
func CompileDescriptorJSON(text []byte, hash string) (*Schema, error) {
	return compileDescriptorJSON(text, hash, shared.schemaText())
}

func compileDescriptorJSON(text []byte, hash string, limit int) (*Schema, error) {
	d, err := ReadDescriptorJSON(text)
	if err != nil {
		return nil, fmt.Errorf("the descriptor: %w", err)
	}
	s, err := compile(d, limit)
	if err != nil {
		return nil, fmt.Errorf("the descriptor: %w", err)
	}
	if s.HashHex() != hash {
		return nil, fmt.Errorf("the descriptor has the schema hash %s, not %s", s.HashHex(), hash)
	}
	s.size += len(text)
	return s, nil
}

// EncodeJSON is m in JSON.
func (c Codec[T]) EncodeJSON(m *T) ([]byte, error) {
	return c.AppendJSON(m, make([]byte, 0, 1024))
}

// DecodeJSON reads one message from the JSON in b, which must hold that message and nothing after. unknown:
// whether a name the message does not have is refused or passed over.
func (c Codec[T]) DecodeJSON(b []byte, unknown UnknownFields) (*T, error) {
	r := NewJSONReader(b)
	r.PassUnknown = bool(unknown)
	m := new(T)
	if err := c.ReadJSON(m, r); err != nil {
		return nil, err
	}
	if err := r.Done(); err != nil {
		return nil, At(err, c.Name)
	}
	return m, nil
}

// Encode is m in msgpack.
func (c Codec[T]) Encode(m *T) ([]byte, error) { return c.Append(m, nil) }

// Decode reads one message from b, which must hold that message and nothing after.
func (c Codec[T]) Decode(b []byte) (*T, error) { return c.decode(b, shared.depth()) }

func (c Codec[T]) decode(b []byte, limit int) (*T, error) {
	r := newReader(b, limit)
	m := new(T)
	if err := c.Read(m, r); err != nil {
		return nil, err
	}
	if err := r.Done(); err != nil {
		return nil, At(err, c.Name)
	}
	return m, nil
}

// SchemaBytes is the schema hash as the 32 bytes an RPC header carries.
func (c Codec[T]) SchemaBytes() []byte {
	raw, err := hex.DecodeString(c.Schema)
	if err != nil || len(raw) != 32 {
		panic(fmt.Sprintf("encode: the schema hash of %s is not 64 hex digits: %q", c.Name, c.Schema))
	}
	return raw
}

// Endpoint is an endpoint a model declares: its name, its request and its response.
// A generated package states one for each `instance name: Endpoint[Request, Response] {}`.
type Endpoint[Req any, Resp any] struct {
	Name     string
	Request  Codec[Req]
	Response Codec[Resp]
}
