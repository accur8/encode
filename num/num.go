// Package num is the Num of a model: an arbitrary-precision decimal, 34 significant digits, HALF_EVEN
// (IEEE decimal128 arithmetic, which is also what v1 computed with). It renders in plain notation.
//
// A Num is immutable. Scale is the number of digits after the decimal point (negative when the
// coefficient carries trailing powers of ten), exactly as in java.math.BigDecimal. The coefficient
// lives in an int64 while it fits and in a big.Int otherwise, so the arithmetic a program does in a
// loop (counters, sums, comparisons) never allocates; only values beyond 2^63 take the big path.
package num

import (
	"cmp"
	"fmt"
	"math"
	"math/big"
	"math/bits"
	"strconv"
	"strings"

	"github.com/cockroachdb/apd/v3"
)

// Precision and rounding of MathContext.DECIMAL128.
const Precision = 34

// Num is an immutable decimal. The zero value is 0 with scale 0.
type Num struct {
	small int64    // the coefficient, when big == nil
	big   *big.Int // the coefficient when it does not fit an int64; never mutated after construction
	scale int32    // value = coefficient * 10^-scale
}

var ctx = apd.Context{Precision: Precision, Rounding: apd.RoundHalfEven, MaxExponent: apd.MaxExponent, MinExponent: apd.MinExponent, Traps: apd.DefaultTraps &^ apd.Inexact &^ apd.Rounded}

var pow10s = [...]int64{1, 1e1, 1e2, 1e3, 1e4, 1e5, 1e6, 1e7, 1e8, 1e9, 1e10, 1e11, 1e12, 1e13, 1e14, 1e15, 1e16, 1e17, 1e18}

// FromInt64 is a Num with scale 0.
func FromInt64(v int64) Num { return Num{small: v} }

// SmallInt is the Num's value when it is a whole number of scale 0 held in an int64: then the Num is
// exactly FromInt64 of it.
func (n Num) SmallInt() (int64, bool) { return n.small, n.big == nil && n.scale == 0 }

// FromBigInt is a Num with the given unscaled value and scale.
func FromBigInt(coeff *big.Int, scale int32) Num {
	if coeff.IsInt64() {
		return Num{small: coeff.Int64(), scale: scale}
	}
	return Num{big: new(big.Int).Set(coeff), scale: scale}
}

// New is a Num with the given coefficient and scale: New(1250, 2) is 12.50.
func New(coeff int64, scale int32) Num { return Num{small: coeff, scale: scale} }

// Coeff64 is the coefficient, when an int64 holds the coefficient.
func (n Num) Coeff64() (int64, bool) { return n.small, n.big == nil }

// BigCoeff is the coefficient as a big.Int the caller owns.
func (n Num) BigCoeff() *big.Int { return n.coeff() }

// coeff is the coefficient as a fresh big.Int (slow path only).
func (n Num) coeff() *big.Int {
	if n.big != nil {
		return new(big.Int).Set(n.big)
	}
	return big.NewInt(n.small)
}

// Parse accepts what java.math.BigDecimal(String) accepts: an optional sign, digits with an optional
// point, and an optional exponent.
func Parse(s string) (Num, error) {
	s = strings.TrimSpace(s)
	if s == "" {
		return Num{}, fmt.Errorf("empty number")
	}
	// fast path: an optionally signed run of digits
	if v, err := strconv.ParseInt(s, 10, 64); err == nil && s[0] != '+' {
		return Num{small: v}, nil
	}
	d, _, err := apd.NewFromString(s)
	if err != nil {
		return Num{}, err
	}
	if d.Form != apd.Finite {
		return Num{}, fmt.Errorf("not a finite number: %s", s)
	}
	c := d.Coeff.MathBigInt()
	if d.Negative {
		c = new(big.Int).Neg(c)
	}
	return FromBigInt(c, -d.Exponent), nil
}

