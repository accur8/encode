# Accur8 Encode

One message, read the same in Go, Scala, Java and TypeScript.

Accur8 Encode is the libraries that write and read the types of a checkpoint model in msgpack and in JSON, the spec
the libraries follow, and the test vectors every library runs.

| Layer | Where | What |
|---|---|---|
| The model and the generators | checkpoint programs, outside this repo | read a model, write Go, Scala or TypeScript for each type (Java: not written yet) |
| The libraries | this repo | the msgpack and JSON readers and writers, one library per language, published as versions |
| Generated code | each repo that uses a model | thin code per type that calls a library |

First principle: high performance parsing. A parser is native code in each language, and generated code reads a
message straight from the bytes into the message's type.

## Layout

    spec/       the spec: the types, the canonical text and the schema hash, the msgpack form, the JSON form
    vectors/    the test vectors, as data files: every library runs every vector
    num/        the Go library's decimal, the type of a Num
    *.go        the Go library: the readers and writers generated code calls, and Schema, which reads and
                writes a type from the type's descriptor with no generated code, the module github.com/accur8/encode (milestone 1)
    scala/      the Scala library, the package a8.encode: the same readers and writers, and Schema; sbt, Scala 3
    java/       the Java library, the package io.accur8.encode: the same, for Java 25 and later, with no dependency; its
                README.md has what differs from the Scala library
    compare/    holds the Java library to the Scala library, over the vectors damaged at random
    ts/         the TypeScript library, @accur8/encode: the same, for a browser and for Node, with no dependency

## Working here

GitHub runs every library's tests on each push to master (.github/workflows/test.yml), in the dev shell below.

    nix develop --command go test ./...
    nix develop --command bash -c 'cd scala && sbt test'
    nix develop .#java --command bash -c 'cd java && sbt test'
    nix develop --command bash -c 'cd ts && npm ci && npm test'
    nix develop .#browser --command bash -c 'cd ts && npm ci && npm run test:browser'   # Chromium, Firefox, WebKit

## Publishing

The Go library is published by a tag on GitHub (`v0.1.1`): the Go module proxy fetches the tag.

The Scala, Java and TypeScript libraries are published to locus, accur8's artifact repository, from a machine whose
`~/.a8/repo.properties` holds locus's addresses and credentials. A release is what a project depends on; a
snapshot is culled after 60 days. All refuse to publish over a version that is there already.

    nix develop --command bash -c 'cd scala && sbt test publishRelease'   # io.accur8 % encode_3 % 0.1.0-<yyyyMMdd_HHmm>_<branch>
    nix develop .#java --command bash -c 'cd java && sbt test publishRelease'   # io.accur8 % encode % 0.1.0-<yyyyMMdd_HHmm>_<branch>
    nix develop --command ts/publish.py --release                         # @accur8/encode@0.1.0-<commit>

A project installs the TypeScript library with one line in its `.npmrc`, `@accur8:registry=<repo_url>/npm/`, and
`npm install @accur8/encode`. Publishing to Maven Central and the npm registry is for later.

The libraries are under the Accur8 License 1.0 (LICENSE).
