package num

import "testing"

// Whole is the int64 a number is when it is whole and fits one: trailing zeros after the point and a
// coefficient carrying powers of ten are still whole; a fraction and a number beyond 64 bits are not.
func TestWhole(t *testing.T) {
	whole := map[string]int64{
		"0": 0, "7": 7, "-7": -7, "7.00": 7, "1E3": 1000, "-2.0": -2,
		"9223372036854775807": 9223372036854775807, "-9223372036854775808": -9223372036854775808,
	}
	for text, want := range whole {
		got, ok := MustParse(text).Whole()
		if !ok || got != want {
			t.Errorf("Whole(%s) = %d, %v; want %d, true", text, got, ok, want)
		}
	}
	for _, text := range []string{"2.5", "-0.001", "9223372036854775808", "-9223372036854775809", "1E30", "99999999999999999999.5"} {
		if got, ok := MustParse(text).Whole(); ok {
			t.Errorf("Whole(%s) = %d, true; want not whole", text, got)
		}
	}
}