// MustParse is Parse for literals the compiler already validated.
func MustParse(s string) Num {
	n, err := Parse(s)
	if err != nil {
		panic(err)
	}
	return n
}

// FromFloat64 is the shortest decimal that reads back as f: 1024 is 1024, 0.1 is 0.1. (v1 went through
// java.lang.Double.toString and so carried a forced fractional digit, 1024.0.)
func FromFloat64(f float64) Num {
	if math.IsNaN(f) || math.IsInf(f, 0) {
		panic(fmt.Sprintf("num: %v is not a finite number", f))
	}
	return MustParse(strconv.FormatFloat(f, 'f', -1, 64))
}

// Scale is the number of digits to the right of the decimal point.
func (n Num) Scale() int32 { return n.scale }

// Sign is -1, 0 or 1.
func (n Num) Sign() int {
	if n.big != nil {
		return n.big.Sign()
	}
	switch {
	case n.small < 0:
		return -1
	case n.small > 0:
		return 1
	}
	return 0
}

// IsZero reports whether the value is zero at any scale.
func (n Num) IsZero() bool { return n.Sign() == 0 }

// Precision is the number of digits in the unscaled value (1 for zero), as BigDecimal.precision().
func (n Num) Precision() int {
	if n.big != nil {
		var abs big.Int
		abs.Abs(n.big)
		return len(abs.String())
	}
	v := n.small
	if v == 0 {
		return 1
	}
	if v == math.MinInt64 {
		return 19
	}
	if v < 0 {
		v = -v
	}
	d := 1
	for v >= 10 {
		v /= 10
		d++
	}
	return d
}

// mulPow10 is v * 10^e when that fits an int64.
func mulPow10(v int64, e int32) (int64, bool) {
	if e < 0 || int(e) >= len(pow10s) {
		return 0, false
	}
	return mul64(v, pow10s[e])
}

// mul64 multiplies with an overflow check.
func mul64(a, b int64) (int64, bool) {
	if a == 0 || b == 0 {
		return 0, true
	}
	neg := (a < 0) != (b < 0)
	ua, ub := uint64(abs64(a)), uint64(abs64(b))
	if a == math.MinInt64 || b == math.MinInt64 {
		return 0, false
	}
	hi, lo := bits.Mul64(ua, ub)
	if hi != 0 || lo > math.MaxInt64 {
		return 0, false
	}
	if neg {
		return -int64(lo), true
	}
	return int64(lo), true
}

func abs64(v int64) int64 {
	if v < 0 {
		return -v
	}
	return v
}

// add64 adds with an overflow check.
func add64(a, b int64) (int64, bool) {
	s := a + b
	if (a >= 0) == (b >= 0) && (s >= 0) != (a >= 0) {
		return 0, false
	}
	return s, true
}

// aligned brings two small coefficients to a common scale, when that fits an int64.
func aligned(n, o Num) (a, b int64, scale int32, ok bool) {
	if n.big != nil || o.big != nil {
		return 0, 0, 0, false
	}
	switch {
	case n.scale == o.scale:
		return n.small, o.small, n.scale, true
	case n.scale < o.scale:
		a, ok = mulPow10(n.small, o.scale-n.scale)
		return a, o.small, o.scale, ok
	default:
		b, ok = mulPow10(o.small, n.scale-o.scale)
		return n.small, b, n.scale, ok
	}
}

// Cmp compares numerically, scale ignored: -1, 0 or 1.
func (n Num) Cmp(o Num) int {
	if a, b, _, ok := aligned(n, o); ok {
		switch {
		case a < b:
			return -1
		case a > b:
			return 1
		}
		return 0
	}
	if n.scale != o.scale {
		// Of two of one sign, the one whose first digit stands further left is the further from zero. Where they stand
		// alike, the scales differ by no more than the two have digits, so what is aligned below is small whatever the
		// scales are.
		s, t := n.Sign(), o.Sign()
		if s != t {
			return cmp.Compare(s, t)
		}
		if s == 0 {
			return 0
		}
		if c := cmp.Compare(int64(n.Precision())-int64(n.scale), int64(o.Precision())-int64(o.scale)); c != 0 {
			return c * s
		}
	}
	a, b := n.coeff(), o.coeff()
	if n.scale < o.scale {
		a.Mul(a, pow10(o.scale-n.scale))
	} else if o.scale < n.scale {
		b.Mul(b, pow10(n.scale-o.scale))
	}
	return a.Cmp(b)
}

