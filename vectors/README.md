# Test vectors

Data files that every library runs (spec/README.md, section 6). A file is a list of groups; a group is one type,
by the type's descriptor, with values of the type in both forms and inputs a reader refuses.

    scalars.json   every scalar type; a Num past 64 bits and with a scale below zero; a Date, a Time and a Money,
                   their ranges and the texts a reader takes; the range of a Timestamp
    shapes.json    a record with defaults, a list and a Map; enums; a record that holds itself; unions
    aliases.json   a field read in JSON under its aliases; the descriptors a library refuses for an alias

An input of `refused` is `json`, a JSON value; or `text`, a string that holds the text given to the JSON reader,
for a text that is not JSON; or `msgpack`, in hex. `at` is what the error starts with.

A group of a file here may instead hold `refusedDescriptor`, and then nothing but its descriptor: the error,
whole, with which a library refuses to compile the descriptor.

The Go library runs them in vectors_test.go, the Scala library in
scala/src/test/scala/a8/encode/VectorsTest.scala, the Java library in
java/src/test/java/io/accur8/encode/VectorsTest.java, and the TypeScript library in ts/test/vectors.test.ts.
resolve/ holds the vectors of transcoding (spec/README.md, section 10). A group pairs a writer's descriptor with a
reader's: `messages`, each a value the writer writes (`writer`, in JSON, or `writerMsgpack`, in hex) and what the
reader reads once the message is transcoded (`reader`, in JSON); `refused`, the error that refuses the pair; and
`refusedMessages`, each a value whose transcoding is refused, and where the error says the problem is. Every
library runs them: Go in transcode_test.go, Scala in TranscoderTest.scala, Java in TranscoderTest.java, TypeScript
in test/transcode.test.ts.

    resolve/fields.json   fields added, dropped and changed; enums' cases and unions' members added and missing;
                          a record that holds itself; a nil for a writer's default
    resolve/aliases.json  a field renamed under an alias, read either way; the pairs an alias cannot settle

ENCODE_PRINT_VECTORS=1 prints what the library makes of each vector in place of holding the library to the file:
the way to see the bytes of a new vector, which are then checked by hand against the spec before the vector is
kept.
