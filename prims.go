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

// The seven types of the model that are not a type of the Go language. A generated package names each through
// this one (spec/README.md, sections 3 and 4):
//
//	Num        a decimal, exact. JSON: a number, every digit written. msgpack: an array of the coefficient
//	           and the scale.
//	Timestamp  a time in UTC to the millisecond, in the years 0000 to 9999. JSON: "2026-10-26T14:30:00.000Z", read with any offset.
//	           msgpack: milliseconds since 1970, an int.
//	Duration   to the millisecond. JSON: text, an amount and a unit ("5 m", "165.1 s"), read as text or as a
//	           number of milliseconds. msgpack: milliseconds, an int.
//	Json       any JSON value. JSON: the value in place. msgpack: the JSON text.
//	Date       a day, from 0000-01-01 to 9999-12-31. JSON: "2026-10-26". msgpack: days since 1970-01-01, an int.
//	Time       a time of day to the millisecond. JSON: "14:30:00.000". msgpack: milliseconds since midnight,
//	           an int.
//	Money      an amount and a currency. JSON: "12.50 USD". msgpack: an array of the coefficient, the scale and
//	           the currency.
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

// MaxScale is how far from zero the scale of a Num a reader takes may be, each way, in every library (spec/README.md,
// section 1). A Num printed in plain notation has as many digits as its scale, and one compared or added is brought to
// the other's scale, so a few bytes with a large scale are gigabytes to whoever works with them. 1,000 is what PostgreSQL
// lets a column declare, and is past the shortest decimal of any float64.
const MaxScale = 1000

