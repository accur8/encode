package encode

import (
	"encoding/hex"
	"strings"
	"testing"
	"time"
)

// TestNumForms: a Num's msgpack bytes and JSON text, and each read back to the same coefficient and scale.
func TestNumForms(t *testing.T) {
	for _, c := range []struct{ text, msgpack string }{
		{"0", "920000"},
		{"12.50", "92cd04e202"},
		{"1.5", "920f01"},
		{"1.50", "92cc9602"},
		{"-0.001", "92ff03"},
		{"9223372036854775807", "92d37fffffffffffffff00"},
		{"-9223372036854775808", "92d3800000000000000000"},
		{"9223372036854775808", "92c409008000000000000000" + "00"},
		{"-9223372036854775809", "92c409ff7fffffffffffffff" + "00"},
		{"18446744073709551616.5", "92c4090a0000000000000005" + "01"},
		{"-18446744073709551616", "92c409ff0000000000000000" + "00"},
	} {
		n := MustNum(c.text)
		if got := hex.EncodeToString(AppendNum(nil, n)); got != c.msgpack {
			t.Errorf("%s: msgpack %s, want %s", c.text, got, c.msgpack)
		}
		if got := string(AppendJSONNum(nil, n)); got != c.text {
			t.Errorf("%s: JSON %s", c.text, got)
		}
		raw, _ := hex.DecodeString(c.msgpack)
		r := NewReader(raw)
		back, err := r.Num()
		if err == nil {
			err = r.Done()
		}
		if err != nil || back.String() != c.text || back.Scale() != n.Scale() {
			t.Errorf("%s: read back %s scale %d, %v", c.text, back, back.Scale(), err)
		}
		fromJSON, err := NewJSONReader([]byte(c.text)).Num()
		if err != nil || fromJSON.String() != c.text || fromJSON.Scale() != n.Scale() {
			t.Errorf("%s: JSON read back %s scale %d, %v", c.text, fromJSON, fromJSON.Scale(), err)
		}
	}
}

// TestNumExponent: a Num whose plain notation would not hold the scale, or would be mostly zeros, is written
// with an exponent, and every Num reads back from JSON to the same coefficient and scale.
func TestNumExponent(t *testing.T) {
	for text, want := range map[string]string{
		"1e3": "1E+3", "1.5E-3": "0.0015", "-2e0": "-2", "15e2": "1.5E+3", "0.000001": "0.000001",
		"0.0000001": "1E-7", "-1.25e-9": "-1.25E-9", "0e5": "0E+5", "0.00": "0.00", "1E-999999999": "1E-999999999",
		"1e999999999": "1E+999999999", "-9223372036854775808e1": "-9.223372036854775808E+19",
	} {
		n, err := NewJSONReader([]byte(text)).Num()
		if err != nil || string(AppendJSONNum(nil, n)) != want {
			t.Errorf("%s: %s, %v; want %s", text, AppendJSONNum(nil, n), err, want)
			continue
		}
		back, err := NewJSONReader([]byte(want)).Num()
		if err != nil || back.Scale() != n.Scale() || back.BigCoeff().Cmp(n.BigCoeff()) != 0 {
			t.Errorf("%s: %s read back as %s scale %d, %v", text, want, back.BigCoeff(), back.Scale(), err)
		}
		viaMsgpack, err := NewReader(AppendNum(nil, n)).Num()
		if err != nil || viaMsgpack.Scale() != n.Scale() || viaMsgpack.BigCoeff().Cmp(n.BigCoeff()) != 0 {
			t.Errorf("%s: msgpack read back scale %d, %v", text, viaMsgpack.Scale(), err)
		}
	}
	// No count of digits is refused.
	long := "-" + strings.Repeat("7", 5000) + "." + strings.Repeat("3", 5000)
	n, err := NewJSONReader([]byte(long)).Num()
	if err != nil || string(AppendJSONNum(nil, n)) != long {
		t.Errorf("10000 digits: %v", err)
	}
	if back, err := NewReader(AppendNum(nil, n)).Num(); err != nil || back.String() != long {
		t.Errorf("10000 digits through msgpack: %v", err)
	}
}

