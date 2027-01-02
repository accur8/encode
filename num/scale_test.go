package num

import (
	"math"
	"math/big"
	"testing"
)

// TestCmpFarScales: two numbers whose scales are far apart are compared without bringing one to the other's scale, which
// for these would be a number of up to four billion digits. BUG-20270101-num-extreme-scale-panics-go.
func TestCmpFarScales(t *testing.T) {
	big1 := FromBigInt(new(big.Int).Lsh(big.NewInt(1), 70), 3)
	tiny, huge := New(1, math.MaxInt32), New(1, math.MinInt32)
	// Beside a scale near zero a Cmp that aligned would take gigabytes of whoever runs the test: these take it a second.
	small, large := New(1, 2_000_000), New(1, -2_000_000)
	for _, c := range []struct {
		a, b Num
		want int
	}{
		{tiny, huge, -1}, {huge, tiny, 1}, {huge, huge, 0},
		{tiny.Neg(), huge.Neg(), 1}, {huge.Neg(), tiny, -1}, {small, large, -1},
		{small, FromInt64(0), 1}, {New(0, math.MinInt32), New(0, math.MaxInt32), 0}, {New(0, 2_000_000), large.Neg(), 1},
		{large, big1, 1}, {big1, small, 1}, {big1.Neg(), small.Neg(), -1},
	} {
		if got := c.a.Cmp(c.b); got != c.want {
			t.Errorf("Cmp of scales %d and %d: %d, want %d", c.a.scale, c.b.scale, got, c.want)
		}
	}
}

// TestCmpAligned holds Cmp to big.Rat over scales and lengths of every small kind.
func TestCmpAligned(t *testing.T) {
	coeffs := []string{"0", "1", "-1", "9", "10", "100", "-100", "999", "1250", "-9223372036854775808", "9223372036854775807",
		"100000000000000000000", "99999999999999999999", "-100000000000000000000", "123456789012345678901234567890"}
	rat := func(n Num) *big.Rat {
		r := new(big.Rat).SetInt(n.coeff())
		if n.scale >= 0 {
			return r.Quo(r, new(big.Rat).SetInt(pow10(n.scale)))
		}
		return r.Mul(r, new(big.Rat).SetInt(pow10(-n.scale)))
	}
	for _, x := range coeffs {
		for _, y := range coeffs {
			for s := int32(-22); s <= 22; s += 2 {
				for _, u := range []int32{-20, -1, 0, 1, 2, 19, 21} {
					a, _ := new(big.Int).SetString(x, 10)
					b, _ := new(big.Int).SetString(y, 10)
					n, o := FromBigInt(a, s), FromBigInt(b, u)
					if got, want := n.Cmp(o), rat(n).Cmp(rat(o)); got != want {
						t.Fatalf("%se%d and %se%d: %d, want %d", x, -s, y, -u, got, want)
					}
				}
			}
		}
	}
}
