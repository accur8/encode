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
	Deep []struct {
		About   string       `json:"about"`
		JSON    repeatedText `json:"json"`
		Msgpack repeatedText `json:"msgpack"`
		Reads   repeatedText `json:"reads"`
		Refused string       `json:"refused"`
	} `json:"deep"`
}

// repeatedText is a long input by a rule: each text so many times over, once when times is not given.
type repeatedText []struct {
	Text  string `json:"text"`
	Times *int   `json:"times"`
}

func (r repeatedText) text() string {
	var b strings.Builder
	for _, part := range r {
		times := 1
		if part.Times != nil {
			times = *part.Times
		}
		b.WriteString(strings.Repeat(part.Text, times))
	}
	return b.String()
}

func (r repeatedText) bytes(t *testing.T) []byte {
	b, err := hex.DecodeString(r.text())
	if err != nil {
		t.Fatal(err)
	}
	return b
}

// short is an error's start and end: the place of one met deep in a message is long.
func short(err error) string {
	if err == nil {
		return "no error"
	}
	if s := err.Error(); len(s) > 300 {
		return s[:100] + " ... " + s[len(s)-200:]
	}
	return err.Error()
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
			for _, d := range group.Deep {
				if d.Refused != "" {
					var err error
					if d.JSON != nil {
						_, err = s.DecodeJSON([]byte(d.JSON.text()), RefuseUnknown)
					} else {
						_, err = s.Decode(d.Msgpack.bytes(t))
					}
					if err == nil || !strings.HasSuffix(err.Error(), d.Refused) {
						t.Errorf("%s: %s: %s; want the refusal %q", where, d.About, short(err), d.Refused)
					}
					continue
				}
				// Each form given is read, and the value is written in each.
				var values []Value
				for _, form := range []repeatedText{d.JSON, d.Reads} {
					if form != nil {
						v, err := s.DecodeJSON([]byte(form.text()), RefuseUnknown)
						if err != nil {
							t.Errorf("%s: %s: JSON: %s", where, d.About, short(err))
							continue
						}
						values = append(values, v)
					}
				}
				if d.Msgpack != nil {
					v, err := s.Decode(d.Msgpack.bytes(t))
					if err != nil {
						t.Errorf("%s: %s: msgpack: %s", where, d.About, short(err))
						continue
					}
					values = append(values, v)
				}
				for i, v := range values {
					if d.JSON != nil {
						if text, err := s.EncodeJSON(v); err != nil || string(text) != d.JSON.text() {
							t.Errorf("%s: %s: value %d is written in JSON otherwise, %s", where, d.About, i, short(err))
						}
					}
					if d.Msgpack != nil {
						if b, err := s.Encode(v); err != nil || !bytes.Equal(b, d.Msgpack.bytes(t)) {
							t.Errorf("%s: %s: value %d is written in msgpack otherwise, %s", where, d.About, i, short(err))
						}
					}
				}
			}
		}
	}
}
