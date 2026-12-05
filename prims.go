package encode

import (
	"encoding/json"
	"fmt"
	"math"
	"math/big"
	"strconv"
	"strings"
	"time"

	"github.com/accur8/encode/num"
)

// The four types of the model that are not a type of the Go language. A generated package names each through
// this one (spec/README.md, sections 3 and 4):
//
//	Num        a decimal, exact. JSON: a number, every digit written. msgpack: an array of the coefficient
//	           and the scale.
//	Timestamp  a time in UTC to the millisecond. JSON: "2026-10-26T14:30:00.000Z", read with any offset.
//	           msgpack: milliseconds since 1970, an int.
//	Duration   to the millisecond. JSON: text, an amount and a unit ("5 m", "165.1 s"), read as text or as a
//	           number of milliseconds. msgpack: milliseconds, an int.
//	Json       any JSON value. JSON: the value in place. msgpack: the JSON text.
//
// A Timestamp and a Duration are held to the millisecond: a finer part of a Go value is dropped when the value
// is written.
//
// A Num is a coefficient and a scale: 12.50 is the coefficient 1250 and the scale 2. The scale is held, so
// 1.5 and 1.50 are two Nums that are equal as numbers. The zero Num is 0.
type (
	Num       = num.Num
	Timestamp = time.Time
	Duration  = time.Duration
	Json      = json.RawMessage
)

// IsNum says whether text is a decimal number as JSON writes one: an optional minus, digits with no leading
// zero, an optional fraction, an optional exponent.
func IsNum[T ~string | ~[]byte](text T) bool {
	i, n := 0, len(text)
	if i < n && text[i] == '-' {
		i++
	}
	digits := func() bool {
		start := i
		for i < n && text[i] >= '0' && text[i] <= '9' {
			i++
		}
		return i > start
	}
	whole := i
	if !digits() || (text[whole] == '0' && i-whole > 1) {
		return false
	}
	if i < n && text[i] == '.' {
		i++
		if !digits() {
			return false
		}
	}
	if i < n && (text[i] == 'e' || text[i] == 'E') {
		i++
		if i < n && (text[i] == '+' || text[i] == '-') {
			i++
		}
		if !digits() {
			return false
		}
	}
	return i == n
}

// ParseNum is the Num of a decimal's text, as JSON writes a number: "-12.50", "1.5E+3".
func ParseNum(text string) (Num, error) {
	if !IsNum(text) {
		return Num{}, fmt.Errorf("%q is not a Num: a Num is written like -12.50", text)
	}
	mantissa, exponent := text, int64(0)
	if at := strings.IndexAny(text, "eE"); at >= 0 {
		e, err := strconv.ParseInt(text[at+1:], 10, 64)
		if err != nil {
			return Num{}, fmt.Errorf("the Num %s: the exponent is past what a scale holds, 32 bits", text)
		}
		mantissa, exponent = text[:at], e
	}
	scale := -exponent
	if at := strings.IndexByte(mantissa, '.'); at >= 0 {
		scale += int64(len(mantissa) - at - 1)
		mantissa = mantissa[:at] + mantissa[at+1:]
	}
	if scale > math.MaxInt32 || scale < math.MinInt32 {
		return Num{}, fmt.Errorf("the Num %s: the scale %d is past what a scale holds, 32 bits", text, scale)
	}
	if len(mantissa) <= 18 {
		c, _ := strconv.ParseInt(mantissa, 10, 64)
		return num.New(c, int32(scale)), nil
	}
	c, _ := new(big.Int).SetString(mantissa, 10)
	return num.FromBigInt(c, int32(scale)), nil
}

// MustNum is the Num a generated default writes: the text is a number of the model.
func MustNum(text string) Num {
	n, err := ParseNum(text)
	if err != nil {
		panic(err)
	}
	return n
}