// Equal is numeric equality (scala.math.BigDecimal.equals compares, it does not look at scale).
func (n Num) Equal(o Num) bool { return n.Cmp(o) == 0 }

func pow10(e int32) *big.Int {
	if int(e) < len(pow10s) {
		return big.NewInt(pow10s[e])
	}
	var r big.Int
	r.Exp(big.NewInt(10), big.NewInt(int64(e)), nil)
	return &r
}

// String renders in plain decimal notation, always: 1000, 0.0000001, 12.50. Digits after the point are
// the scale, so 1.5 * 2 is 3.0. (v1 used java.math.BigDecimal.toString, which switches to 1E+3 and 1E-7.)
func (n Num) String() string {
	var digits string
	neg := false
	if n.big != nil {
		neg = n.big.Sign() < 0
		var abs big.Int
		abs.Abs(n.big)
		digits = abs.String()
	} else {
		neg = n.small < 0
		if n.small == math.MinInt64 {
			digits = "9223372036854775808"
		} else {
			digits = strconv.FormatInt(abs64(n.small), 10)
		}
	}
	if n.scale == 0 {
		if neg {
			return "-" + digits
		}
		return digits
	}
	var buf strings.Builder
	if neg {
		buf.WriteByte('-')
	}
	if n.scale < 0 {
		if digits == "0" {
			return "0"
		}
		buf.WriteString(digits)
		buf.WriteString(strings.Repeat("0", -int(n.scale)))
		return buf.String()
	}
	pad := int(n.scale) - len(digits)
	if pad >= 0 {
		buf.WriteString("0.")
		buf.WriteString(strings.Repeat("0", pad))
		buf.WriteString(digits)
	} else {
		buf.WriteString(digits[:len(digits)-int(n.scale)])
		buf.WriteByte('.')
		buf.WriteString(digits[len(digits)-int(n.scale):])
	}
	return buf.String()
}

// Canonical is the number as text with no trailing zeros: 1, 1.0 and 1.00 are one text, which is
// what makes them one map key.
func (n Num) Canonical() string {
	d := n.toAPD()
	d.Reduce(d)
	return d.Text('f')
}

// toAPD converts to an apd.Decimal (a copy).
func (n Num) toAPD() *apd.Decimal {
	d := new(apd.Decimal)
	c := n.coeff()
	if c.Sign() < 0 {
		d.Negative = true
		c.Neg(c)
	}
	d.Coeff.SetMathBigInt(c)
	d.Exponent = -n.scale
	return d
}

func fromAPD(d *apd.Decimal) Num {
	c := d.Coeff.MathBigInt()
	if d.Negative {
		c = new(big.Int).Neg(c)
	}
	return FromBigInt(c, -d.Exponent)
}

// round34 rounds an exact result to DECIMAL128 precision, HALF_EVEN, the way a java.math.BigDecimal
// operation with a MathContext does; a result that already fits is returned as is. An int64
// coefficient has at most 19 digits and never needs it.
func round34(n Num) Num {
	if n.big == nil || n.Precision() <= Precision {
		return n
	}
	var r apd.Decimal
	if _, err := ctx.Round(&r, n.toAPD()); err != nil {
		panic(err)
	}
	return fromAPD(&r)
}

