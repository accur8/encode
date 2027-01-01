# The benchmark

One message, an order of eight lines and three tags, written and read by:

    encode-msgpack, encode-json         a codec as a generator writes one (order_codec.go, written by hand)
    schema-msgpack, schema-json         the library's Schema, from the message's descriptor, no generated code
    protobuf                            google.golang.org/protobuf, the same message as orderpb/order.proto
    encoding-json                       the standard library, by reflection

    nix develop --command bash -c 'cd bench && go test -run xxx -bench . -benchtime 2s .'

The module is apart from the library's, so the library takes on no dependency for a measurement.

## 2026-11-29, Apple M1 Max, Go 1.26.11

The message is 216 bytes in msgpack and 591 in JSON. (This file said 200 and 564 until 2026-12-05: those
are the sizes with one tag, which the test of the codec uses, and the message measured has three.)

| Write | ns | allocations |
|---|---|---|
| encode-msgpack | 123 | 0 |
| encode-json | 522 | 0 |
| schema-msgpack | 381 | 6 |
| schema-json | 928 | 7 |
| protobuf | 1018 | 12 |
| encoding-json | 1402 | 9 |

| Read | ns | allocations |
|---|---|---|
| encode-msgpack | 425 | 18 |
| encode-json | 1885 | 23 |
| schema-msgpack | 1217 | 60 |
| schema-json | 3099 | 67 |
| protobuf | 1546 | 39 |
| encoding-json | 6525 | 33 |

What the numbers do not say: the codec is written by hand in the shape of generated code and is not a
generator's output; the measurement is one message on one machine; and protobuf is the standard Go
implementation, not a generator of faster code such as vtprotobuf.

## The Scala library

The same message, in `scala/bench`, under JMH:

    encode-msgpack, encode-json         a codec as a generator writes one (OrderCodec in Order.scala, written by hand)
    schema-msgpack, schema-json         the library's Schema, from the message's descriptor, no generated code
    protobuf                            protobuf-java, the same message as orderpb/order.proto
    jackson                             jackson-module-scala, binding a case class

    nix develop --command bash -c 'cd scala && sbt "bench/Jmh/run -prof gc"'

### 2026-12-05, Apple M1 Max, JDK 21.0.13, Scala 3.8.4

| Write | ns | bytes allocated |
|---|---|---|
| encode-msgpack | 218 | 72 |
| encode-json | 623 | 112 |
| schema-msgpack | 515 | 936 |
| schema-json | 844 | 2904 |
| protobuf | 497 | 816 |
| jackson | 1109 | 1888 |

| Read | ns | bytes allocated |
|---|---|---|
| encode-msgpack | 274 | 1504 |
| encode-json | 1157 | 1656 |
| schema-msgpack | 546 | 2528 |
| schema-json | 3258 | 5880 |
| protobuf | 895 | 2600 |
| jackson | 2463 | 5056 |

The two writers of the codec write into a buffer used again for each message, as the Go benchmark's do; the
Schema's and the baselines' answer a new array each time.

The first measurement of this library, before any work on speed, had encode-msgpack writing in 514 ns and
encode-json reading in 3664 ns. What changed: a string's chars are copied to an array once and walked there,
where each `String.charAt` was a call; a Timestamp is written and read by arithmetic in place, where
`java.time`'s formatter and parser were used; an Int's digits are read and written in place; and a field's name
is matched against the bytes of the text, where a String was made for each name.

What the numbers do not say: the same as for the Go library, above. The two tables of this file are two
languages on one machine and are not a comparison of the languages.

## The TypeScript library

The same message, in `ts/bench`, each codec called for a second five times after a warm up, the least time kept:

    encode-msgpack, encode-json         a codec as a generator writes one (order.ts, written by hand)
    schema-msgpack, schema-json         the library's Schema, from the message's descriptor, no generated code
    protobuf-es                         @bufbuild/protobuf, the same message as orderpb/order.proto (ts/bench/protobuf.ts)
    msgpack-library                     @msgpack/msgpack, on the message as a plain object
    JSON.stringify, JSON.parse          the engine's own, on the message as a plain object

    nix develop --command bash -c 'cd ts && npm ci && npm run bench'

### 2026-12-05, Apple M1 Max, Node 24.22.3

The message is 253 bytes in protobuf.

| Write | ns |
|---|---|
| encode-msgpack | 457 |
| encode-json | 1678 |
| schema-msgpack | 1961 |
| schema-json | 2470 |
| protobuf-es | 2085 |
| msgpack-library | 2542 |
| JSON.stringify | 1935 |

| Read | ns |
|---|---|
| encode-msgpack | 832 |
| encode-json | 2859 |
| schema-msgpack | 2272 |
| schema-json | 6899 |
| protobuf-es | 2998 |
| msgpack-library | 2500 |
| JSON.parse | 1560 |

Reading JSON is the one place a baseline is faster: `JSON.parse` is the engine's own code, and reads the
message in about half the time of the codec. The two do not do the same work: the codec answers a message with
a `Date` and a `Map` and has checked every field's type and that no field is missing, where `JSON.parse`
answers the text's own strings and numbers with nothing checked.

The first measurement had encode-json writing in 2014 ns and encode-msgpack reading in 1227 ns. What changed:
a Timestamp is written by arithmetic, where `Date.toISOString` took 458 ns; and a short string is made from
its bytes in one call, where each char was added to the string in turn.

protobuf-es holds an int64 as a bigint, as the proto is written for the Go and the Scala benchmarks; the codec
holds an Int as a number. The proto's option `jstype = JS_NUMBER` would have protobuf-es hold a number too, and
is not used, so the three benchmarks measure one proto.

The table before protobuf-es was added (the same day, the same machine) had each codec 2 to 7% faster than
this one: the difference between two runs, not a change in the codecs.

## The count of how deep a message nests

Since 2026-12-31 a reader of msgpack counts the arrays and maps that are open, to refuse a message nested past the max
depth (spec section 3). What the count costs a read, before and after on one machine (Apple silicon, Go 1.26.11, JDK
21, Node 24.22.3), in ns:

| Read | Go | Scala | TypeScript |
|---|---|---|---|
| encode-msgpack | 282 to 300 (6%) | 189 to 212 (12%) | 534 to 561 (5%) |
| schema-msgpack | 772 to 785 (2%) | 336 to 365 (9%) | 1362 to 1170 |
| encode-json | 1305 to 1298 | 792 to 775 | 1770 to 1837 (4%) |
| schema-json | 2059 to 2050 | 1429 to 1452 (2%) in one run, 1424 to 1620 (14%) in another | 3929 to 3720 |

The Go and the TypeScript numbers are the least of several runs, and the Scala ones JMH's averages. TypeScript's Schema
is faster for another change made with the count: its functions no longer make a closure at each level. In Scala about
half the cost is the count taken down at each value and a quarter the work at each opening. A reader that kept the
place and the count in one 64-bit number took the 12% to 10%, and was not kept: every move of the place would be
written in that form. The Java library has no benchmark.
