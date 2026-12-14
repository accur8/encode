// The forms of a Num, a Timestamp, a Duration, a Str and an Int that the vectors do not reach: the cases of the
// Go library's prims_test.go and of the Scala library's PrimsTest, held here to the same bytes and text.

import assert from "node:assert/strict";
import { test } from "node:test";
import { EncodeError, JsonReader, JsonWriter, MAX_TIMESTAMP_MILLIS, MIN_TIMESTAMP_MILLIS, Money, Num, PlainDate, PlainTime, Rec, Reader, Writer, base64, compile, readDescriptorJson, durationText, isJson, parseDuration, parseTimestamp, timestampText, unbase64 } from "../src/index.js";

const hex = (b: Uint8Array): string => Array.from(b, (x) => x.toString(16).padStart(2, "0")).join("");
const unhex = (s: string): Uint8Array => Uint8Array.from(s.match(/../g) ?? [], (x) => parseInt(x, 16));
const json = (text: string): JsonReader => new JsonReader(text);

function packed(write: (w: Writer) => void): Uint8Array {
  const w = new Writer();
  write(w);
  return w.toBytes();
}

function refused(what: string, want: string, read: () => unknown): void {
  assert.throws(read, (e: unknown) => {
    assert.ok(e instanceof EncodeError && e.message.includes(want), `${what}: ${String(e)}; want "${want}"`);
    return true;
  }, `${what} was read; want an error with "${want}"`);
}

test("a Num's msgpack bytes and JSON text, each read back to the same coefficient and scale", () => {
  const cases: [string, string][] = [
    ["0", "920000"], ["12.50", "92cd04e202"], ["1.5", "920f01"], ["1.50", "92cc9602"], ["-0.001", "92ff03"],
    ["9223372036854775807", "92d37fffffffffffffff00"], ["-9223372036854775808", "92d3800000000000000000"],
    ["9223372036854775808", "92c40900800000000000000000"], ["-9223372036854775809", "92c409ff7fffffffffffffff00"],
    ["18446744073709551616.5", "92c4090a000000000000000501"], ["-18446744073709551616", "92c409ff000000000000000000"],
  ];
  for (const [text, msgpack] of cases) {
    const n = Num.parse(text);
    assert.equal(hex(packed((w) => w.num(n))), msgpack, text);
    assert.equal(n.toString(), text);
    const r = new Reader(unhex(msgpack));
    const back = r.num();
    r.done();
    assert.ok(back.equals(n), `${text} read back as ${back}`);
    assert.ok(json(text).num().equals(n), `${text} read back from JSON`);
  }
});

test("a Num whose plain notation would not hold the scale, or would be mostly zeros, is written with an exponent", () => {
  const cases: [string, string][] = [
    ["1e3", "1E+3"], ["1.5E-3", "0.0015"], ["-2e0", "-2"], ["15e2", "1.5E+3"], ["0.000001", "0.000001"], ["0.0000001", "1E-7"],
    ["-1.25e-9", "-1.25E-9"], ["0e5", "0E+5"], ["0.00", "0.00"], ["1E-999999999", "1E-999999999"], ["1e999999999", "1E+999999999"],
    ["-9223372036854775808e1", "-9.223372036854775808E+19"],
  ];
  for (const [text, want] of cases) {
    const n = json(text).num();
    assert.equal(n.toString(), want, text);
    assert.ok(json(want).num().equals(n), `${text}: ${want} read back`);
    assert.ok(new Reader(packed((w) => w.num(n))).num().equals(n), `${text} through msgpack`);
  }
  // No count of digits is refused.
  const long = "-" + "7".repeat(5000) + "." + "3".repeat(5000);
  const n = json(long).num();
  assert.equal(n.toString(), long);
  assert.equal(new Reader(packed((w) => w.num(n))).num().toString(), long);
});

