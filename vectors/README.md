# Test vectors

Data files that every library runs (spec/README.md, section 6). A file is a list of groups; a group is one type,
by the type's descriptor, with values of the type in both forms and inputs a reader refuses.

    scalars.json   every scalar type; a Num past 64 bits and with a scale below zero
    shapes.json    a record with defaults, a list and a Map; enums; a record that holds itself; unions

The Go library runs them in vectors_test.go, the Scala library in
scala/src/test/scala/a8/encode/VectorsTest.scala, and the TypeScript library in ts/test/vectors.test.ts.
ENCODE_PRINT_VECTORS=1 prints what the library makes of each vector in place of holding the library to the file:
the way to see the bytes of a new vector, which are then checked by hand against the spec before the vector is
kept.
