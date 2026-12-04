# The benchmark

One message, an order of eight lines and three tags, written and read by:

    encode-msgpack, encode-json         a codec as a generator writes one (order_codec.go, written by hand)
    schema-msgpack, schema-json         the library's Schema, from the message's descriptor, no generated code
    protobuf                            google.golang.org/protobuf, the same message as orderpb/order.proto
    encoding-json                       the standard library, by reflection

    nix develop --command bash -c 'cd bench && go test -run xxx -bench . -benchtime 2s .'

The module is apart from the library's, so the library takes on no dependency for a measurement.

## 2026-11-29, Apple M1 Max, Go 1.26.11

The message is 200 bytes in msgpack and 564 in JSON.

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