test("what a reader does not take as a Num", () => {
  const packedCases: [string, string][] = [
    ["a431322e35", "expected a Num: an array of the coefficient and the scale"], ["9100", "the array of 1 at byte 0 is not a Num"],
    ["92c4010500", "are not a Num's coefficient"], ["92c40900000000000000000100", "are not a Num's coefficient"],
    ["92c409ffffffffffffffffff00", "are not a Num's coefficient"], ["9201d30000000080000000", "is past what a scale holds"], ["9201a130", "expected an integer"],
  ];
  for (const [raw, want] of packedCases) refused(raw, want, () => new Reader(unhex(raw)).num());
  const textCases: [string, string][] = [
    ['"1.5"', "expected a number and found a string"], ["01", "is not a Num"], ["1.", "is not a Num"],
    ["1e2147483649", "is past what a scale holds"], ["1e99999999999999999999", "is past what a scale holds"],
  ];
  for (const [text, want] of textCases) refused(text, want, () => json(text).num());
});

test("a reader of JSON cuts a Timestamp and a Duration finer than a millisecond to the millisecond", () => {
  const stamps: [string, string][] = [
    ['"2026-10-26T14:30:00.1239Z"', "2026-10-26T14:30:00.123Z"], ['"2026-10-26T16:30:00.999999999+02:00"', "2026-10-26T14:30:00.999Z"],
    ['"1969-12-31T23:59:59.9999Z"', "1969-12-31T23:59:59.999Z"], ['"2026-10-26T14:30:00Z"', "2026-10-26T14:30:00.000Z"],
    ['"2026-10-26T14:30:00.12345678901234Z"', "2026-10-26T14:30:00.123Z"], ['"2026-10-26T14:30:00\\u005a"', "2026-10-26T14:30:00.000Z"],
  ];
  for (const [text, want] of stamps) assert.equal(timestampText(json(text).timestamp()), want, text);
  const durations: [string, number][] = [['"0.5 ms"', 0], ['"1.0009 s"', 1000], ["1.9", 1], ["-1.9", -1], ['"165.1 s"', 165100], ["2.5e2", 250], ['"0.5 m"', 30000]];
  for (const [text, want] of durations) assert.equal(json(text).duration(), want, text);
  for (const text of ['"yesterday"', '"2026-10-26 14:30:00Z"', '"2026-10-26T14:30Z"', '"2026-13-26T14:30:00Z"', "5"]) refused(text, "Timestamp", () => json(text).timestamp());
});

test("a Duration's text, written and read back", () => {
  const cases: [number, string][] = [[0, "0 s"], [7200000, "2 h"], [5400000, "90 m"], [45000, "45 s"], [165100, "165.1 s"], [250, "250 ms"], [-1500, "-1.5 s"], [-250, "-250 ms"]];
  for (const [ms, want] of cases) {
    assert.equal(durationText(ms), want);
    assert.equal(parseDuration(want), ms, want);
  }
  // a part of a millisecond is dropped toward zero
  assert.equal(hex(packed((w) => w.duration(-1.5))), "ff");
  assert.equal(hex(packed((w) => w.duration(1.999))), "01");
  const bad: [string, string][] = [
    ['"5 minutes"', 'the unit "minutes" is not one of ms, s, m or h'], ['"5"', "an amount and a unit"], ['"x s"', "is not a number"],
    ['"1e30 h"', "longer than a Duration holds"], ['"1e99999 ms"', "longer than a Duration holds"], ["true", "expected a Duration"], ["1e300", "is not a number of milliseconds"],
  ];
  for (const [text, want] of bad) refused(text, want, () => json(text).duration());
});

test("a Str through JSON and through msgpack", () => {
  const text = 'é😀"\\\n\t\u0001 plain';
  const w = new JsonWriter();
  w.str(text);
  assert.equal(w.toString(), '"é😀\\"\\\\\\n\\t\\u0001 plain"');
  assert.equal(json(w.toString()).str(), text);
  assert.equal(json('"\\u00e9\\ud83d\\ude00\\/\\b\\f"').str(), "é😀/\b\f");
  // half of a surrogate pair with no other half is U+FFFD
  assert.equal(json('"\\ud83dx"').str(), "�x");
  refused("\\q", "is not an escape", () => json('"\\q"').str());
  refused("\\u12", "four hex digits", () => json('"\\u12"').str());
  refused("no close", "the text ends inside the string", () => json('"abc').str());
  const bytes = new TextEncoder().encode(text);
  const m = packed((x) => x.str(text));
  assert.equal(hex(m), (0xa0 | bytes.length).toString(16) + hex(bytes));
  assert.equal(new Reader(m).str(), text);
  assert.equal(hex(packed((x) => x.str("\ud83d"))), "a3efbfbd");
});

