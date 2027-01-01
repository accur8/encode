// The JSON writer and reader at the level a codec drives them: the cases of the Go library's json_test.go and of
// the Scala library's JsonTest, held here to the same text and errors.

import assert from "node:assert/strict";
import { test } from "node:test";
import { EncodeError, JsonReader, JsonWriter, member } from "../src/index.js";

const reader = (text: string, passUnknown = false): JsonReader => new JsonReader(text, passUnknown);

function written(write: (w: JsonWriter) => void): string {
  const w = new JsonWriter();
  write(w);
  return w.toString();
}

function refused(text: string, want: string, read: () => unknown): void {
  assert.throws(read, (e: unknown) => {
    assert.ok(e instanceof EncodeError, `${text}: ${String(e)}`);
    assert.equal(e.message, want, text);
    return true;
  }, `${text} was read; want the error "${want}"`);
}

test("what the writer writes reads back, by JSON.parse and by the reader, as the string written; a lone surrogate is sent as U+FFFD", () => {
  const all = Array.from({ length: 0x80 }, (_, c) => String.fromCharCode(c)).join("");
  for (const s of ["", "plain", all, "é ☃ 😀", "a b", 'back\\slash "quoted"']) {
    const text = written((w) => w.str(s));
    assert.equal(JSON.parse(text), s, text);
    const r = reader(text);
    assert.equal(r.str(), s);
    r.done();
  }
  // A JsonWriter writes a string, which a lone surrogate is in: the UTF-8 the text is sent as has U+FFFD.
  assert.equal(new TextDecoder().decode(new TextEncoder().encode(written((w) => w.str("a\ud800b\udc00")))), '"a�b�"');
});

test("the forms of an object's keys and of a union's member", () => {
  const text = written((w) => {
    w.raw("{");
    w.field(true, member("bytes"));
    w.bytes(Uint8Array.of(0, 255));
    w.field(false, member("-7"));
    w.int(-9223372036854775808n);
    w.field(false, member("null"));
    w.nul();
    w.field(false, member("bool"));
    w.bool(true);
    w.field(false, member("tag"));
    w.tag("Int");
    w.int(5);
    w.raw("}");
    w.raw("}");
  });
  assert.equal(text, '{"bytes":"AP8=","-7":-9223372036854775808,"null":null,"bool":true,"tag":{"Int":5}}');
});

test("each kind of value reads from the text, with space between", () => {
  const r = reader(' [ 9007199254740993 , -9223372036854775808, "a\\n\\"é😀\\/" ,"AP8=", true,false , null, {"skipped": [1, {"a": "}]"}], "b": null} ] ');
  r.arrayOpen();
  let first = true;
  const next = (): void => {
    assert.ok(r.arrayMore(first), "the array should have another value");
    first = false;
  };
  next();
  // one past what a number holds exactly: the Int is read from the digits, as a bigint
  assert.equal(r.bigInt(), 9007199254740993n);
  next();
  assert.equal(r.bigInt(), -9223372036854775808n);
  next();
  assert.equal(r.str(), 'a\n"é😀/');
  next();
  assert.deepEqual(Array.from(r.bytes()), [0, 255]);
  next();
  assert.equal(r.bool(), true);
  next();
  assert.equal(r.bool(), false);
  next();
  assert.ok(r.nul(), "a null is next");
  next();
  r.skip();
  assert.ok(!r.arrayMore(first), "the array should end");
  r.done();
});

test("a record's names come in lower case", () => {
  const r = reader('{"JobUid": 1, "naMe": 2}');
  r.objectOpen();
  let first = true;
  for (const want of ["jobuid", "name"]) {
    assert.equal(r.key(first), want);
    first = false;
    r.int();
  }
  assert.equal(r.key(first), undefined);
});

test("a Map is a list of [key, value] pairs, written and read", () => {
  const text = written((w) => {
    w.raw("[[");
    w.str("a");
    w.raw(",");
    w.int(1);
    w.raw("],[");
    w.int(-7);
    w.raw(",");
    w.int(2);
    w.raw("]]");
  });
  assert.equal(text, '[["a",1],[-7,2]]');
  const r = reader(' [ ["a", 1] , ["b", 2] ] ');
  r.mapOpen();
  let first = true;
  for (const want of ["a", "b"]) {
    assert.ok(r.mapMore(first), "a pair should be next");
    first = false;
    assert.equal(r.str(), want);
    r.pairValue();
    r.int();
    r.pairEnd();
  }
  assert.ok(!r.mapMore(first), "the Map should end");
  r.done();
  const cases: [string, string][] = [
    ['{"a": 1}', "expected a Map, which is a list of [key, value] pairs and found an object at byte 0"],
    ['["a", 1]', "expected a [key, value] pair and found a string at byte 1"],
    ['[["a"]]', "expected a comma and the pair's value and found ']' at byte 5"],
    ['[["a",1,2]]', "expected the end of the pair: a key and a value and found ',' at byte 7"],
  ];
  for (const [text, want] of cases) {
    refused(text, want, () => {
      const r = reader(text);
      r.mapOpen();
      r.mapMore(true);
      r.str();
      r.pairValue();
      r.int();
      r.pairEnd();
    });
  }
});