// millisOf is amount times unit, in whole milliseconds, a part of a millisecond dropped. amount is a decimal's
// text (IsNum) and unit is how many milliseconds one of the amount's unit is.
func millisOf(amount string, unit int64) (int64, bool) {
	mantissa, exponent := amount, 0
	if at := strings.IndexAny(amount, "eE"); at >= 0 {
		e, err := strconv.Atoi(amount[at+1:])
		if err != nil || e > 30 || e < -30 {
			return 0, false
		}
		mantissa, exponent = amount[:at], e
	}
	if at := strings.IndexByte(mantissa, '.'); at >= 0 {
		exponent -= len(mantissa) - at - 1
		mantissa = mantissa[:at] + mantissa[at+1:]
	}
	if len(mantissa) > 60 {
		return 0, false
	}
	value, ok := new(big.Int).SetString(mantissa, 10)
	if !ok {
		return 0, false
	}
	value.Mul(value, big.NewInt(unit))
	scale := new(big.Int).Exp(big.NewInt(10), big.NewInt(int64(max(exponent, -exponent))), nil)
	if exponent >= 0 {
		value.Mul(value, scale)
	} else {
		value.Quo(value, scale)
	}
	if !value.IsInt64() {
		return 0, false
	}
	return value.Int64(), true
}

// durationUnits are the units a Duration's text takes, in milliseconds.
var durationUnits = map[string]int64{"ms": 1, "s": 1000, "m": 60000, "h": 3600000}

// DurationText is a Duration as text that ParseDuration reads back: a whole number of the largest of h, m and
// s that divides the duration ("2 h", "90 m", "45 s"), else seconds with the milliseconds as decimals when the
// duration is a second or more ("165.1 s"), else milliseconds ("250 ms"). Zero is "0 s".
func DurationText(d Duration) string {
	ms := d.Milliseconds()
	if ms == 0 {
		return "0 s"
	}
	for _, u := range []struct {
		name   string
		millis int64
	}{{"h", 3600000}, {"m", 60000}, {"s", 1000}} {
		if ms%u.millis == 0 {
			return strconv.FormatInt(ms/u.millis, 10) + " " + u.name
		}
	}
	abs, sign := ms, ""
	if abs < 0 {
		abs, sign = -abs, "-"
	}
	if abs < 1000 {
		return strconv.FormatInt(ms, 10) + " ms"
	}
	return fmt.Sprintf("%s%d.%s s", sign, abs/1000, strings.TrimRight(fmt.Sprintf("%03d", abs%1000), "0"))
}

// ParseDuration reads a Duration written as text: a decimal amount, white space, and a unit (ms, s, m or h),
// like "165.1 s". The amount is exact, so 165.1 s is 165100 ms; a part of a millisecond is dropped.
func ParseDuration(text string) (Duration, error) {
	parts := strings.Fields(text)
	if len(parts) != 2 {
		return 0, fmt.Errorf("a Duration is an amount and a unit (ms, s, m or h), like \"165.1 s\", not %q", text)
	}
	unit, ok := durationUnits[parts[1]]
	if !ok {
		return 0, fmt.Errorf("the Duration %q: the unit %q is not one of ms, s, m or h", text, parts[1])
	}
	if !IsNum(parts[0]) {
		return 0, fmt.Errorf("the Duration %q: the amount %q is not a number", text, parts[0])
	}
	millis, ok := millisOf(parts[0], unit)
	if !ok || millis > maxMillis || millis < -maxMillis {
		return 0, fmt.Errorf("the Duration %q is longer than a Duration holds", text)
	}
	return time.Duration(millis) * time.Millisecond, nil
}

const maxDuration = time.Duration(1<<63 - 1)

// maxMillis is the longest Duration in milliseconds, in every library.
const maxMillis = int64(maxDuration / time.Millisecond)

const timestampText = "2006-01-02T15:04:05.000Z"

// --- msgpack ---

// AppendNum writes the Num as an array of two: the coefficient and the scale. The coefficient is an int when
// an int64 holds the coefficient, else a bin: the coefficient in two's complement, the high byte first, in
// the fewest bytes.
func AppendNum(b []byte, n Num) []byte {
	b = AppendArrayLen(b, 2)
	if c, small := n.Coeff64(); small {
		b = AppendInt(b, c)
	} else if c := n.BigCoeff(); c.IsInt64() {
		b = AppendInt(b, c.Int64())
	} else {
		b = AppendBytes(b, twosComplement(c))
	}
	return AppendInt(b, int64(n.Scale()))
}

