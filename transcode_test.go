package encode

import (
	"bytes"
	"encoding/hex"
	"encoding/json"
	"fmt"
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
	Deep []struct {
		About   string       `json:"about"`
		Msgpack repeatedText `json:"msgpack"`
		Reader  repeatedText `json:"reader"`
		Refused string       `json:"refused"`
	} `json:"deep"`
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
			for _, d := range g.Deep {
				out, err := tc.Transcode(d.Msgpack.bytes(t))
				if d.Refused != "" {
					if err == nil || !strings.HasSuffix(err.Error(), d.Refused) {
						t.Errorf("%s: %s: %s; want the refusal %q", where, d.About, short(err), d.Refused)
					}
					continue
				}
				if err != nil || !bytes.Equal(out, d.Reader.bytes(t)) {
					t.Errorf("%s: %s: rewritten otherwise, %s", where, d.About, short(err))
					continue
				}
				if _, err := reader.Decode(out); err != nil {
					t.Errorf("%s: %s: the reader: %s", where, d.About, short(err))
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

// deep is a msgpack value nested n levels: opening n times over, then nil.
func deep(n int, opening ...byte) []byte {
	return append(bytes.Repeat(opening, n), 0xc0)
}

// TestSkipDeep: a value is read past without a call for each level, and no deeper than the limit.
func TestSkipDeep(t *testing.T) {
	for name, form := range map[string]struct {
		opening []byte
		keys    bool
	}{
		"arrays":                      {opening: []byte{0x91}},
		"maps, each the value of one": {opening: []byte{0x81, 0x01}},
		"maps, each the key of one":   {opening: []byte{0x81}, keys: true},
	} {
		message := func(levels int) []byte {
			b := deep(levels, form.opening...)
			if form.keys {
				b = append(b, make([]byte, levels)...)
			}
			return append(b, 0x07)
		}
		r := NewReader(message(DefaultMaxDepth))
		if err := r.Skip(); err != nil {
			t.Fatalf("%s: %v", name, err)
		}
		if i, err := r.Int(); err != nil || i != 7 || r.Done() != nil {
			t.Fatalf("%s: the value after is %d, %v", name, i, err)
		}
		want := fmt.Sprintf("the message nests deeper than the limit of %d levels at byte %d", DefaultMaxDepth, DefaultMaxDepth*len(form.opening))
		for _, levels := range []int{DefaultMaxDepth + 1, 1_000_000} {
			if err := NewReader(message(levels)).Skip(); err == nil || err.Error() != want {
				t.Errorf("%s, %d levels: %v; want %q", name, levels, err, want)
			}
		}
	}
	if err := NewReader(bytes.Repeat([]byte{0x91}, 200)).Skip(); err == nil || err.Error() != "an array of 1 values at byte 200, and the message has 0 bytes left" {
		t.Fatalf("arrays cut short: %v", err)
	}
}

// TestSkip: each value is read past to its end, and a value cut short or of no type is refused where it is.
func TestSkip(t *testing.T) {
	for _, text := range []string{"07", "ff", "c0", "c2", "c3", "cd0102", "a178", "d90178", "c40109", "90", "80", "dc0000", "de0000",
		"93019202c003", "82a161930102c3a16281a16301", "929182010203049105"} {
		b, err := hex.DecodeString(text)
		if err != nil {
			t.Fatal(err)
		}
		r := NewReader(append(b, 0x07))
		if err := r.Skip(); err != nil || r.i != len(b) {
			t.Errorf("%s: read to byte %d of %d, %v", text, r.i, len(b), err)
		}
	}
	for text, want := range map[string]string{
		"":           "expected a value and found the end of the message at byte 0",
		"ca00000000": "expected a value and found a float at byte 0",
		"c1":         "expected a value and found the msgpack byte 0xc1 at byte 0",
		"cd01":       "the message ends inside an integer at byte 0",
		"c403aa":     "the message ends inside 3 bytes at byte 2",
		"92a178":     "expected a value and found the end of the message at byte 3",
		"9201a378":   "the message ends inside a string of 3 bytes at byte 3",
		"929101c1":   "expected a value and found the msgpack byte 0xc1 at byte 3",
		"919301":     "an array of 3 values at byte 2, and the message has 1 bytes left",
		"918201":     "a map of 2 entries at byte 2, and the message has 1 bytes left",
		"8191c0":     "2 values are still to come at byte 2, and the message has 1 bytes left",
	} {
		b, err := hex.DecodeString(text)
		if err != nil {
			t.Fatal(err)
		}
		got := ""
		if err := NewReader(b).Skip(); err != nil {
			got = err.Error()
		}
		if got != want {
			t.Errorf("%s:\n got  %s\n want %s", text, got, want)
		}
	}
}