test('an enum\'s case with fields is {"case": name, ...fields}, the member "case" anywhere in the object', () => {
  const names = ["Failed", "Ok"];
  const text = written((w) => {
    w.caseOpen("Failed");
    w.field(false, member("reason"));
    w.str("r");
    w.raw("}");
  });
  assert.equal(text, '{"case":"Failed","reason":"r"}');
  for (const text of ['{"reason": {"case": "Ok"}, "CASE": "failed"}', '{"case": "Failed", "reason": "r"}']) {
    const r = reader(text);
    assert.equal(r.caseTag(names, "Outcome"), -1, text); // -1 - the index: the reader is left at the object
    r.skip(); // the fields are next: the object, whole
    r.done();
  }
  const bare = reader('"ok"');
  assert.equal(bare.caseTag(names, "Outcome"), 1);
  bare.done();
  const noFields = reader('{"case": "Ok"}');
  assert.equal(noFields.caseTag(names, "Outcome"), -2);
  noFields.skip();
  noFields.done();
  const cases: [string, string][] = [
    ['{"reason": "r"}', 'Outcome: the object at byte 0 has no member "case", which names a case of Outcome (Failed, Ok)'],
    ["{}", 'Outcome: the object at byte 0 has no member "case", which names a case of Outcome (Failed, Ok)'],
    ['{"case": "No"}', 'Outcome: "No" is not a case of Outcome (Failed, Ok)'],
    ['{"Failed": {}}', 'Outcome: the object at byte 0 has no member "case", which names a case of Outcome (Failed, Ok)'],
    ['{"case": 0}', "Outcome: expected a case by name and found a number at byte 9"],
    ["[0, {}]", "Outcome: expected a case by name and found an array at byte 0"],
    ["1", "Outcome: expected a case by name and found a number at byte 0"],
  ];
  for (const [text, want] of cases) refused(text, want, () => reader(text).caseTag(names, "Outcome"));
});

test("the error names what was wanted, what the text has, and where", () => {
  const ints: [string, string][] = [
    ["1.5", "the number 1.5 at byte 0 is not an Int"],
    ["1e3", "the number 1e3 at byte 0 is not an Int"],
    ["007", "the number 007 at byte 0 is not an Int"],
    ["-07", "the number -07 at byte 0 is not an Int"],
    ["00", "the number 00 at byte 0 is not an Int"],
    ["+5", "the number +5 at byte 0 is not an Int"],
    ["9223372036854775808", "the number 9223372036854775808 at byte 0 is not an Int"],
    ['"1"', "expected a number and found a string at byte 0"],
    ["", "expected a number and found the end of the text at byte 0"],
  ];
  for (const [text, want] of ints) {
    refused(text, want, () => reader(text).bigInt());
    refused(text, want, () => reader(text).int());
  }
  const strs: [string, string][] = [
    ["5", "expected a string and found a number at byte 0"],
    ['"abc', "the text ends inside the string at byte 0"],
    ['"a\\qb"', "\\q is not an escape, in the string at byte 0"],
    ['"a\\u12"', "a \\u that four hex digits do not follow, in the string at byte 0"],
    ['"a\tb"', "a control character inside the string at byte 0"],
  ];
  for (const [text, want] of strs) refused(text, want, () => reader(text).str());
  refused('"not base64!"', "the string at byte 0 is not base64", () => reader('"not base64!"').bytes());
  refused(" 2]", "expected a comma or ] and found a number at byte 1", () => reader(" 2]").arrayMore(false));
  const skips: [string, string][] = [
    ["]", "expected a value and found ']' at byte 0"],
    ['{"a": [1, 2}', "expected a value and found the end of the text at byte 12"],
    ["[1, 2", "expected a value and found the end of the text at byte 5"],
    ["nul", "expected a value and found null at byte 0"],
  ];
  for (const [text, want] of skips) refused(text, want, () => reader(text).skip());
  refused("{} x", "1 bytes follow the end of the message, from byte 3", () => {
    const r = reader("{} x");
    r.skip();
    r.done();
  });
});

test("a name a record does not have is refused as the text has the name, or read past", () => {
  const read = (pass: boolean): void => {
    const r = reader('{"Text_Body": [1, {"a": 2}]}', pass);
    r.objectOpen();
    assert.ok(r.nextKey(true));
    r.unknown("SendRequest", "to, textBody");
    assert.ok(!r.nextKey(false), "the object should end");
    r.done();
  };
  refused("Text_Body", 'SendRequest: the text has the member "Text_Body", and SendRequest has no field of that name: the fields of SendRequest are to, textBody', () => read(false));
  read(true);
});