// TestNumRefused: what a reader does not take as a Num.
func TestNumRefused(t *testing.T) {
	for raw, want := range map[string]string{
		"a431322e35":                 "expected a Num: an array of the coefficient and the scale",
		"9100":                       "the array of 1 at byte 0 is not a Num",
		"92c4010500":                 "are not a Num's coefficient",
		"92c40900000000000000000100": "are not a Num's coefficient",
		"92c409ffffffffffffffffff00": "are not a Num's coefficient",
		"9201d30000000080000000":     "is past what a scale holds",
		"9201a130":                   "expected an integer",
	} {
		b, _ := hex.DecodeString(raw)
		if _, err := NewReader(b).Num(); err == nil || !strings.Contains(err.Error(), want) {
			t.Errorf("%s: %v; want %q", raw, err, want)
		}
	}
	for text, want := range map[string]string{
		`"1.5"`:                  "expected a number and found a string",
		`01`:                     "is not a Num",
		`1.`:                     "is not a Num",
		`1e2147483649`:           "is past what a scale holds",
		`1e99999999999999999999`: "is past what a scale holds",
	} {
		if _, err := NewJSONReader([]byte(text)).Num(); err == nil || !strings.Contains(err.Error(), want) {
			t.Errorf("%.40s: %v; want %q", text, err, want)
		}
	}
}

// TestFinerThanMillisecond: a reader of JSON cuts a Timestamp and a Duration finer than a millisecond to the
// millisecond.
func TestFinerThanMillisecond(t *testing.T) {
	for text, want := range map[string]string{
		`"2026-10-26T14:30:00.1239Z"`:           "2026-10-26T14:30:00.123Z",
		`"2026-10-26T16:30:00.999999999+02:00"`: "2026-10-26T14:30:00.999Z",
		`"1969-12-31T23:59:59.9999Z"`:           "1969-12-31T23:59:59.999Z",
		`"2026-10-26T14:30:00Z"`:                "2026-10-26T14:30:00.000Z",
	} {
		got, err := NewJSONReader([]byte(text)).Timestamp()
		if err != nil || got.Format(timestampText) != want {
			t.Errorf("Timestamp %s: %s, %v; want %s", text, got.Format(timestampText), err, want)
		}
	}
	for text, want := range map[string]int64{
		`"0.5 ms"`: 0, `"1.0009 s"`: 1000, `1.9`: 1, `-1.9`: -1, `"165.1 s"`: 165100, `2.5e2`: 250, `"0.5 m"`: 30000,
	} {
		d, err := NewJSONReader([]byte(text)).Duration()
		if err != nil || d.Milliseconds() != want {
			t.Errorf("Duration %s: %v, %v; want %d ms", text, d, err, want)
		}
	}
}

// TestTimestampRange: the first and the last millisecond of a Timestamp are written in both forms, and a writer
// refuses one outside them; through a Schema, the error names the field.
func TestTimestampRange(t *testing.T) {
	first, last := time.UnixMilli(minTimestampMillis), time.UnixMilli(maxTimestampMillis)
	for _, tc := range []struct {
		t    time.Time
		text string
	}{{first, `"0000-01-01T00:00:00.000Z"`}, {last, `"9999-12-31T23:59:59.999Z"`}, {last.Add(999999), `"9999-12-31T23:59:59.999Z"`}} {
		b, err := AppendJSONTimestamp(nil, tc.t)
		if err != nil || string(b) != tc.text {
			t.Errorf("%v in JSON: %s, %v; want %s", tc.t, b, err, tc.text)
		}
		if _, err := AppendTimestamp(nil, tc.t); err != nil {
			t.Errorf("%v in msgpack: %v", tc.t, err)
		}
	}
	for _, out := range []time.Time{first.Add(-time.Nanosecond), last.Add(time.Millisecond), time.Date(-300000000, 1, 1, 0, 0, 0, 0, time.UTC), time.Date(300000000, 1, 1, 0, 0, 0, 0, time.UTC)} {
		if b, err := AppendJSONTimestamp([]byte("x"), out); err == nil || !strings.Contains(err.Error(), "outside the years 0000 to 9999") || string(b) != "x" {
			t.Errorf("%v in JSON: %q, %v; want refused", out, b, err)
		}
		if _, err := AppendTimestamp(nil, out); err == nil || !strings.Contains(err.Error(), "outside the years 0000 to 9999") {
			t.Errorf("%v in msgpack: %v; want refused", out, err)
		}
	}
	d, err := ReadDescriptorJSON([]byte(`{"types": [{"name": "Order", "is": {"case": "Record", "fields": [{"name": "placed", "type": "Timestamp", "default": null}]}}], "root": {"case": "Named", "name": "Order"}}`))
	if err != nil {
		t.Fatal(err)
	}
	s, err := Compile(d)
	if err != nil {
		t.Fatal(err)
	}
	order := &Record{Fields: []Value{last.Add(time.Millisecond)}}
	if _, err := s.Encode(order); err == nil || !strings.Contains(err.Error(), "Order.placed") {
		t.Errorf("a Timestamp of the year 10000 in msgpack: %v; want an error at Order.placed", err)
	}
	if _, err := s.EncodeJSON(order); err == nil || !strings.Contains(err.Error(), "Order.placed") {
		t.Errorf("a Timestamp of the year 10000 in JSON: %v; want an error at Order.placed", err)
	}
}