test("a Str whose bytes take a longer opening than its chars would", () => {
  const cases: [number, string][] = [[20, "d928"], [31, "d93e"], [200, "da0190"], [40000, "db00013880"]];
  for (const [chars, opening] of cases) {
    const text = "é".repeat(chars);
    const bytes = packed((w) => {
      w.int(7);
      w.str(text);
      w.int(8);
    });
    assert.ok(hex(bytes.subarray(0, 8)).startsWith("07" + opening + "c3a9"), `${chars} chars: ${hex(bytes.subarray(0, 8))}`);
    const r = new Reader(bytes);
    assert.equal(r.int(), 7);
    assert.equal(r.str(), text);
    assert.equal(r.int(), 8);
    r.done();
  }
  // ASCII of every length around the openings
  for (const n of [0, 1, 24, 25, 31, 32, 255, 256, 65535, 65536]) {
    const text = "a".repeat(n);
    assert.equal(new Reader(packed((w) => w.str(text))).str(), text, `${n} chars`);
  }
});

test("a field's name is matched without regard to case, an escape in the name read", () => {
  const r = json('{"OrderId": 1, "not\\u0065": 2, "other": 3}');
  r.objectOpen();
  assert.ok(r.nextKey(true));
  assert.ok(r.keyIs("orderid") && !r.keyIs("order") && !r.keyIs("orderidx"));
  assert.equal(r.keyText(), "OrderId");
  assert.equal(r.int(), 1);
  assert.ok(r.nextKey(false));
  assert.ok(r.keyIs("note"));
  assert.equal(r.int(), 2);
  assert.equal(r.key(false), "other");
  assert.equal(r.int(), 3);
  assert.ok(!r.nextKey(false));
  r.done();
});

test("a Timestamp's date and time are held to the calendar", () => {
  const good: [string, string][] = [
    ["2024-02-29T00:00:00Z", "2024-02-29T00:00:00.000Z"], ["2000-02-29T23:59:59.5-23:59", "2000-03-01T23:58:59.500Z"],
    ["0001-01-01T00:00:00Z", "0001-01-01T00:00:00.000Z"], ["9999-12-31T23:59:59.999Z", "9999-12-31T23:59:59.999Z"],
    ["1970-01-01T00:00:00+00:00", "1970-01-01T00:00:00.000Z"], [" 2026-10-26T14:30:00Z ", "2026-10-26T14:30:00.000Z"],
  ];
  for (const [text, want] of good) {
    const t = parseTimestamp(text);
    assert.ok(t !== undefined, `${text} is not read`);
    assert.equal(timestampText(t), want, text);
  }
  const bad = [
    "2023-02-29T00:00:00Z", "1900-02-29T00:00:00Z", "2026-04-31T00:00:00Z", "2026-00-10T00:00:00Z", "2026-10-26T24:00:00Z", "2026-10-26T14:60:00Z",
    "2026-10-26T14:30:60Z", "2026-10-26T14:30:00", "2026-10-26T14:30:00.Z", "2026-10-26T14:30:00+0200", "2026-10-26T14:30:00+24:00", "2026-10-26t14:30:00z",
    "26-10-26T14:30:00Z", "2026-10-26T14:30:00Zx",
  ];
  for (const text of bad) assert.equal(parseTimestamp(text), undefined, text);
  // every day of four hundred years is read back as the Date that wrote the day
  for (let day = -200 * 366; day < 200 * 366; day++) {
    const t = new Date(day * 86400000 + 43200123);
    assert.equal(parseTimestamp(t.toISOString())?.getTime(), t.getTime());
    assert.equal(timestampText(t), t.toISOString());
  }
  assert.equal(timestampText(new Date(-1)), "1969-12-31T23:59:59.999Z");
  refused("a Date that is no time", "is not a time", () => timestampText(new Date(NaN)));
});

