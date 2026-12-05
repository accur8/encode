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
    msgpack-library                     @msgpack/msgpack, on the message as a plain object
    JSON.stringify, JSON.parse          the engine's own, on the message as a plain object

    nix develop --command bash -c 'cd ts && npm ci && npm run bench'

### 2026-12-05, Apple M1 Max, Node 24.22.3

| Write | ns |
|---|---|
| encode-msgpack | 435 |
| encode-json | 1581 |
| schema-msgpack | 1845 |
| schema-json | 2323 |
| msgpack-library | 2411 |
| JSON.stringify | 1842 |

| Read | ns |
|---|---|
| encode-msgpack | 787 |
| encode-json | 2794 |
| schema-msgpack | 2131 |
| schema-json | 6524 |
| msgpack-library | 2362 |
| JSON.parse | 1471 |

Reading JSON is the one place a baseline is faster: `JSON.parse` is the engine's own code, and reads the
message in about half the time of the codec. The two do not do the same work: the codec answers a message with
a `Date` and a `Map` and has checked every field's type and that no field is missing, where `JSON.parse`
answers the text's own strings and numbers with nothing checked.

The first measurement had encode-json writing in 2014 ns and encode-msgpack reading in 1227 ns. What changed:
a Timestamp is written by arithmetic, where `Date.toISOString` took 458 ns; and a short string is made from
its bytes in one call, where each char was added to the string in turn.

There is no protobuf baseline here, as there is for Go and for Scala.
