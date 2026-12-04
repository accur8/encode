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
func (c Codec[T]) Decode(b []byte) (*T, error) {
	r := NewReader(b)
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