test("a Timestamp is from 0000-01-01T00:00:00.000Z to 9999-12-31T23:59:59.999Z; a writer refuses one outside, naming the field", () => {
  assert.equal(timestampText(new Date(MIN_TIMESTAMP_MILLIS)), "0000-01-01T00:00:00.000Z");
  assert.equal(timestampText(new Date(MAX_TIMESTAMP_MILLIS)), "9999-12-31T23:59:59.999Z");
  for (const millis of [MIN_TIMESTAMP_MILLIS - 1, MAX_TIMESTAMP_MILLIS + 1, -8640000000000000, 8640000000000000]) {
    const t = new Date(millis);
    refused(`${millis} ms in JSON`, "outside the years 0000 to 9999", () => timestampText(t));
    refused(`${millis} ms in JSON`, "outside the years 0000 to 9999", () => new JsonWriter().timestamp(t));
    refused(`${millis} ms in msgpack`, "outside the years 0000 to 9999", () => new Writer().timestamp(t));
  }
  // through a Schema, the error says which field
  const s = compile(readDescriptorJson('{"types": [{"name": "Order", "is": {"case": "Record", "fields": [{"name": "placed", "type": "Timestamp", "default": null}]}}], "root": {"case": "Named", "name": "Order"}}'));
  const order = new Rec([new Date(MAX_TIMESTAMP_MILLIS + 1)]);
  refused("a Timestamp of the year 10000 in msgpack", "Order.placed", () => s.encode(order));
  refused("a Timestamp of the year 10000 in JSON", "Order.placed", () => s.encodeJson(order));
});

test("an Int in every msgpack width, as a number and as a bigint", () => {
  const cases: [bigint, string][] = [
    [0n, "00"], [127n, "7f"], [-32n, "e0"], [128n, "cc80"], [255n, "ccff"], [256n, "cd0100"], [65536n, "ce00010000"], [4294967295n, "ceffffffff"],
    [4294967296n, "d30000000100000000"], [-33n, "d0df"], [-128n, "d080"], [-129n, "d1ff7f"], [-32769n, "d2ffff7fff"], [-2147483649n, "d3ffffffff7fffffff"],
    [9007199254740991n, "d3001fffffffffffff"], [-9007199254740991n, "d3ffe0000000000001"], [9007199254740992n, "d30020000000000000"],
    [-9223372036854775808n, "d38000000000000000"], [9223372036854775807n, "d37fffffffffffffff"],
  ];
  for (const [i, want] of cases) {
    assert.equal(hex(packed((w) => w.int(i))), want, String(i));
    assert.equal(new Reader(unhex(want)).bigInt(), i);
    const safe = i >= -9007199254740991n && i <= 9007199254740991n;
    if (safe) {
      assert.equal(hex(packed((w) => w.int(Number(i)))), want, `${i} as a number`);
      assert.equal(new Reader(unhex(want)).int(), Number(i));
      assert.equal(json(String(i)).int(), Number(i));
    } else {
      refused(want, "is past what a number holds exactly", () => new Reader(unhex(want)).int());
      refused(String(i), "is past what a number holds exactly", () => json(String(i)).int());
    }
    assert.equal(json(String(i)).bigInt(), i);
  }
  assert.equal(new Reader(unhex("cf7fffffffffffffff")).bigInt(), 9223372036854775807n);
  assert.equal(new Reader(unhex("cf000000000000002a")).int(), 42);
  refused("cf8000000000000000", "is past the largest Int", () => new Reader(unhex("cf8000000000000000")).bigInt());
  refused("cf8000000000000000", "is past the largest Int", () => new Reader(unhex("cf8000000000000000")).int());
  refused("1.5", "is not an Int", () => json("1.5").int());
  refused("1e3", "is not an Int", () => json("1e3").bigInt());
  refused("-", "is not an Int", () => json("-").int());
  refused("9223372036854775808", "is not an Int", () => json("9223372036854775808").bigInt());
  refused("1.5 as a number", "is not a whole number", () => packed((w) => w.int(1.5)));
  refused("2^53 as a number", "is not a whole number", () => packed((w) => w.int(2 ** 53)));
  refused("2^63 as a bigint", "is past what an Int holds", () => packed((w) => w.int(2n ** 63n)));
  assert.equal(json("-0").int(), 0);
  assert.equal(json("999999999999999").int(), 999999999999999);
  assert.equal(json("1000000000000000").int(), 1000000000000000);
});