// twosComplement is c in two's complement, the high byte first, in the fewest bytes.
func twosComplement(c *big.Int) []byte {
	if c.Sign() >= 0 {
		return c.FillBytes(make([]byte, c.BitLen()/8+1))
	}
	size := new(big.Int).Not(c).BitLen()/8 + 1
	wrapped := new(big.Int).Lsh(big.NewInt(1), uint(size)*8)
	return wrapped.Add(wrapped, c).FillBytes(make([]byte, size))
}

func (r *Reader) Num() (Num, error) {
	at := r.i
	count, err := r.ArrayLen()
	if err != nil {
		return Num{}, r.not("a Num: an array of the coefficient and the scale")
	}
	if count != 2 {
		return Num{}, fmt.Errorf("the array of %d at byte %d is not a Num: a Num is the coefficient and the scale", count, at)
	}
	var small int64
	var large *big.Int
	if r.i < len(r.b) && r.b[r.i] >= 0xc4 && r.b[r.i] <= 0xc6 {
		start := r.i
		n, err := r.length(1<<(r.b[r.i]-0xc4), "bytes")
		if err != nil {
			return Num{}, err
		}
		raw, ok := r.take(n)
		if !ok {
			return Num{}, fmt.Errorf("the message ends inside %d bytes at byte %d", n, r.i)
		}
		// Nine bytes or more in the fewest bytes is a coefficient no int64 holds: one number has one form.
		if n < 9 || (raw[0] == 0x00 && raw[1] < 0x80) || (raw[0] == 0xff && raw[1] >= 0x80) {
			return Num{}, fmt.Errorf("the %d bytes at byte %d are not a Num's coefficient: a coefficient an int holds is written as an int, and a longer one in the fewest bytes", n, start)
		}
		large = new(big.Int).SetBytes(raw)
		if raw[0] >= 0x80 {
			large.Sub(large, new(big.Int).Lsh(big.NewInt(1), uint(n)*8))
		}
	} else if small, err = r.Int(); err != nil {
		return Num{}, err
	}
	scale, err := r.Int()
	if err != nil {
		return Num{}, err
	}
	if scale > math.MaxInt32 || scale < math.MinInt32 {
		return Num{}, fmt.Errorf("the Num at byte %d: the scale %d is past what a scale holds, 32 bits", at, scale)
	}
	if large == nil {
		return num.New(small, int32(scale)), nil
	}
	return num.FromBigInt(large, int32(scale)), nil
}

func AppendTimestamp(b []byte, t Timestamp) []byte { return AppendInt(b, t.UnixMilli()) }

func (r *Reader) Timestamp() (Timestamp, error) {
	millis, err := r.Int()
	if err != nil {
		return time.Time{}, err
	}
	return time.UnixMilli(millis).UTC(), nil
}

func AppendDuration(b []byte, d Duration) []byte { return AppendInt(b, d.Milliseconds()) }

// Duration reads a count of milliseconds. A count longer than a Duration holds, about 292 years, is refused.
func (r *Reader) Duration() (Duration, error) {
	at := r.i
	millis, err := r.Int()
	if err != nil {
		return 0, err
	}
	if millis > maxMillis || millis < -maxMillis {
		return 0, fmt.Errorf("the Duration of %d ms at byte %d is longer than a Duration holds", millis, at)
	}
	return time.Duration(millis) * time.Millisecond, nil
}

// AppendJson writes the JSON text. A Json that holds nothing is null.
func AppendJson(b []byte, j Json) []byte {
	if len(j) == 0 {
		return AppendStr(b, "null")
	}
	return AppendStr(b, string(j))
}