// TestDateRange: every day from 0000-01-01 to 9999-12-31 is written as text and read back as itself, and the
// days either side are refused.
func TestDateRange(t *testing.T) {
	for days := int64(minDateDays); days <= maxDateDays; days++ {
		d, err := DateOfDays(days)
		if err != nil {
			t.Fatalf("%d days: %v", days, err)
		}
		back, err := ParseDate(d.String())
		if err != nil || back != d {
			t.Fatalf("%d days is %s, read back as %d days, %v", days, d, back.Days(), err)
		}
		y, m, day := d.YearMonthDay()
		if again, err := DateOf(y, m, day); err != nil || again != d {
			t.Fatalf("%s: DateOf(%d, %d, %d) is %s, %v", d, y, m, day, again, err)
		}
	}
	for _, days := range []int64{minDateDays - 1, maxDateDays + 1} {
		if _, err := DateOfDays(days); err == nil {
			t.Errorf("%d days is a Date", days)
		}
	}
	if first, _ := DateOfDays(minDateDays); first.String() != "0000-01-01" {
		t.Errorf("the first Date is %s", first)
	}
	if last, _ := DateOfDays(maxDateDays); last.String() != "9999-12-31" {
		t.Errorf("the last Date is %s", last)
	}
	if (Date{}).String() != "1970-01-01" {
		t.Errorf("the zero Date is %s", Date{})
	}
	for _, ymd := range [][3]int{{2026, 2, 29}, {1900, 2, 29}, {2026, 4, 31}, {-1, 1, 1}, {10000, 1, 1}, {2026, 0, 1}, {2026, 1, 0}} {
		if d, err := DateOf(ymd[0], ymd[1], ymd[2]); err == nil {
			t.Errorf("DateOf%v is %s", ymd, d)
		}
	}
	if d, err := DateOf(2000, 2, 29); err != nil || d.String() != "2000-02-29" {
		t.Errorf("DateOf(2000, 2, 29) is %s, %v", d, err)
	}
}

// TestTimeOf: a Time's parts, and the refusal of a part out of its range.
func TestTimeOf(t *testing.T) {
	tm, err := TimeOf(23, 59, 59, 999)
	if err != nil || tm.Millis() != 86399999 || tm.String() != "23:59:59.999" {
		t.Errorf("TimeOf(23, 59, 59, 999) is %s (%d ms), %v", tm, tm.Millis(), err)
	}
	if h, m, s, ms := tm.Clock(); h != 23 || m != 59 || s != 59 || ms != 999 {
		t.Errorf("the clock of %s is %d %d %d %d", tm, h, m, s, ms)
	}
	for _, parts := range [][4]int{{24, 0, 0, 0}, {0, 60, 0, 0}, {0, 0, 60, 0}, {0, 0, 0, 1000}, {-1, 0, 0, 0}} {
		if tm, err := TimeOf(parts[0], parts[1], parts[2], parts[3]); err == nil {
			t.Errorf("TimeOf%v is %s", parts, tm)
		}
	}
	if (Time{}).String() != "00:00:00.000" {
		t.Errorf("the zero Time is %s", Time{})
	}
}

// TestMoneyText: a Money's text keeps the amount's scale, in Num's notation.
func TestMoneyText(t *testing.T) {
	for text, want := range map[string]string{"12.50 USD": "12.50 USD", "1e3 JPY": "1E+3 JPY", "-0.0000001 EUR": "-1E-7 EUR", "1250E-2 USD": "12.50 USD"} {
		m, err := ParseMoney(text)
		if err != nil || m.String() != want {
			t.Errorf("%q is %q, %v; want %q", text, m.String(), err, want)
		}
	}
	if MustMoney("12.50 USD").Amount.Scale() != 2 {
		t.Errorf("the scale of 12.50 is not held")
	}
}