test("Bytes as base64", () => {
  for (const bytes of [[], [1], [1, 2], [1, 2, 3], [255, 254, 253, 252], Array.from({ length: 256 }, (_, i) => i)]) {
    const v = Uint8Array.from(bytes);
    assert.equal(base64(v), btoa(String.fromCharCode(...v)));
    assert.deepEqual(unbase64(base64(v)), v);
  }
  for (const text of ["A", "AQ", "AQI", "AQID=", "AQ=D", "A*==", "é==="]) assert.equal(unbase64(text), undefined, text);
});

test("what is and is not JSON", () => {
  for (const text of ["null", ' [1, {"a": [true, false, null]}, "x\\u00e9", -0.5e+10] ', "{}", "[]", '{"a":{"b":[[]]}}', "0", '""']) assert.ok(isJson(text), text);
  for (const text of ["", "[1,]", '{"a":1,}', "{a:1}", "01", "1.", "[1 2]", '"a', "nul", "[1]]", '{"a"}', '"\\x"', "1 2", "-"]) assert.ok(!isJson(text), text);
  // nesting is not held on the call stack
  assert.ok(isJson("[".repeat(100000) + "]".repeat(100000)));
});

test("every Date from 0000-01-01 to 9999-12-31 is written as text and read back; the days either side are refused", () => {
  for (let days = -719528; days <= 2932896; days++) {
    const d = PlainDate.ofDays(days);
    const back = PlainDate.parse(d.toString());
    if (back.days !== days) assert.fail(`${days} days is ${d}, read back as ${back.days} days`);
    const { year, month, day } = d.parts;
    if (PlainDate.of(year, month, day).days !== days) assert.fail(`${d}: of(${year}, ${month}, ${day})`);
  }
  assert.equal(PlainDate.ofDays(-719528).toString(), "0000-01-01");
  assert.equal(PlainDate.ofDays(2932896).toString(), "9999-12-31");
  assert.throws(() => PlainDate.ofDays(-719529), (e: Error) => e instanceof EncodeError && e.message.includes("outside the years 0000 to 9999"));
  assert.throws(() => PlainDate.ofDays(2932897), (e: Error) => e instanceof EncodeError && e.message.includes("outside the years 0000 to 9999"));
  for (const [y, m, d] of [[2026, 2, 29], [1900, 2, 29], [2026, 4, 31], [-1, 1, 1], [10000, 1, 1], [2026, 0, 1], [2026, 1, 0]] as const)
    assert.throws(() => PlainDate.of(y, m, d), (e: Error) => e instanceof EncodeError && e.message.includes("are not a day"));
  assert.equal(PlainDate.of(2000, 2, 29).toString(), "2000-02-29");
});

test("a Time's parts, and the refusal of a part out of its range", () => {
  const t = PlainTime.of(23, 59, 59, 999);
  assert.equal(t.millis, 86399999);
  assert.equal(t.toString(), "23:59:59.999");
  assert.deepEqual(t.parts, { hour: 23, minute: 59, second: 59, milli: 999 });
  for (const [h, m, s, ms] of [[24, 0, 0, 0], [0, 60, 0, 0], [0, 0, 60, 0], [0, 0, 0, 1000], [-1, 0, 0, 0]] as const)
    assert.throws(() => PlainTime.of(h, m, s, ms), (e: Error) => e instanceof EncodeError && e.message.includes("are not a time of day"));
});

test("a Money is made only with a currency of three upper-case letters, and its text keeps the amount's scale", () => {
  assert.throws(() => new Money(Num.parse("12.50"), "usd"), (e: Error) => e instanceof EncodeError && e.message.includes("is not three upper-case letters"));
  assert.throws(() => new Money(Num.parse("12.50"), ""), (e: Error) => e instanceof EncodeError && e.message.includes("is not three upper-case letters"));
  for (const [text, want] of [["12.50 USD", "12.50 USD"], ["1e3 JPY", "1E+3 JPY"], ["-0.0000001 EUR", "-1E-7 EUR"], ["1250E-2 USD", "12.50 USD"]])
    assert.equal(Money.parse(text!).toString(), want);
});