func (r *Reader) Json() (Json, error) {
	at := r.i
	text, err := r.Str()
	if err != nil {
		return nil, err
	}
	if !json.Valid([]byte(text)) {
		return nil, fmt.Errorf("the text at byte %d is not JSON", at)
	}
	return Json(text), nil
}

// --- JSON ---

// AppendJSONNum writes the Num as a number that reads back to the same coefficient and scale. The number is in
// plain notation, the scale's digits after the point (12.50), when the scale is zero or more and the number
// has at most six zeros after the point before the first digit; else with an exponent (1E+3, 1.5E-9).
func AppendJSONNum(b []byte, n Num) []byte {
	c, small := n.Coeff64()
	if small && n.Scale() == 0 {
		return strconv.AppendInt(b, c, 10)
	}
	var digits string
	negative := n.Sign() < 0
	if small && c != math.MinInt64 {
		digits = strconv.FormatInt(max(c, -c), 10)
	} else {
		digits = n.BigCoeff().Abs(n.BigCoeff()).String()
	}
	// exponent is the power of ten of the first digit.
	exponent := int64(len(digits)) - 1 - int64(n.Scale())
	if n.Scale() >= 0 && exponent >= -6 {
		return append(b, n.String()...)
	}
	if negative {
		b = append(b, '-')
	}
	b = append(b, digits[0])
	if len(digits) > 1 {
		b = append(append(b, '.'), digits[1:]...)
	}
	b = append(b, 'E')
	if exponent >= 0 {
		b = append(b, '+')
	}
	return strconv.AppendInt(b, exponent, 10)
}

func (r *JSONReader) Num() (Num, error) {
	text, err := r.number()
	if err != nil {
		return Num{}, err
	}
	n, err := ParseNum(string(text))
	if err != nil {
		return Num{}, fmt.Errorf("%v, at byte %d", err, r.i-len(text))
	}
	return n, nil
}

func AppendJSONTimestamp(b []byte, t Timestamp) []byte {
	return append(t.UTC().AppendFormat(append(b, '"'), timestampText), '"')
}

func (r *JSONReader) Timestamp() (Timestamp, error) {
	r.space()
	at := r.i
	text, err := r.text("a Timestamp, as text")
	if err != nil {
		return time.Time{}, err
	}
	t, err := time.Parse(time.RFC3339Nano, strings.TrimSpace(string(text)))
	if err != nil {
		return time.Time{}, fmt.Errorf("a Timestamp is written 2026-10-26T14:30:00Z, not %q at byte %d", text, at)
	}
	return t.UTC().Truncate(time.Millisecond), nil
}

func AppendJSONDuration(b []byte, d Duration) []byte {
	return AppendJSONStr(b, DurationText(d))
}

func (r *JSONReader) Duration() (Duration, error) {
	r.space()
	at := r.i
	if r.i < len(r.b) && r.b[r.i] == '"' {
		text, err := r.text("a Duration")
		if err != nil {
			return 0, err
		}
		d, err := ParseDuration(string(text))
		if err != nil {
			return 0, fmt.Errorf("%v at byte %d", err, at)
		}
		return d, nil
	}
	text, err := r.number()
	if err != nil {
		return 0, r.not(`a Duration: text like "165.1 s", or a number of milliseconds`)
	}
	millis, ok := int64(0), IsNum(text)
	if ok {
		millis, ok = millisOf(string(text), 1)
	}
	if !ok || millis > maxMillis || millis < -maxMillis {
		return 0, fmt.Errorf("the number %s at byte %d is not a number of milliseconds a Duration holds", text, at)
	}
	return time.Duration(millis) * time.Millisecond, nil
}

// AppendJSONJson writes the value in place. A Json that holds nothing is null.
func AppendJSONJson(b []byte, j Json) []byte {
	if len(j) == 0 {
		return AppendJSONNull(b)
	}
	return append(b, j...)
}

// Json reads one value of any kind and answers the value's text.
func (r *JSONReader) Json() (Json, error) {
	r.space()
	start := r.i
	if err := r.Skip(); err != nil {
		return nil, err
	}
	return append(Json(nil), r.b[start:r.i]...), nil
}
