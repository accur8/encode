package num

import (
	"math"
	"testing"
)

// Plain notation, always.
func TestString(t *testing.T) {
	cases := map[string]string{
		"42": "42", "3.14": "3.14", "0.001": "0.001", "-7.50": "-7.50", "1E+3": "1000", "1e3": "1000",
		"0.0000001": "0.0000001", "0.000001": "0.000001", "123.456e10": "1234560000000", "100": "100", "0": "0", "0.0": "0.0",
		"-2.5E+2": "-250", "0E+3": "0",
	}
	for in, want := range cases {
		if got := MustParse(in).String(); got != want {
			t.Errorf("%s: got %s want %s", in, got, want)
		}
	}
}

func TestArithmetic(t *testing.T) {
	type c struct{ a, op, b, want string }
	cases := []c{
		{"1", "+", "2", "3"}, {"1.5", "+", "2", "3.5"}, {"0.1", "+", "0.2", "0.3"},
		{"10", "-", "3", "7"}, {"2.50", "-", "1", "1.50"},
		{"3", "*", "4", "12"}, {"1.5", "*", "2", "3.0"}, {"0.1", "*", "0.1", "0.01"},
		{"10", "/", "4", "2.5"}, {"1", "/", "4", "0.25"}, {"10", "/", "2", "5"}, {"6", "/", "3", "2"},
		{"10", "/", "3", "3.333333333333333333333333333333333"}, {"1.0", "/", "4", "0.25"}, {"7", "/", "7", "1"},
		{"100", "/", "8", "12.5"}, {"1", "/", "3", "0.3333333333333333333333333333333333"}, {"2", "/", "3", "0.6666666666666666666666666666666667"},
		{"7", "%", "3", "1"}, {"7.5", "%", "2", "1.5"}, {"-7", "%", "3", "-1"}, {"10", "%", "5", "0"},
	}
	for _, x := range cases {
		a, b := MustParse(x.a), MustParse(x.b)
		var got Num
		switch x.op {
		case "+":
			got = a.Add(b)
		case "-":
			got = a.Sub(b)
		case "*":
			got = a.Mul(b)
		case "/":
			got = a.Div(b)
		case "%":
			got = a.Rem(b)
		}
		if got.String() != x.want {
			t.Errorf("%s %s %s: got %s want %s", x.a, x.op, x.b, got, x.want)
		}
	}
}

func TestRounding(t *testing.T) {
	if got := MustParse("2.345").SetScale(2, HalfUp).String(); got != "2.35" {
		t.Errorf("round half up: %s", got)
	}
	if got := MustParse("-2.5").SetScale(0, HalfUp).String(); got != "-3" {
		t.Errorf("round half up negative: %s", got)
	}
	if got := MustParse("2.7").SetScale(0, Floor).String(); got != "2" {
		t.Errorf("floor: %s", got)
	}
	if got := MustParse("-2.1").SetScale(0, Floor).String(); got != "-3" {
		t.Errorf("floor negative: %s", got)
	}
	if got := MustParse("2.1").SetScale(0, Ceiling).String(); got != "3" {
		t.Errorf("ceil: %s", got)
	}
	if got := MustParse("3").SetScale(2, HalfUp).String(); got != "3.00" {
		t.Errorf("scale up: %s", got)
	}
	if got := MustParse("1234.5").Format2(); got != "1234.50" {
		t.Errorf("format2: %s", got)
	}
}

func TestFromFloat64(t *testing.T) {
	cases := map[float64]string{1024: "1024", 0.5: "0.5", 1e7: "10000000", 1e-4: "0.0001", 123456.789: "123456.789", 0: "0", -2: "-2", 1e21: "1000000000000000000000", 0.001: "0.001"}
	for f, want := range cases {
		if got := FromFloat64(f).String(); got != want {
			t.Errorf("%v: got %s want %s", f, got, want)
		}
	}
}

func TestCompare(t *testing.T) {
	if !MustParse("1.0").Equal(MustParse("1")) {
		t.Error("1.0 == 1")
	}
	if MustParse("1.10").Cmp(MustParse("1.2")) >= 0 {
		t.Error("1.10 < 1.2")
	}
	if got := MustParse("2.5").Int64(); got != 2 {
		t.Errorf("truncate: %d", got)
	}
	if got := MustParse("-2.5").Int64(); got != -2 {
		t.Errorf("truncate negative: %d", got)
	}
}

// The int64 fast path must hand over to big.Int exactly at the overflow boundary and back.
func TestSmallBigBoundary(t *testing.T) {
	max := FromInt64(math.MaxInt64)
	if got := max.Add(FromInt64(1)).String(); got != "9223372036854775808" {
		t.Errorf("max+1: %s", got)
	}
	if got := max.Add(FromInt64(1)).Sub(FromInt64(1)).String(); got != "9223372036854775807" {
		t.Errorf("back below max: %s", got)
	}
	if got := FromInt64(1 << 62).Mul(FromInt64(4)).String(); got != "18446744073709551616" {
		t.Errorf("2^62*4: %s", got)
	}
	if got := FromInt64(math.MinInt64).Neg().String(); got != "9223372036854775808" {
		t.Errorf("-MinInt64: %s", got)
	}
	if got := FromInt64(math.MinInt64).Precision(); got != 19 {
		t.Errorf("precision MinInt64: %d", got)
	}
	if got := MustParse("1.5").Add(MustParse("123456789012345678")).String(); got != "123456789012345679.5" {
		t.Errorf("align overflow path: %s", got)
	}
	if got := MustParse("9223372036854775807.5").Mul(FromInt64(2)).String(); got != "18446744073709551615.0" {
		t.Errorf("mul big: %s", got)
	}
	if !MustParse("9223372036854775808").Sub(FromInt64(1)).Equal(max) {
		t.Error("big - 1 == max")
	}
	if got := MustParse("12.50").SetScale(1, HalfEven).String(); got != "12.5" {
		t.Errorf("setScale small: %s", got)
	}
	if got := FromInt64(7).SetScale(3, HalfUp).String(); got != "7.000" {
		t.Errorf("setScale up: %s", got)
	}
	if got := MustParse("2.5").Int64(); got != 2 {
		t.Errorf("int64: %d", got)
	}
	if got := MustParse("1E+3").Int64(); got != 1000 {
		t.Errorf("int64 negative scale: %d", got)
	}
}

// New, Coeff64 and BigCoeff: a Num is a coefficient and a scale.
func TestCoefficient(t *testing.T) {
	n := New(1250, 2)
	if n.String() != "12.50" || n.Scale() != 2 {
		t.Errorf("New(1250, 2) = %s scale %d", n, n.Scale())
	}
	if c, ok := MustParse("-12.50").Coeff64(); !ok || c != -1250 {
		t.Errorf("Coeff64(-12.50) = %d, %v", c, ok)
	}
	big := MustParse("92233720368547758080.5")
	if _, ok := big.Coeff64(); ok {
		t.Errorf("Coeff64 of a coefficient past an int64 answered ok")
	}
	if got := big.BigCoeff().String(); got != "922337203685477580805" {
		t.Errorf("BigCoeff = %s", got)
	}
}
