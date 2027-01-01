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

// A vector file is a list of groups: one type, values of the type in both forms, and inputs a reader refuses
// (vectors/README.md).
type vectorGroup struct {
	About      string          `json:"about"`
	Descriptor json.RawMessage `json:"descriptor"`
	Text       string          `json:"text"`
	Hash       string          `json:"hash"`
	// RefusedDescriptor: compiling the descriptor is refused with this error, and the group has nothing else.
	RefusedDescriptor string `json:"refusedDescriptor"`
	Values            []struct {
		JSON    json.RawMessage   `json:"json"`
		Msgpack string            `json:"msgpack"`
		Reads   []json.RawMessage `json:"reads"`
	} `json:"values"`
	Refused []struct {
		JSON json.RawMessage `json:"json"`
		// Text is a text for the JSON reader that is not JSON, in place of JSON.
		Text    string `json:"text"`
		Msgpack string `json:"msgpack"`
		At      string `json:"at"`
	} `json:"refused"`
}

func compact(t *testing.T, raw json.RawMessage) []byte {
	var b bytes.Buffer
	if err := json.Compact(&b, raw); err != nil {
		t.Fatal(err)
	}
	return b.Bytes()
}

// TestVectors runs every vector of vectors/ through the Schema of the vector's descriptor. With
// ENCODE_PRINT_VECTORS set, the test prints what the library makes of each vector and holds nothing.
func TestVectors(t *testing.T) {
	files, err := filepath.Glob("vectors/*.json")
	if err != nil || len(files) == 0 {
		t.Fatalf("no vector files: %v", err)
	}
	print := os.Getenv("ENCODE_PRINT_VECTORS") != ""
	for _, file := range files {
		raw, err := os.ReadFile(file)
		if err != nil {
			t.Fatal(err)
		}
		var groups []vectorGroup
		if err := json.Unmarshal(raw, &groups); err != nil {
			t.Fatalf("%s: %v", file, err)
		}
		for g, group := range groups {
			where := file + ": " + group.About
			d, err := ReadDescriptorJSON(group.Descriptor)
			if err != nil {
				t.Errorf("%s: the descriptor: %v", where, err)
				continue
			}
			if group.RefusedDescriptor != "" {
				if _, err := Compile(d); err == nil || err.Error() != group.RefusedDescriptor {
					t.Errorf("%s: %v; want the refusal %q", where, err, group.RefusedDescriptor)
				}
				continue
			}
			again, err := d.JSON()
			if err != nil || !bytes.Equal(again, compact(t, group.Descriptor)) {
				t.Errorf("%s: the descriptor is written back as %s, %v", where, again, err)
			}
			packed, err := d.Msgpack()
			if err == nil {
				var back *Descriptor
				if back, err = ReadDescriptor(packed); err == nil {
					if text, _ := back.JSON(); !bytes.Equal(text, again) {
						t.Errorf("%s: the descriptor through msgpack is %s", where, text)
					}
				}
			}
			if err != nil {
				t.Errorf("%s: the descriptor in msgpack: %v", where, err)
			}
			s, err := Compile(d)
			if err != nil {
				t.Errorf("%s: %v", where, err)
				continue
			}
			if print {
				t.Logf("%s group %d text %s hash %s", file, g, s.CanonicalText(), s.HashHex())
			} else if s.CanonicalText() != group.Text || s.HashHex() != group.Hash {
				t.Errorf("%s: text %s hash %s; want %s %s", where, s.CanonicalText(), s.HashHex(), group.Text, group.Hash)
			}
			for i, v := range group.Values {
				want := compact(t, v.JSON)
				value, err := s.DecodeJSON(want, RefuseUnknown)
				if err != nil {
					t.Errorf("%s: value %d: %v", where, i, err)
					continue
				}
				packed, err := s.Encode(value)
				if err != nil {
					t.Errorf("%s: value %d: %v", where, i, err)
					continue
				}
				if print {
					t.Logf("%s group %d value %d msgpack %s", file, g, i, hex.EncodeToString(packed))
				} else if hex.EncodeToString(packed) != v.Msgpack {
					t.Errorf("%s: value %d: msgpack %s; want %s", where, i, hex.EncodeToString(packed), v.Msgpack)
				}
				back, err := s.Decode(packed)
				if err != nil {
					t.Errorf("%s: value %d read back: %v", where, i, err)
					continue
				}
				text, err := s.EncodeJSON(back)
				if err != nil || !bytes.Equal(text, want) {
					t.Errorf("%s: value %d: JSON %s, %v; want %s", where, i, text, err, want)
				}
				for j, other := range v.Reads {
					value, err := s.DecodeJSON(other, RefuseUnknown)
					if err != nil {
						t.Errorf("%s: value %d read %d: %v", where, i, j, err)
						continue
					}
					if got, err := s.Encode(value); err != nil || !bytes.Equal(got, packed) {
						t.Errorf("%s: value %d read %d: msgpack %x, %v; want %x", where, i, j, got, err, packed)
					}
				}
			}
			for i, r := range group.Refused {
				var err error
				if r.Msgpack != "" {
					b, herr := hex.DecodeString(r.Msgpack)
					if herr != nil {
						t.Fatalf("%s: refused %d: %v", where, i, herr)
					}
					_, err = s.Decode(b)
				} else if r.Text != "" {
					_, err = s.DecodeJSON([]byte(r.Text), RefuseUnknown)
				} else {
					_, err = s.DecodeJSON(r.JSON, RefuseUnknown)
				}
				if print {
					t.Logf("%s group %d refused %d: %v", file, g, i, err)
				} else if err == nil || !strings.HasPrefix(err.Error(), r.At) {
					t.Errorf("%s: refused %d: %v; want an error at %q", where, i, err, r.At)
				}
			}
		}
	}
}