// Add is BigDecimal.add(other, DECIMAL128): exact sum at max(scale), rounded to 34 digits.
func (n Num) Add(o Num) Num {
	if a, b, s, ok := aligned(n, o); ok {
		if r, ok := add64(a, b); ok {
			return Num{small: r, scale: s}
		}
	}
	s := n.scale
	if o.scale > s {
		s = o.scale
	}
	a, b := n.coeff(), o.coeff()
	a.Mul(a, pow10(s-n.scale))
	b.Mul(b, pow10(s-o.scale))
	return round34(FromBigInt(a.Add(a, b), s))
}

// Sub is BigDecimal.subtract(other, DECIMAL128).
func (n Num) Sub(o Num) Num {
	return n.Add(o.Neg())
}

// Mul is BigDecimal.multiply(other, DECIMAL128): exact product at scale+scale, rounded to 34 digits.
func (n Num) Mul(o Num) Num {
	if n.big == nil && o.big == nil {
		if r, ok := mul64(n.small, o.small); ok {
			return Num{small: r, scale: n.scale + o.scale}
		}
	}
	a, b := n.coeff(), o.coeff()
	return round34(FromBigInt(a.Mul(a, b), n.scale+o.scale))
}

// Div is BigDecimal.divide(other, DECIMAL128): the quotient to 34 significant digits, HALF_EVEN, with
// trailing zeros stripped down to the preferred scale (this.scale - other.scale). The caller checks
// for a zero divisor.
func (n Num) Div(o Num) Num {
	if o.IsZero() {
		panic("division by zero")
	}
	preferred := n.scale - o.scale
	if n.IsZero() {
		return Num{scale: preferred}
	}
	// exact small quotient at the preferred scale: the common case in programs (10 / 2, 7 / 7)
	if n.big == nil && o.big == nil && n.small%o.small == 0 && !(n.small == math.MinInt64 && o.small == -1) {
		return Num{small: n.small / o.small, scale: preferred}
	}
	var q apd.Decimal
	if _, err := ctx.Quo(&q, n.toAPD(), o.toAPD()); err != nil {
		panic(err)
	}
	r := fromAPD(&q).stripZerosTo(preferred)
	if r.scale < preferred {
		c := r.coeff()
		c.Mul(c, pow10(preferred-r.scale))
		r = FromBigInt(c, preferred)
	}
	return r
}

// stripZerosTo drops trailing zeros from the coefficient while the scale stays above `to`.
func (n Num) stripZerosTo(to int32) Num {
	if n.big == nil {
		r := n
		for r.scale > to && r.small%10 == 0 && r.small != 0 {
			r.small /= 10
			r.scale--
		}
		return r
	}
	c := n.coeff()
	scale := n.scale
	ten := big.NewInt(10)
	var q, m big.Int
	for scale > to {
		q.QuoRem(c, ten, &m)
		if m.Sign() != 0 {
			break
		}
		c.Set(&q)
		scale--
	}
	return FromBigInt(c, scale)
}

// Rem is BigDecimal.remainder(other, DECIMAL128): this - truncate(this/other) * other, exact for the
// magnitudes a program meets.
func (n Num) Rem(o Num) Num {
	if o.IsZero() {
		panic("division by zero")
	}
	if a, b, s, ok := aligned(n, o); ok && !(a == math.MinInt64 && b == -1) {
		return Num{small: a % b, scale: s}
	}
	s := n.scale
	if o.scale > s {
		s = o.scale
	}
	a, b := n.coeff(), o.coeff()
	a.Mul(a, pow10(s-n.scale))
	b.Mul(b, pow10(s-o.scale))
	var q, r big.Int
	q.QuoRem(a, b, &r) // truncates toward zero, like divideToIntegralValue
	return FromBigInt(&r, s)
}

// Neg negates, keeping the scale.
func (n Num) Neg() Num {
	if n.big == nil && n.small != math.MinInt64 {
		return Num{small: -n.small, scale: n.scale}
	}
	c := n.coeff()
	return FromBigInt(c.Neg(c), n.scale)
}

// Abs is the absolute value, keeping the scale.
func (n Num) Abs() Num {
	if n.Sign() >= 0 {
		return n
	}
	return n.Neg()
}

