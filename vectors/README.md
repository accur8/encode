# Test vectors

Data files that every library runs (spec/README.md, section 6). A file is a list of groups; a group is one type,
by the type's descriptor, with values of the type in both forms and inputs a reader refuses.

    scalars.json   every scalar type; a Num past 64 bits and with a scale below zero; a Date, a Time and a Money,
                   their ranges and the texts a reader takes; the range of a Timestamp
    shapes.json    a record with defaults, a list and a Map; enums; a record that holds itself; unions;
                   the names a library refuses
    depth.json     how deep a message nests, in each kind of container, at the max depth and past it; and wide messages;
                   counts that the bytes left do not back together
    aliases.json   a field read in JSON under its aliases; the descriptors a library refuses for an alias

An input of `refused` is `json`, a JSON value; or `text`, a string that holds the text given to the JSON reader,
for a text that is not JSON; or `msgpack`, in hex. `at` is what the error starts with.

`deep` holds messages too long to write out. `json`, `msgpack` (in hex) and `reads` (JSON that reads to the same value
and is not how a writer writes it) are each a list of parts, and the input is the parts one after the other, each its
`text` so many `times` over, once when `times` is not given:

    {"about": "256 levels", "msgpack": [{"text": "93c0c0", "times": 256}, {"text": "c0"}]}

With no `refused`, each form given is read, and each value read is written as `json` and as `msgpack` where the vector
has them. With `refused`, the one form given is refused, and the error ends with `refused`: the place before it is as long
as the message is deep. The vectors are for the default max depth, 256, which is one number in every library. A library's
own maximum is held by the library's own tests, as no other library need take a message as deep.

A group of a file here may instead hold `refusedDescriptor`, and then nothing but its descriptor: the error,
whole, with which a library refuses to compile the descriptor.

The Go library runs them in vectors_test.go, the Scala library in
scala/src/test/scala/a8/encode/VectorsTest.scala, the Java library in
java/src/test/java/io/accur8/encode/VectorsTest.java, and the TypeScript library in ts/test/vectors.test.ts.
resolve/ holds the vectors of transcoding (spec/README.md, section 10). A group pairs a writer's descriptor with a
reader's: `messages`, each a value the writer writes (`writer`, in JSON, or `writerMsgpack`, in hex) and what the
reader reads once the message is transcoded (`reader`, in JSON); `refused`, the error that refuses the pair; and
`refusedMessages`, each a value whose transcoding is refused, and where the error says the problem is; and `deep`, each
the writer's message (`msgpack`) and the message rewritten (`reader`), or the end of the error (`refused`), by parts as
above. Every
library runs them: Go in transcode_test.go, Scala in TranscoderTest.scala, Java in TranscoderTest.java, TypeScript
in test/transcode.test.ts.

    resolve/fields.json   fields added, dropped and changed; enums' cases and unions' members added and missing;
                          a record that holds itself; a nil for a writer's default
    resolve/depth.json    a message as deep as the max depth and one deeper, and a writer's default that nests
    resolve/aliases.json  a field renamed under an alias, read either way; the pairs an alias cannot settle

limits/ holds what a descriptor may cost (spec/README.md, sections 8 and 10), at each limit and past it, for the default
max schema text. A descriptor there is a list of parts, as the messages of `deep` are, and in a part that has `times`,
`{i}` is the number of the repetition, from 0, and `{i+1}` the next:

    {"about": "65 records", "descriptor": [{"text": "{\"types\":["}, {"text": "{\"name\":\"T{i}\", ... T{i+1} ...", "times": 64}, ...]}

With `hash`, the descriptor is compiled and has that schema hash. With `refused`, it is refused, and the error ends with
`refused`, for the place before it can be long. Every library runs them: Go in schema_limits_test.go, Scala and Java in
SchemaLimitsTest, TypeScript in test/schema_limits.test.ts.

    limits/descriptors.json   the canonical text, the types open at once, a descriptor and a default that nest deep, a
                              type's name, and the defaults of a schema
    limits/pairs.json         a writer's descriptor and a reader's: what two schemas take to compare, how deep the plan
                              goes, and in `messages` the writer's defaults in the place of nils

A limit is there so that a small descriptor is refused early. A new vector past a limit is first tried small, with the
limit set low: one that is not refused can take all the memory of the machine that runs the tests. So a vector whose cost
doubles with each type is no longer than it takes to pass the limit, 15 types, and never one that only the limit keeps small.

ENCODE_PRINT_VECTORS=1 prints what the library makes of each vector in place of holding the library to the file:
the way to see the bytes of a new vector, which are then checked by hand against the spec before the vector is
kept.