// ParseNum is the Num of a decimal's text, as JSON writes a number: "-12.50", "1.5E+3".
func ParseNum(text string) (Num, error) {
	if !IsNum(text) {
		return Num{}, fmt.Errorf("%q is not a Num: a Num is written like -12.50", text)
	}
	mantissa, exponent := text, int64(0)
	if at := strings.IndexAny(text, "eE"); at >= 0 {
		e, err := strconv.ParseInt(text[at+1:], 10, 64)
		if err != nil {
			return Num{}, fmt.Errorf("a Num's exponent is past the limit of a scale, %d", MaxScale)
		}
		mantissa, exponent = text[:at], e
	}
	scale := -exponent
	if at := strings.IndexByte(mantissa, '.'); at >= 0 {
		scale += int64(len(mantissa) - at - 1)
		mantissa = mantissa[:at] + mantissa[at+1:]
	}
	if scale > MaxScale || scale < -MaxScale {
		return Num{}, fmt.Errorf("a Num's scale %d is past the limit of %d", scale, MaxScale)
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

// Date is a day of the Gregorian calendar, from 0000-01-01 to 9999-12-31: the days a year of four digits writes.
// A Date is made by DateOf, DateOfDays or ParseDate, which refuse any other, so every Date is one a reader takes.
// The zero Date is 1970-01-01.
type Date struct{ days int32 }

// The first and the last Date, in days since 1970-01-01.
const (
	minDateDays = -719528 // 0000-01-01
	maxDateDays = 2932896 // 9999-12-31
)

// DateOf is the Date of a year, a month from 1 to 12 and a day of the month. A day the calendar does not have
// (2026-02-30), or a year outside 0000 to 9999, is refused.
func DateOf(year, month, day int) (Date, error) {
	if year >= 0 && year <= 9999 && month >= 1 && month <= 12 && day >= 1 && day <= 31 {
		t := time.Date(year, time.Month(month), day, 0, 0, 0, 0, time.UTC)
		if t.Day() == day {
			return Date{days: int32(t.Unix() / 86400)}, nil
		}
	}
	return Date{}, fmt.Errorf("the year %d, the month %d and the day %d are not a day from 0000-01-01 to 9999-12-31", year, month, day)
}

// DateOfDays is the Date a count of days after 1970-01-01 is, before it when the count is below zero. A count
// outside the years 0000 to 9999 is refused.
func DateOfDays(days int64) (Date, error) {
	if days < minDateDays || days > maxDateDays {
		return Date{}, fmt.Errorf("the Date of %d days is outside the years 0000 to 9999", days)
	}
	return Date{days: int32(days)}, nil
}

// Days is the count of days from 1970-01-01 to d, below zero before it.
func (d Date) Days() int64 { return int64(d.days) }

// YearMonthDay is d's year, month from 1 to 12, and day of the month.
func (d Date) YearMonthDay() (year, month, day int) {
	t := time.Unix(int64(d.days)*86400, 0).UTC()
	return t.Year(), int(t.Month()), t.Day()
}

// String is d as the JSON form writes it: 2026-10-26.
func (d Date) String() string {
	y, m, day := d.YearMonthDay()
	return fmt.Sprintf("%04d-%02d-%02d", y, m, day)
}

// ParseDate reads a Date as the JSON form writes one: 2026-10-26, four digits of year, two of month, two of day.
func ParseDate(text string) (Date, error) {
	if len(text) == 10 && text[4] == '-' && text[7] == '-' {
		y, okY := digitsOf(text[0:4])
		m, okM := digitsOf(text[5:7])
		day, okD := digitsOf(text[8:10])
		if okY && okM && okD {
			if d, err := DateOf(y, m, day); err == nil {
				return d, nil
			}
		}
	}
	return Date{}, fmt.Errorf("a Date is written 2026-10-26, not %q", text)
}

// MustDate is the Date a generated default writes: the text is a Date of the model.
func MustDate(text string) Date {
	d, err := ParseDate(text)
	if err != nil {
		panic(err)
	}
	return d
}

// digitsOf is the number a run of ASCII digits writes; false when the text is empty or holds anything else.
func digitsOf(text string) (int, bool) {
	n := 0
	for i := 0; i < len(text); i++ {
		if text[i] < '0' || text[i] > '9' {
			return 0, false
		}
		n = n*10 + int(text[i]-'0')
	}
	return n, len(text) > 0
}

// Time is a time of day to the millisecond, from 00:00:00.000 to 23:59:59.999, with no date and no zone. A Time
// is made by TimeOf, TimeOfMillis or ParseTime, which refuse any other. The zero Time is midnight.
type Time struct{ millis int32 }

// dayMillis is the milliseconds of a day: a Time is less.
const dayMillis = 86400000

// TimeOf is the Time of an hour from 0 to 23, a minute and a second from 0 to 59, and a millisecond from 0 to
// 999. Any other is refused: a Time has no leap second.
func TimeOf(hour, minute, second, millis int) (Time, error) {
	if hour < 0 || hour > 23 || minute < 0 || minute > 59 || second < 0 || second > 59 || millis < 0 || millis > 999 {
		return Time{}, fmt.Errorf("the hour %d, the minute %d, the second %d and the millisecond %d are not a time of day", hour, minute, second, millis)
	}
	return Time{millis: int32(((hour*60+minute)*60+second)*1000 + millis)}, nil
}

// TimeOfMillis is the Time a count of milliseconds after midnight is. A count from 0 to 86399999 is a Time, and
// any other is refused.
func TimeOfMillis(millis int64) (Time, error) {
	if millis < 0 || millis >= dayMillis {
		return Time{}, fmt.Errorf("the Time of %d ms is not a time of day: a Time is 0 to 86399999 ms", millis)
	}
	return Time{millis: int32(millis)}, nil
}

// Millis is the count of milliseconds from midnight to t.
func (t Time) Millis() int64 { return int64(t.millis) }

// Clock is t's hour from 0 to 23, minute, second and millisecond.
func (t Time) Clock() (hour, minute, second, millis int) {
	ms := int(t.millis)
	return ms / 3600000, ms / 60000 % 60, ms / 1000 % 60, ms % 1000
}

// String is t as the JSON form writes it: 14:30:00.000, three digits of milliseconds.
func (t Time) String() string {
	h, m, s, ms := t.Clock()
	return fmt.Sprintf("%02d:%02d:%02d.%03d", h, m, s, ms)
}

// ParseTime reads a Time as the JSON form writes one: 14:30:00.000. The point and the fraction may be left
// out, and the fraction may have any number of digits: what is finer than a millisecond is dropped.
func ParseTime(text string) (Time, error) {
	if len(text) >= 8 && text[2] == ':' && text[5] == ':' && (len(text) == 8 || (len(text) > 9 && text[8] == '.')) {
		h, okH := digitsOf(text[0:2])
		m, okM := digitsOf(text[3:5])
		s, okS := digitsOf(text[6:8])
		ms, okF := 0, true
		if len(text) > 8 {
			fraction := text[9:]
			if _, okF = digitsOf(fraction); okF {
				ms, _ = digitsOf((fraction + "00")[:3])
			}
		}
		if okH && okM && okS && okF {
			if t, err := TimeOf(h, m, s, ms); err == nil {
				return t, nil
			}
		}
	}
	return Time{}, fmt.Errorf("a Time is written 14:30:00.000, not %q", text)
}

// MustTime is the Time a generated default writes: the text is a Time of the model.
func MustTime(text string) Time {
	t, err := ParseTime(text)
	if err != nil {
		panic(err)
	}
	return t
}

// Money is an amount in a currency. The amount is a Num, whose scale is held as a Num's is. The currency is a
// code of three upper-case letters, A to Z, like USD: the form of an ISO 4217 code, which is not checked against
// the list. Make a Money with its currency: the zero Money has none, and a reader refuses a Money with none.
type Money struct {
	Amount   Num
	Currency string
}

// IsCurrency says whether code is a currency's code as a Money holds one: three upper-case letters, A to Z.
func IsCurrency(code string) bool {
	if len(code) != 3 {
		return false
	}
	for i := 0; i < 3; i++ {
		if code[i] < 'A' || code[i] > 'Z' {
			return false
		}
	}
	return true
}

// String is m as the JSON form writes it: the amount as a Num is written, a space, the currency: "12.50 USD".
func (m Money) String() string { return string(AppendJSONNum(nil, m.Amount)) + " " + m.Currency }

// ParseMoney reads a Money as the JSON form writes one: an amount, one space, and the currency's code, like
// "12.50 USD". The amount is read as a Num in JSON is, in either notation.
func ParseMoney(text string) (Money, error) {
	parts := strings.Split(text, " ")
	if len(parts) != 2 {
		return Money{}, fmt.Errorf("a Money is an amount, a space and a currency code, like \"12.50 USD\", not %q", text)
	}
	if !IsNum(parts[0]) {
		return Money{}, fmt.Errorf("the Money %q: the amount %q is not a number", text, parts[0])
	}
	if !IsCurrency(parts[1]) {
		return Money{}, fmt.Errorf("the Money %q: the currency %q is not three upper-case letters, like USD", text, parts[1])
	}
	amount, err := ParseNum(parts[0])
	if err != nil {
		return Money{}, fmt.Errorf("the Money %q: %v", text, err)
	}
	return Money{Amount: amount, Currency: parts[1]}, nil
}

// MustMoney is the Money a generated default writes: the text is a Money of the model.
func MustMoney(text string) Money {
	m, err := ParseMoney(text)
	if err != nil {
		panic(err)
	}
	return m
}

const maxDuration = time.Duration(1<<63 - 1)

// maxMillis is the longest Duration in milliseconds, in every library.
const maxMillis = int64(maxDuration / time.Millisecond)

const timestampText = "2006-01-02T15:04:05.000Z"

// The first and the last millisecond of a Timestamp, 0000-01-01T00:00:00.000Z and 9999-12-31T23:59:59.999Z: the
// instants a year of four digits writes. In msgpack and in JSON alike, a reader refuses a Timestamp outside them
// and a writer refuses to write one.
const (
	minTimestampMillis = -62167219200000
	maxTimestampMillis = 253402300799999
)

// --- msgpack ---

// AppendNum writes the Num as an array of two: the coefficient and the scale. The coefficient is an int when
// an int64 holds the coefficient, else a bin: the coefficient in two's complement, the high byte first, in
// the fewest bytes.
func AppendNum(b []byte, n Num) []byte {
	return appendCoefficientScale(AppendArrayLen(b, 2), n)
}

// appendCoefficientScale writes a Num's coefficient and scale, the two values of a Num's array.
func appendCoefficientScale(b []byte, n Num) []byte {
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
	if refused(err) {
		return Num{}, err
	}
	if err != nil {
		return Num{}, r.not("a Num: an array of the coefficient and the scale")
	}
	if count != 2 {
		return Num{}, fmt.Errorf("the array of %d at byte %d is not a Num: a Num is the coefficient and the scale", count, at)
	}
	return r.coefficientScale(at, "Num")
}

// coefficientScale reads a Num's coefficient and scale, the two values of a Num's array that starts at byte at.
func (r *Reader) coefficientScale(at int, what string) (Num, error) {
	var small int64
	var large *big.Int
	var err error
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
			return Num{}, fmt.Errorf("the %d bytes at byte %d are not a %s's coefficient: a coefficient an int holds is written as an int, and a longer one in the fewest bytes", n, start, what)
		}
		large = new(big.Int).SetBytes(raw)
		if raw[0] >= 0x80 {
			large.Sub(large, new(big.Int).Lsh(big.NewInt(1), uint(n)*8))
		}
		r.left--
	} else if small, err = r.Int(); err != nil {
		return Num{}, err
	}
	scale, err := r.Int()
	if err != nil {
		return Num{}, err
	}
	if scale > MaxScale || scale < -MaxScale {
		return Num{}, fmt.Errorf("the %s at byte %d: the scale %d is past the limit of %d", what, at, scale, MaxScale)
	}
	if large == nil {
		return num.New(small, int32(scale)), nil
	}
	return num.FromBigInt(large, int32(scale)), nil
}