// Rounding modes of java.math.RoundingMode that the stdlib uses.
type Rounding int

const (
	HalfUp Rounding = iota
	HalfEven
	Floor
	Ceiling
)

// SetScale is BigDecimal.setScale(scale, mode).
func (n Num) SetScale(scale int32, mode Rounding) Num {
	if scale >= n.scale {
		if n.big == nil {
			if r, ok := mulPow10(n.small, scale-n.scale); ok {
				return Num{small: r, scale: scale}
			}
		}
		c := n.coeff()
		return FromBigInt(c.Mul(c, pow10(scale-n.scale)), scale)
	}
	div := pow10(n.scale - scale)
	c := n.coeff()
	var q, r big.Int
	q.QuoRem(c, div, &r) // truncated toward zero
	if r.Sign() != 0 {
		var twice big.Int
		twice.Abs(&r)
		twice.Mul(&twice, big.NewInt(2))
		cmpHalf := twice.Cmp(div) // <0 below half, 0 exactly half, >0 above half
		neg := c.Sign() < 0
		roundAway := false
		switch mode {
		case HalfUp:
			roundAway = cmpHalf >= 0
		case HalfEven:
			if cmpHalf > 0 {
				roundAway = true
			} else if cmpHalf == 0 {
				roundAway = q.Bit(0) == 1
			}
		case Floor:
			roundAway = neg
		case Ceiling:
			roundAway = !neg
		}
		if roundAway {
			if neg {
				q.Sub(&q, big.NewInt(1))
			} else {
				q.Add(&q, big.NewInt(1))
			}
		}
	}
	return FromBigInt(&q, scale)
}

// Whole is the value as an int64 when it is a whole number that fits one: 7 and 7.00 are 7; 2.5 and
// 2^63 are not. It is what an Int is.
func (n Num) Whole() (int64, bool) {
	if n.big == nil && n.scale == 0 {
		return n.small, true
	}
	c := n.coeff()
	if n.scale > 0 {
		var rem big.Int
		c.QuoRem(c, pow10(n.scale), &rem)
		if rem.Sign() != 0 {
			return 0, false
		}
	} else if n.scale < 0 {
		// more than 19 digits cannot fit; do not build a huge power of ten to find that out
		if -n.scale > 19 && c.Sign() != 0 {
			return 0, false
		}
		c.Mul(c, pow10(-n.scale))
	}
	if !c.IsInt64() {
		return 0, false
	}
	return c.Int64(), true
}

// Int64 truncates toward zero, as BigDecimal.longValue / intValue (low bits only for huge values).
func (n Num) Int64() int64 {
	if n.big == nil {
		switch {
		case n.scale == 0:
			return n.small
		case n.scale > 0:
			if int(n.scale) >= len(pow10s) {
				return 0
			}
			return n.small / pow10s[n.scale]
		default:
			if r, ok := mulPow10(n.small, -n.scale); ok {
				return r
			}
		}
	}
	c := n.coeff()
	if n.scale <= 0 {
		c.Mul(c, pow10(-n.scale))
		return c.Int64()
	}
	c.Quo(c, pow10(n.scale))
	return c.Int64()
}

// Float64 is the nearest float64 (BigDecimal.doubleValue).
func (n Num) Float64() float64 {
	f, _ := strconv.ParseFloat(n.String(), 64)
	return f
}

// Min and Max compare numerically; on a tie the receiver is returned (BigDecimal.min/max return `this`).
func (n Num) Min(o Num) Num {
	if n.Cmp(o) <= 0 {
		return n
	}
	return o
}

func (n Num) Max(o Num) Num {
	if n.Cmp(o) >= 0 {
		return n
	}
	return o
}

// Format2 renders with exactly two fractional digits, HALF_UP, as Java's "%.2f" does for a
// BigDecimal argument.
func (n Num) Format2() string {
	return n.SetScale(2, HalfUp).String()
}
