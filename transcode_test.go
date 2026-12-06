package encode

import (
	"bytes"
	"encoding/hex"
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

// A transcoding vector pairs a writer's descriptor with a reader's (vectors/README.md): messages the writer
// writes and what the reader reads from each once transcoded, or the refusal of the pair, or of a message.
type transcodeGroup struct {
	About    string          `json:"about"`
	Writer   json.RawMessage `json:"writer"`
	Reader   json.RawMessage `json:"reader"`
	Refused  string          `json:"refused"`
	Messages []struct {
		Writer        json.RawMessage `json:"writer"`
		WriterMsgpack string          `json:"writerMsgpack"`
		Reader        json.RawMessage `json:"reader"`
	} `json:"messages"`
	RefusedMessages []struct {
		Writer json.RawMessage `json:"writer"`
		At     string          `json:"at"`
	} `json:"refusedMessages"`
}

func compileVector(t *testing.T, where string, raw json.RawMessage) *Schema {
	t.Helper()
	d, err := ReadDescriptorJSON(raw)
	if err != nil {
		t.Fatalf("%s: %v", where, err)
	}
	s, err := Compile(d)
	if err != nil {
		t.Fatalf("%s: %v", where, err)
	}
	return s
}

// TestTranscodeVectors runs every vector of vectors/resolve/: the writer's message is written by the writer's
// Schema, transcoded, read by the reader's Schema, and written as JSON by the reader's.
func TestTranscodeVectors(t *testing.T) {
	files, err := filepath.Glob("vectors/resolve/*.json")
	if err != nil || len(files) == 0 {
		t.Fatalf("no transcoding vector files: %v", err)
	}
	for _, file := range files {
		raw, err := os.ReadFile(file)
		if err != nil {
			t.Fatal(err)
		}
		var groups []transcodeGroup
		if err := json.Unmarshal(raw, &groups); err != nil {
			t.Fatalf("%s: %v", file, err)
		}
		for _, g := range groups {
			where := file + ": " + g.About
			writer := compileVector(t, where+": the writer", g.Writer)
			reader := compileVector(t, where+": the reader", g.Reader)
			tc, err := NewTranscoder(writer, reader)
			if g.Refused != "" {
				if err == nil || err.Error() != g.Refused {
					t.Errorf("%s: %v; want the refusal %q", where, err, g.Refused)
				}
				continue
			}
			if err != nil {
				t.Errorf("%s: %v", where, err)
				continue
			}
			for i, m := range g.Messages {
				var packed []byte
				if m.WriterMsgpack != "" {
					packed, err = hex.DecodeString(m.WriterMsgpack)
				} else {
					var v Value
					if v, err = writer.DecodeJSON(m.Writer, RefuseUnknown); err == nil {
						packed, err = writer.Encode(v)
					}
				}
				if err != nil {
					t.Errorf("%s: message %d: the writer: %v", where, i, err)
					continue
				}
				out, err := tc.Transcode(packed)
				if err != nil {
					t.Errorf("%s: message %d: %v", where, i, err)
					continue
				}
				v, err := reader.Decode(out)
				if err != nil {
					t.Errorf("%s: message %d: the reader reads %x: %v", where, i, out, err)
					continue
				}
				text, err := reader.EncodeJSON(v)
				if want := compact(t, m.Reader); err != nil || !bytes.Equal(text, want) {
					t.Errorf("%s: message %d: the reader has %s, %v; want %s", where, i, text, err, want)
				}
			}
			for i, m := range g.RefusedMessages {
				v, err := writer.DecodeJSON(m.Writer, RefuseUnknown)
				if err != nil {
					t.Fatalf("%s: refused message %d: the writer: %v", where, i, err)
				}
				packed, err := writer.Encode(v)
				if err != nil {
					t.Fatalf("%s: refused message %d: the writer: %v", where, i, err)
				}
				if _, err := tc.Transcode(packed); err == nil || !strings.HasPrefix(err.Error(), m.At) {
					t.Errorf("%s: refused message %d: %v; want an error at %q", where, i, err, m.At)
				}
			}
		}
	}
}

// Every message cut short is refused, never read past its end.
func TestTranscodeShortMessages(t *testing.T) {
	raw, err := os.ReadFile("vectors/resolve/fields.json")
	if err != nil {
		t.Fatal(err)
	}
	var groups []transcodeGroup
	if err := json.Unmarshal(raw, &groups); err != nil {
		t.Fatal(err)
	}
	for _, g := range groups {
		if g.Refused != "" {
			continue
		}
		writer := compileVector(t, g.About, g.Writer)
		tc, err := NewTranscoder(writer, compileVector(t, g.About, g.Reader))
		if err != nil {
			t.Fatal(err)
		}
		for _, m := range g.Messages {
			if m.WriterMsgpack != "" {
				continue
			}
			v, err := writer.DecodeJSON(m.Writer, RefuseUnknown)
			if err != nil {
				t.Fatal(err)
			}
			packed, err := writer.Encode(v)
			if err != nil {
				t.Fatal(err)
			}
			for n := 0; n < len(packed); n++ {
				if out, err := tc.Transcode(packed[:n]); err == nil {
					t.Errorf("%s: the first %d of %d bytes transcode to %x", g.About, n, len(packed), out)
				}
			}
			if _, err := tc.Transcode(append(packed, 0x00)); err == nil {
				t.Errorf("%s: a byte after the message is not refused", g.About)
			}
		}
	}
}

// A descriptor is compiled only for the hash it has.
func TestCompileDescriptorJSON(t *testing.T) {
	text := []byte(`{"types":[],"root":"Str"}`)
	s, err := CompileDescriptorJSON(text, "")
	if err == nil || !strings.HasPrefix(err.Error(), "the descriptor has the schema hash ") {
		t.Fatalf("%v, %v", s, err)
	}
	str, _ := Compile(&Descriptor{Root: Type{Kind: TStr}})
	want := str.HashHex()
	if _, err := CompileDescriptorJSON(text, want); err != nil {
		t.Fatal(err)
	}
	c := Codec[string]{Name: "S", Schema: want, Descriptor: string(text)}
	if s, err := c.CompileDescriptor(); err != nil || s.HashHex() != want {
		t.Fatalf("%v, %v", s, err)
	}
	if _, err := (Codec[string]{Name: "S", Schema: want}).CompileDescriptor(); err == nil {
		t.Fatal("a codec with no descriptor compiles")
	}
}

// Two schemas of one hash: Transcode answers the message as it is.
func TestTranscodeSameSchema(t *testing.T) {
	d := &Descriptor{Root: Type{Kind: TStr}}
	s, err := Compile(d)
	if err != nil {
		t.Fatal(err)
	}
	tc, err := NewTranscoder(s, s)
	if err != nil {
		t.Fatal(err)
	}
	msg := AppendStr(nil, "x")
	if out, err := tc.Transcode(msg); err != nil || !bytes.Equal(out, msg) {
		t.Fatalf("%x, %v", out, err)
	}
}