// timestampMillis is the milliseconds since 1970 of a Timestamp a writer writes, and an error for one outside the
// years 0000 to 9999.
func timestampMillis(t Timestamp) (int64, error) {
	// Seconds first: UnixMilli overflows on a time.Time past what an int64 of milliseconds holds.
	if s := t.Unix(); s < minTimestampMillis/1000 || s > maxTimestampMillis/1000 {
		return 0, fmt.Errorf("the Timestamp %s is outside the years 0000 to 9999", t.UTC().Format(time.RFC3339Nano))
	}
	return t.UnixMilli(), nil
}

// AppendTimestamp writes the Timestamp as an int: milliseconds since 1970. A Timestamp outside the years 0000 to
// 9999 is refused.
func AppendTimestamp(b []byte, t Timestamp) ([]byte, error) {
	millis, err := timestampMillis(t)
	if err != nil {
		return b, err
	}
	return AppendInt(b, millis), nil
}

// Timestamp reads a count of milliseconds since 1970. A count outside the years 0000 to 9999 is refused.
func (r *Reader) Timestamp() (Timestamp, error) {
	at := r.i
	millis, err := r.Int()
	if err != nil {
		return time.Time{}, err
	}
	if millis < minTimestampMillis || millis > maxTimestampMillis {
		return time.Time{}, fmt.Errorf("the Timestamp of %d ms at byte %d is outside the years 0000 to 9999", millis, at)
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

// AppendDate writes the Date as an int: days since 1970-01-01.
func AppendDate(b []byte, d Date) []byte { return AppendInt(b, int64(d.days)) }

// Date reads a count of days since 1970-01-01. A count outside the years 0000 to 9999 is refused.
func (r *Reader) Date() (Date, error) {
	at := r.i
	days, err := r.Int()
	if err != nil {
		return Date{}, err
	}
	if days < minDateDays || days > maxDateDays {
		return Date{}, fmt.Errorf("the Date of %d days at byte %d is outside the years 0000 to 9999", days, at)
	}
	return Date{days: int32(days)}, nil
}

// AppendTime writes the Time as an int: milliseconds since midnight.
func AppendTime(b []byte, t Time) []byte { return AppendInt(b, int64(t.millis)) }

// Time reads a count of milliseconds since midnight. A count that is not 0 to 86399999 is refused.
func (r *Reader) Time() (Time, error) {
	at := r.i
	millis, err := r.Int()
	if err != nil {
		return Time{}, err
	}
	if millis < 0 || millis >= dayMillis {
		return Time{}, fmt.Errorf("the Time of %d ms at byte %d is not a time of day: a Time is 0 to 86399999 ms", millis, at)
	}
	return Time{millis: int32(millis)}, nil
}

// AppendMoney writes the Money as an array of three: the amount's coefficient and scale, as a Num writes them,
// then the currency, a str.
func AppendMoney(b []byte, m Money) []byte {
	return AppendStr(appendCoefficientScale(AppendArrayLen(b, 3), m.Amount), m.Currency)
}

func (r *Reader) Money() (Money, error) {
	at := r.i
	count, err := r.ArrayLen()
	if refused(err) {
		return Money{}, err
	}
	if err != nil {
		return Money{}, r.not("a Money: an array of the coefficient, the scale and the currency")
	}
	if count != 3 {
		return Money{}, fmt.Errorf("the array of %d at byte %d is not a Money: a Money is the coefficient, the scale and the currency", count, at)
	}
	amount, err := r.coefficientScale(at, "Money")
	if err != nil {
		return Money{}, err
	}
	codeAt := r.i
	code, err := r.Str()
	if err != nil {
		return Money{}, err
	}
	if !IsCurrency(code) {
		return Money{}, fmt.Errorf("the currency %q at byte %d is not three upper-case letters, like USD", code, codeAt)
	}
	return Money{Amount: amount, Currency: code}, nil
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

// AppendJSONTimestamp writes the Timestamp as text, "2026-10-26T14:30:00.000Z". A Timestamp outside the years 0000
// to 9999 is refused.
func AppendJSONTimestamp(b []byte, t Timestamp) ([]byte, error) {
	if _, err := timestampMillis(t); err != nil {
		return b, err
	}
	return append(t.UTC().AppendFormat(append(b, '"'), timestampText), '"'), nil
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
	// An offset can carry a year of four digits past 0000 or 9999 in UTC.
	if millis := t.UnixMilli(); millis < minTimestampMillis || millis > maxTimestampMillis {
		return time.Time{}, fmt.Errorf("the Timestamp %q at byte %d is outside the years 0000 to 9999", text, at)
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

// AppendJSONDate writes the Date as text: "2026-10-26".
func AppendJSONDate(b []byte, d Date) []byte { return AppendJSONStr(b, d.String()) }

func (r *JSONReader) Date() (Date, error) {
	r.space()
	at := r.i
	text, err := r.text("a Date, as text")
	if err != nil {
		return Date{}, err
	}
	d, err := ParseDate(string(text))
	if err != nil {
		return Date{}, fmt.Errorf("%v at byte %d", err, at)
	}
	return d, nil
}

// AppendJSONTime writes the Time as text: "14:30:00.000".
func AppendJSONTime(b []byte, t Time) []byte { return AppendJSONStr(b, t.String()) }

func (r *JSONReader) Time() (Time, error) {
	r.space()
	at := r.i
	text, err := r.text("a Time, as text")
	if err != nil {
		return Time{}, err
	}
	t, err := ParseTime(string(text))
	if err != nil {
		return Time{}, fmt.Errorf("%v at byte %d", err, at)
	}
	return t, nil
}

// AppendJSONMoney writes the Money as text: the amount as a Num is written, a space, the currency: "12.50 USD".
func AppendJSONMoney(b []byte, m Money) []byte { return AppendJSONStr(b, m.String()) }

func (r *JSONReader) Money() (Money, error) {
	r.space()
	at := r.i
	text, err := r.text("a Money, as text")
	if err != nil {
		return Money{}, err
	}
	m, err := ParseMoney(string(text))
	if err != nil {
		return Money{}, fmt.Errorf("%v at byte %d", err, at)
	}
	return m, nil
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
	if err := r.skip(math.MaxInt); err != nil { // the inside of a Json is not the message's nesting
		return nil, err
	}
	return append(Json(nil), r.b[start:r.i]...), nil
}
