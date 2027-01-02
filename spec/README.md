# The Accur8 Encode spec

Draft 4, 2026-12-13. A sentence here is a rule when a test vector in `vectors/` holds a library to the
sentence; section 7 lists what no vector or decision covers yet.

The words *writer* and *reader* name the two ends of one message. A *library* is one language's implementation of
this spec.

## 1. The types

A message is a value of a type a checkpoint model declares. The types:

| Type | What a value is |
|---|---|
| `Str` | text, Unicode |
| `Int` | a whole number from -2^63 to 2^63-1 |
| `Num` | a decimal number, exact: an integer coefficient and a scale. 12.50 is the coefficient 1250 and the scale 2 |
| `Bool` | true or false |
| `Bytes` | a sequence of bytes |
| `Timestamp` | an instant, in UTC, to the millisecond, from 0000-01-01T00:00:00.000Z to 9999-12-31T23:59:59.999Z |
| `Duration` | a length of time, to the millisecond, at most 9223372036854 milliseconds either side of zero (about 292 years, what the Go library holds in nanoseconds) |
| `Json` | any JSON value |
| `Date` | a day of the Gregorian calendar, from 0000-01-01 to 9999-12-31, with no time and no zone |
| `Time` | a time of day, from 00:00:00.000 to 23:59:59.999, to the millisecond, with no date and no zone |
| `Money` | an amount, a `Num`, in a currency |
| `[T]` | a list of T |
| `Map[K, V]` | keys of K, each with a value of V. K is `Str` or `Int` |
| a record | named fields, each of a type. A field may have a default |
| an enum | one of several named cases. A case may have fields, as a record has |
| a union `A \| B` | a value of one of the member types. Each member is a type the model names |
| `T?` | a T, or null. The same as the union `T \| Null` |

A field's name, a case's name and a member's name are matched without regard to letter case everywhere in this
spec: two names that differ only in case are one name, as they are in the checkpoint language.

A `Num`'s scale is held: 1.5 and 1.50 are equal as numbers, and each is written with the scale the writer
holds. The forms hold every `Num`: no count of digits is refused. The scale is an integer of 32 bits, and a
reader takes one from -1000 to 1000 and refuses any other, in both forms, a `Money`'s amount too: `the scale 1001 is past
the limit of 1000`. A `Num` in plain notation has as many digits as its scale, so a few bytes with a large one would be
gigabytes to a program that prints or compares it. A writer does not check.

A `Date`'s range is the years a year of four digits writes, in both forms: every `Date` crosses msgpack and JSON
alike, and every library holds the range. A `Time` has no leap second. A `Money`'s amount holds its scale as a
`Num` does. A `Money`'s currency is a code of three upper-case letters, A to Z (`USD`): the form of an ISO 4217
code, not checked against the list. Every `Money` has a currency.

An opaque type (`opaque type JobUid = Str`) is, in a message, the type the opaque type wraps.

An `Int` in TypeScript. A number of JavaScript holds an integer exactly only below 2^53 either side of zero, and an
`Int` reaches 2^63-1. The TypeScript library reads an `Int` either way, by the reader's choice: `int()` answers a
number and refuses an `Int` of 2^53 or more either side of zero, in both forms, with an error at the place;
`bigInt()` answers every `Int`. Its Schema holds every `Int` as a bigint. A codec generated in TypeScript from a
model holds an `Int` as a number, so it refuses a message with such an `Int`, which the Go, the Scala and the Java
codecs read. The refusal is never a rounding: no `Int` is read as a different number. A field whose values reach
2^53 (a time in nanoseconds, a 64-bit hash or id) is to carry a mark in the model, and a generated TypeScript codec
is to hold a marked field as a bigint. The mark changes neither the canonical text nor the schema hash: the field
is an `Int` in every form and every language. No mark is built: the first field that needs one builds it (section
7, point 5).

## 2. The canonical text and the schema hash

The *canonical text* of a type says everything the msgpack form of the type depends on, and nothing else. The
*schema hash* of a type is the SHA-256 of the canonical text's UTF-8 bytes, written as 64 hex digits in lower case,
or carried as the 32 bytes.

Two types with the same canonical text are the same on the wire, whatever the model names them.

The text of a type, after every name is replaced by what the name stands for and every opaque type by what the
opaque type wraps:

| Type | Text |
|---|---|
| `Str` `Int` `Num` `Bool` `Bytes` `Timestamp` `Duration` `Json` `Date` `Time` `Money` | the name in lower case |
| `Null` | `null` |
| `[T]` | `[` the text of T `]` |
| `Map[K, V]` | `map[` the text of K `,` the text of V `]` |
| a record | `record{` the fields `}` |
| an enum | `enum{` the cases `}` |
| a union | each member, `\|` between |
| a record or enum inside itself | `^n`: the record or enum n records and enums up from where the text is. `^0` is the nearest one being written |

- A field is `name:type`, or `name?:type` when the field has a default. The default's value is not in the text.
- Fields are written in the order of their names in lower case, `,` between. Names are written in lower case.
- A case is `name`, or `name(` the case's fields `)` for a case with fields. Cases are written in the order of
  their names in lower case, `,` between.
- A union's member is `name=type`: the name of the member's type in lower case, then the type's text. A member
  that is `Str`, `Int` or another type of section 1's first eleven rows is the type's word alone, and the word is
  the member's name. Members are written in the order of their names, with `null` last.
- `T?` where T is one type is the text of T, `|null`, with no name.
- A type's own name is in the text only where the type is a member of a union, as a field's name and a case's
  name are in the text.
- There is no white space in a text.
- A `name` is a letter of `a` to `z` or `_`, then letters, digits and `_`: a name of the checkpoint language, in lower
  case. A union's member's name may hold `.`, `$` and `-` too. A library refuses a descriptor with any other (section 8). So a text is read in one way only, and two types that
  are not the same on the wire do not have one text.

Examples:

    record{email:str,name?:str}
    record{level:enum{high,low},subject:int|str,weights:map[str,int]}
    record{pet:cat=record{name:str}|dog=record{breed:str,name:str}|null}
    enum{failed(code:int,reason:str),ok,retry(after:int,inner:record{label:str,weight:int}|null)}

The grammar:

    type   = alt [ "|null" ]
           | member "|" member { "|" member } [ "|null" ]
    member = name "=" alt
           | "str" | "int" | "num" | "bool" | "bytes" | "timestamp" | "duration" | "json"
           | "date" | "time" | "money"
    alt    = "str" | "int" | "num" | "bool" | "bytes" | "timestamp" | "duration" | "json"
           | "date" | "time" | "money"
           | "[" type "]"
           | "map[" type "," type "]"
           | "record{" [ field { "," field } ] "}"
           | "enum{" case { "," case } "}"
           | "^" digits
    field  = name [ "?" ] ":" type
    case   = name [ "(" [ field { "," field } ] ")" ]

## 3. The msgpack form

msgpack is the form between two ends that are both generated from a model. The form has no field names: the two
ends agree on a message's fields and their order by the schema hash.

| Type | msgpack |
|---|---|
| `Str` | str |
| `Int` | int. A writer writes the shortest integer form that holds the value. A reader takes any integer form; an unsigned value past 2^63-1 is an error |
| `Bool` | true or false |
| `Bytes` | bin |
| `Num` | array of two: the coefficient, then the scale, an int. The coefficient is an int when the coefficient is from -2^63 to 2^63-1; else a bin, the coefficient in two's complement, the high byte first, in the fewest bytes. A reader refuses a bin that is not the fewest bytes, and a bin whose coefficient an int holds: one `Num` has one form |
| `Timestamp` | int: milliseconds since 1970-01-01T00:00:00Z. A writer refuses to write, and a reader refuses, a count outside 0000-01-01T00:00:00.000Z to 9999-12-31T23:59:59.999Z, -62167219200000 to 253402300799999 |
| `Duration` | int: milliseconds. A reader refuses a count longer than a `Duration` |
| `Json` | str: the JSON text. A reader refuses a text that is not JSON |
| `Date` | int: days since 1970-01-01, below zero before it. A reader refuses a count outside 0000-01-01 to 9999-12-31, -719528 to 2932896 |
| `Time` | int: milliseconds since midnight. A reader refuses a count that is not 0 to 86399999 |
| `Money` | array of three: the amount's coefficient and scale, each as in a `Num`'s array, then the currency, a str. A reader refuses a currency that is not three upper-case letters |
| null | nil |
| `[T]` | array |
| `Map[K, V]` | map. The order of the entries says nothing |
| a record | array of the record's fields, in the order of the canonical text |
| an enum's case without fields | int: the case's index, the cases numbered from 0 in the order of the canonical text |
| an enum's case with fields | array of two: the case's index, then the case's fields as a record |
| a union of two or more members that are not null | array of two: the member's index, then the value. Members are numbered from 0 in the order of the canonical text, which is the order of the members' names, null not counted |
| `T?` where T is one type | nil, or the value of T as T is written |

- A reader takes nil for a field that has a default and gives the field the default.
- A record whose array does not have exactly as many values as the record has fields is an error.
- An index that is no case or no member is an error.
- A case and a member are in a message as an index and never as a name. The names are in the canonical text, so
  a reader that holds the writer's text and its own maps the writer's index to its own by name.
- Bytes after the end of the message are an error.
- msgpack float, ext and the reserved byte 0xc1 are not part of the form.
- A count the message cannot back is an error, before a reader makes anything of that size. A value is one byte at the
  least, so at each opening the values of that array or map (two for a map's entry), and those every array and map open
  around it still has to come, are together no more than the bytes left: `25 values are still to come at byte 6, and the
  message has 24 bytes left`. A count that is past the bytes left by itself has an error of its own. What a reader makes
  for the counts of a message is so many values as the message has bytes at the most, however its lists nest.
- A message nests no deeper than the reader's *max depth* (section 11), 256 levels when nothing is set. A level is an
  array or a map that is open, an empty one too, so a `Num`, a `Money`, a union's member and an enum's case with fields
  are each a level, and the record of a case's fields is one more. A message as deep as the limit is read; an opening
  one level deeper is an error that names the limit and the byte of the opening: `the message nests deeper than the
  limit of 256 levels at byte 256`. What a reader reads past is counted as what it reads. A `Json` is a str, and the
  inside of its text is not counted. A writer does not check how deep the message it writes nests: a message deeper than
  a receiver's limit is refused by that receiver, whatever the writer's own limit is.

A reader of msgpack fails at the first problem, and the error says where in the message the problem is: the
message's name, then the fields down to the value. A reader does not mend a message.

## 4. The JSON form

JSON is the form a person reads and the form of a caller that is not generated from the model: a checkpoint
program, a browser, a command line. The form is checkpoint's plain JSON.

| Type | JSON |
|---|---|
| `Str` | a string |
| `Int` | a number with no fraction and no exponent |
| `Bool` | `true` or `false` |
| `Bytes` | a string: base64, the standard alphabet, padded |
| `Num` | a number that reads back to the same coefficient and scale. Plain notation with the scale's digits after the point (`12.50`) when the scale is zero or more and at most six zeros follow the point before the first digit; else one digit, the rest after a point, and an exponent: the coefficient 1 and the scale -3 is `1E+3`. A reader takes either notation for any `Num` |
| `Timestamp` | a string, `2026-10-26T14:30:00.000Z`: UTC, four digits of year, three digits of milliseconds. A reader takes RFC 3339 with any offset and any number of fraction digits, and drops what is finer than a millisecond. A writer refuses to write a `Timestamp` outside the range of a `Timestamp`, with an error at the field, and a reader refuses a text whose instant, in UTC, is outside the range (`0000-01-01T00:30:00+01:00`, `9999-12-31T23:30:00-01:00`) |
| `Duration` | a string, an amount and a unit (`"5 m"`, `"165.1 s"`). A reader also takes a number, of milliseconds |
| `Json` | the value, in place |
| `Date` | a string, `2026-10-26`: four digits of year, two of month, two of day. A reader takes that and nothing else, and refuses a day the calendar does not have |
| `Time` | a string, `14:30:00.000`: two digits each of hour, minute and second, and three of milliseconds. A reader also takes no point and no fraction, and a fraction of any number of digits, and drops what is finer than a millisecond. No offset, no white space |
| `Money` | a string, `12.50 USD`: the amount as a `Num` is written, one space, the currency. A reader takes the amount in either notation of a `Num`, then exactly one space and three upper-case letters |
| null | `null` |
| `[T]` | an array |
| `Map[K, V]` | an array of `[key, value]` arrays, each key as the key's type is written |
| a record | an object, each field under the field's name as the model writes the name |
| an enum's case without fields | a string: the case's name |
| an enum's case with fields | an object: the member `"case"` with the case's name, and the case's fields beside it |
| a union | an object of one member: the name of the member's type, then the value |

Writing:

- A writer writes every field of a record: a field that holds its default, and a field that is null.
- A writer writes no white space.

Reading:

- A reader matches a member's name to a field without regard to letter case, by the field's name or one of its
  aliases (section 12). An object that holds one field twice, under two of the field's names, is an error.
- A field the object does not have is given the field's default; a field with no default that is nullable is
  null; a field with neither is an error.
- A member the record does not have is an error that says the member's name and the record's fields. A reader
  can be told to read past such members: Go `JSONReader.PassUnknown`, Scala, Java and TypeScript `passUnknown`.
- The member `"case"` of an enum's case may come anywhere in the object. `case` is not a field's name: the
  checkpoint language reserves the word.
- A reader fails at the first problem, and the error says where: the message's name, then the fields down to the
  value.
- A text nests no deeper than the reader's max depth, as a message in msgpack does (section 3), with the same words in
  the error. A level is a `[` or a `{` that is open, so a `Map` is a level and each of its pairs one more, and an
  enum's case with fields is one. The inside of a `Json` is not counted. A member that is read past because the record
  does not have it is counted, whatever it is for the writer. A writer does not check.

Every other choice a reader could make (a string where a number goes, a single value where a list goes, warnings,
every problem collected) is not in this draft.

## 5. An endpoint

An endpoint is a name, a request type and a response type. The name is the model's namespace, a dot, and the
endpoint's name with the first letter in upper case: `orders.v2.Place`; or the endpoint's name alone, `Place`, when
the model states no namespace. A namespace may end in a version (`orders.v2`) and need not (`orders`): a version is
part of the name and nothing more, and two versions of an endpoint are two endpoints.

A call carries the schema hash the request was written under and the schema hash the caller reads the response
under. How a call travels (the frame, the header, authorization) is the mesh's and is not in this spec.

## 6. The test vectors

A vector is data, in `vectors/`. Every library runs every vector with no generated code, by the type's
descriptor (section 8). A file is a list of groups, and a group is one type:

    descriptor   the type's descriptor, in the JSON form
    text, hash   the canonical text and the schema hash a library makes from the descriptor
    values       each a value in the JSON form as a writer writes the value, and the value's msgpack bytes in hex;
                 and other JSON texts a reader reads to the same value
    refused      each an input that a reader refuses, and where the error says the problem is. The input is a
                 JSON value, a text that is not JSON, or msgpack
    deep         messages that nest as deep as the max depth lets one, or are wide, and are read; and ones that nest
                 deeper, and the end of the error. Each is given by a rule and not written out (vectors/README.md)

`vectors/limits/` holds descriptors, and pairs of them, that are at a limit of section 8 or 10 and are taken, or are past
one and are refused, each given by a rule (vectors/README.md).

A library passes a value when the library reads the JSON into the value, writes the msgpack bytes given, reads
those bytes back, and writes the JSON given. A library passes a refusal when the library refuses the input and
the error starts with the place given.

## 7. Not settled

Each of these is something the libraries do one way today with no decision behind it, or do not do. Where the
libraries differ, the point says how.

1. A `Str` that is not valid UTF-8: in msgpack, and in JSON.
2. An object with two members of one name, or two that differ only in letter case.
3. A `Map` with one key twice.
4. A limit on how long a string is. (Settled: how deep a message nests, sections 3, 4 and 11: one default, and a
   maximum that is each library's own.)
5. The mark a model puts on a field whose `Int` values reach 2^53, so that a generated TypeScript codec holds the
   field as a bigint (section 1, an `Int` in TypeScript): the mark is not built, and its form (an annotation on the
   field, or an opaque type the generators know) is not decided.
6. Where a value is narrowed, a reader takes a flag (section 13, not built). The defaults, which are what every
   library does today:
   - a `Timestamp`, a `Duration` or a `Time` finer than a millisecond is cut to the millisecond. The flag's
     other settings: refuse, round;
   - a `Num` with digits the type it is read into does not hold (a float, a decimal of fixed precision) is
     refused. The flag's other settings: round, cut;
   - a value out of the type's range (an `Int` past 64 bits) is refused, and has no flag.
7. A `Json` is kept as the text has the value, white space and all: two readers of one message hold one
   text, and two writers of one value may not write one text.
8. `Json?`: in the JSON form a `Json` that is null and no `Json` are one text.
9. A field that is nullable and has a default other than null: a null written in msgpack is read as the
   default.
10. Where an error is: each library words the place its own way, and a vector holds only the start of the
    place.
11. The text of a `Duration`: the units and the rounding, which are checkpoint's today.
12. (Reading under one schema a message written under another: section 10.)

## 8. The descriptor

Every library reads a descriptor: Go `CompileDescriptorJSON`, Scala and Java `Schema.compileDescriptorJson`, TypeScript
`compileDescriptorJson`. Every vector is run by one. Of the points at the section's end, one is not settled.

The canonical text says what the msgpack form depends on and no more. The JSON form depends on three things the
canonical text does not hold: a field's name as the model writes the name, the name of each member of a union,
and the value of a default. A *descriptor* holds all of a type: what the canonical text holds, and those three.
A library that holds a type's descriptor reads and writes both forms of the type with no generated code.

A descriptor is itself a message: a value of the type `Descriptor` below, written in the JSON form or the
msgpack form like any other message. A library reads a descriptor with the library's own reader.

    record Descriptor { types: [Declared], root: Type }

    record Declared   { name: Str, is: Shape }

    enum Shape {
      Record(fields: [Field])
      Enum(cases: [Case])
      Over(carrier: Type)          -- a type of the model's own over a carrier: an opaque type, a plugged-in type
    }

    enum Type {
      Str, Int, Num, Bool, Bytes, Timestamp, Duration, Json, Date, Time, Money, Null
      List(of: Type)
      Map(key: Type, value: Type)
      Union(members: [Type])
      Named(name: Str)             -- a type of `types`, by name
    }

    record Field   { name: Str, type: Type, default: Default?, aliases: [Str]? }
    record Default { value: Json }
    record Case    { name: Str, fields: [Field]? }

- Every record and every enum is declared once in `types` and named where the record or enum is used. A type
  that holds itself names itself.
- A name is written as the model writes the name, with the model's letter case.
- The name of a field or a case is a letter of `A` to `Z` or `a` to `z` or `_`, then letters, digits and `_`. A type's may
  hold `.`, `$` and `-` after the first too: checkpoint names a record of a program `module.Record` where two modules have
  the record, and `record$9` where the model gives it no name. Any other is refused when the descriptor is compiled, for the canonical text writes a name as it is: a field named
  `a:int,b` would have the text, and the hash, of the two fields `a` and `b`. An alias is not in the text and may be any
  name. The errors, where `D` is the declared type and `R` the record (`Enum.case` for a case's fields):

      the descriptor declares a type named "a=b", which is not a name: a type's name is a letter or _, then letters, digits and _ . $ -
      D: the case "a,b" is not a name: a name is a letter or _, then letters, digits and _
      R: the field "a:int,b" is not a name: a name is a letter or _, then letters, digits and _
- A field's `aliases` are the names the field had before a rename (section 12). A field with none has no
  `aliases`, or an empty list: the two are one.
- A default's `value` is the default in the JSON form of the field's type. A field with no default has no
  `Default`, which is not a `Default` whose value is null.
- A case with no fields has no `fields`; a case with fields has one field at the least.
- A union's member has a name: `Named` gives the name, and each other type is named by its word (`Str`, `Int`).
  A union has no two members of one name. A list, a map or a union is a member only through a declared type,
  but for `T?`, whose one type needs no name.
- `Over` is where a type with rules of its own goes. A reader that does not know the type's name reads the
  carrier.

The canonical text of a descriptor's `root` is the text of section 2, made by these rules: a `Named` is replaced
by what the name declares (an `Over` by the carrier's text), a name is put in lower case, and a record or enum
met inside itself is written `^n`. A descriptor's schema hash is the hash of that text, so two descriptors that
differ only in names' letter case, in type names, in defaults or in aliases have one hash.

**What a descriptor may cost.** A server reads a descriptor from a caller it has not authorized yet (section 11), and a
descriptor of a few kilobytes can describe a great deal: the canonical text writes a type out at each place the type is
used, so a type with two fields of the type before it, which has two fields of the type before that, doubles the text
with each. 32 such types are 6 KB, and a text of 56 GB. So every library refuses a descriptor past these limits, with one
error, and refuses it before it has done the work. `R` is the root's name, and `P` the place, which may be many:

| What | Limit | The error |
|---|---|---|
| the canonical text, in bytes, held while it is written | *max schema text* (section 11), 65,536 when nothing is set | `R: the canonical text is longer than the limit of 65536 bytes` |
| the defaults of the schema, all told | max schema text | `P: the schema's defaults are longer than the limit of 65536, each record in them filled` |
| the types open at once | 64 | `P: the types nest deeper than the limit of 64` |
| how deep the descriptor nests as a message, in either form | 100 levels (section 3) | `P: the message nests deeper than the limit of 100 levels at byte 4096` |
| how deep a default nests, each record in it filled | 100 levels | `P: the default nests deeper than the limit of 100 levels, each record in it filled` |
| the name of a declared type | 256 bytes | `the descriptor declares a type with a name of 257 bytes, and the limit is 256` |

- A type is open while a type inside it is compiled, or is written in the text: a record, an enum, a list, a `Map`, a
  union, a `T?` and the type at the end are each one, and a type over a carrier is one more where the library first meets
  it. A case's fields are not one of their own.
- A default that holds a record is filled with the defaults of the fields it leaves out, so a default of two bytes,
  `{}`, can be large, and one that fills the next can double with each. A default's size is the length of its text, one
  for each field of each record in it, and the size of each default that fills a field of those records.

Only max schema text can be set. The others are far past any model: of the 658 schemas in godev on 2026-12-31 the
longest text is 4,837 bytes, the deepest has 13 types open, and the longest name is 32 bytes.

Not settled:

1. (Settled: a union's members are numbered by name, section 2.)
2. What rules an `Over` states (a range, a length, a scale), and whether the rules are in the descriptor.
3. (Settled: how a reader comes to hold a writer's descriptor, section 11.)

## 9. A type of the program's own

Agreed, not built.

A model's type over a carrier (`opaque type JobUid = Str`) can be held in a program as a type of the program's
own. Two things say how:

- A *mapping*, given to a language's generator and not written in the model: this type of the model is that
  type of the language. A type with no mapping is held as the carrier's type.
- Two functions beside the language's type, over the carrier and not over bytes: one makes the type from the
  carrier and may answer an error, one makes the carrier from the type. A library reads and writes the carrier;
  generated code calls the two functions, and puts the path on an error.

| Language | The two functions |
|---|---|
| Go | `UIDFromWire(string) (UID, error)` and `UIDToWire(UID) string`, in the package of the type |
| Scala | one instance in the type's companion object |
| TypeScript | `uidFromWire` and `uidToWire`, exported from the type's module |

For a type of someone else's library, the mapping also names where the two functions are.

Every choice a reader makes on a carrier (section 7, point 6) holds for the type. A type whose JSON form is not
the carrier's JSON form is not made this way: such a type is the library's own, as `Timestamp`, `Date`, `Time`
and `Money` are.

## 10. A message written under another schema

A reader that holds the writer's descriptor and its own *transcodes* a msgpack message: rewrites the message
into the msgpack form of the reader's schema, which the reader then reads as usual. Every library does this: Go
`NewTranscoder` and `Transcode`, Scala `Transcoder(writer, reader).transcode`, Java and TypeScript
`new Transcoder(writer, reader).transcode`. The vectors are `vectors/resolve/`, and every library runs them.

A transcoder compares the two schemas once, and refuses a pair it cannot rewrite with an error that names the type
and the field. Two schemas of one hash are not compared: the message is read as it is.

| Writer | Reader | The reader reads |
|---|---|---|
| a field | a field of the same name, or one the field matches by an alias (section 12) | the field, transcoded |
| no field of the name | a field with a default | the default |
| no field of the name | a field that is nullable | null |
| no field of the name | a field with neither | refused, at the pair |
| a field | no field of the name | nothing: the field is passed over |
| two fields | one field both match | refused, at the pair (section 12) |
| a field | two fields it matches | refused, at the pair (section 12) |
| a nil for a field with a default | a field | the writer's default, transcoded |
| a type | the same type, or the type nullable | the value |
| a nullable type | the type, not nullable | refused, at the pair |
| a type | another type | refused, at the pair |
| an enum's case or a union's member | the case or member of the same name | the case or member, at the reader's index |
| an enum's case or a union's member | no case or member of the name | refused, at the message that holds the case or member |
| an enum's case with no fields | the case with fields | the case, each field given its default or null |
| an enum's case with fields | the case with no fields | the case: the fields are passed over |

A part of a message whose canonical text is the same in both schemas is copied as the bytes are. A type is not
widened (an `Int` read as a `Num`). A transcoder holds the writer's message to the max depth (section 3), and a
default it puts in the place of a nil is as deep as the nil was; the reader then holds the rewritten message to it, which
may nest deeper than the writer's. A record or an enum the model renames is still matched, through the field
that holds it; a union's member is matched by the name of the member's type, so a member whose type is renamed
is a member taken out and another put in.

Two schemas are refused, as a pair, where comparing them would cost much more than they are long. Each pair of types met
is compared apart from the others, so the cost can be the one schema's types times the other's:

- A plan of two schemas takes at most 64 steps for each byte of max schema text (section 11), 4,194,304 when nothing
  is set: `the two schemas take more than the limit of 4194304 steps to compare`. A step is a type compared or a byte of
  a name compared; a pair of types, and each field name, alias, case and member of the two, is 32.
- No more than 64 types are open at once (section 8), in the plan or in a type compared, with the error of section 8.

The writer's defaults that a transcoder puts in the place of nils come to at most 1,048,576 bytes in a message, and 16
more for each byte of the message: a nil is one byte, and a default may be as long as max schema text. Past that the
message is refused: `P: the writer's defaults are longer than the limit of 1049000 bytes in this message`.

How a reader comes to hold the writer's descriptor is section 11.

## 11. The marshal context and the schema registry

A program reads a message written under another schema only when it holds the writer's descriptor. A
*schema registry* keeps descriptors by schema hash beyond any one program, so a reader finds the descriptor of a
writer that is gone: a stored message, or a caller of another build. This section is the interface each library
gives a program; what is behind a registry (a table, an endpoint, a file) is the program's.

**The resolver** is what a program implements, with three operations:

    resolve(hashes)       -> the descriptor, in the JSON form, of each hash the registry holds
    register(descriptors) -> done
    seen(hashes)          -> done

A hash the registry does not hold is left out of resolve's answer: unknown is an answer, apart from a failure (the
registry could not answer). register takes descriptors only: the registry computes each one's hash itself, so no
writer can keep a descriptor under a hash the descriptor does not have. seen tells the registry the program wrote or
read messages under the hashes since it last said so, so the registry keeps the last time each hash was used: what
says an old schema can go.

**The marshal context** is made once in a process and shared by everything in the process that reads or writes
messages. The context holds the schemas the process knows, each compiled once, the transcoders between them, the
resolver, and the configuration. A library checks every descriptor against the hash it is wanted for, whether a
caller sent it or the resolver answered it, and refuses one that does not have that hash: neither needs trust.

The context looks for the schema of a hash in this order:

1. the schemas compiled into the program (a codec's descriptor);
2. the schemas the context resolved or was sent before;
3. the descriptor a caller sent with the call (section 5);
4. the resolver.

A schema the resolver answers is kept for the life of the process: the descriptor of a hash does not change. A
descriptor a caller sends is untrusted input and is kept in a cache of at most 4096 schemas and 8 MB (8,388,608 bytes), a
schema counted as the bytes of its descriptor and of its canonical text. The context also keeps each transcoder it
makes, one per pair of hashes, in a cache of at most 4096 and 8 MB, a transcoder counted as its two schemas and 32 bytes
for each part of its plan. Neither cache evicts: when one is
full, the context compiles the sent descriptor or makes the transcoder for the call at hand and does not keep it,
and what the cache holds stays for the life of the process. Every library has the two caps, Go `maxSentSchemas` and
`maxSentBytes`, Scala `MarshalContext.maxSentSchemas` and `maxSentBytes`, Java and TypeScript `MAX_SENT_SCHEMAS` and
`MAX_SENT_BYTES`. A resolver that fails, or passes the
context's timeout, is the same as one that answers unknown, and its failure is named in any refusal
that follows. A server that finds no schema of a caller's hash asks the caller for its descriptors, as it did
before there was a registry.

**Registering:** a program registers a schema the first time the program writes a message under the schema, once
per hash per process. A registry's own messages are not registered or resolved through the registry: a program
and the registry hold their codecs compiled in. So a resolver calls the registry by a path that does not call
*before a write* and does not look a hash up through the context: registering a registry's request would call
register again, and resolving a registry's response would call resolve again. A client that gives a program its
resolver has such a call path for the registry's endpoints and for nothing else.

**Seen:** the context notes the hash of each message the program writes and each writer's hash it reads, as a set,
and tells the resolver the set with seen, in the background: at once the first time, then at most once per *seen
every*. Nothing waits on it; the hashes of a report that fails are told with the next. A program that reads messages
by other means than the context notes their hashes itself. So the last use a registry keeps of a hash is late by at
most *seen every* for any running program.

**The configuration**, the program's choice:

| Setting | What it says | Default |
|---|---|---|
| wait for register | the first write under a schema waits until the registry confirms the schema, and fails when the registry cannot; otherwise the schema is registered in the background and the write goes on | do not wait |
| retry after | how long after a failed registration the next is tried: the first write that long or longer after the failure registers again, and the writes before it do not, so a registry that is down, or an environment with none, is not asked at every write | 1 minute |
| timeout | how long one call to the resolver may take | 5 seconds |
| seen every | how often the context tells the resolver the hashes the program wrote or read | 1 hour |
| max depth | how many levels deep a message may nest (sections 3 and 4): 1 to the library's own maximum (below). A value below or above is refused where it is set, so no setting passes the maximum | 256 |
| max schema text | how many bytes long a schema's canonical text may be, and the schema's defaults (section 8): 1 to 1,048,576. A value below or above is refused where it is set, so no setting passes the maximum | 65,536 |
| unknown schema | what reading does with a writer's hash nothing resolves: refuse the message with an error that names the hash, or answer the message's bytes and the hash undecoded, for a reader that stores or forwards what it reads | refuse |

*Max depth* is there because a reader calls itself for each level of a type that holds itself, and the sender chooses
how many. A program changes it on its marshal context. A message the context reads is held to the context's own; a
reader made with no context (a reader by itself, a codec's decode, in either form) is held to the shared context's. A
descriptor is held to 100 levels (section 8), whatever the setting, so a program that sets a low one still reads schemas.

The default is one number in every library, so a message of 256 levels or fewer is read by every receiver that sets
nothing lower. It is under half of the least that overflowed a stack of 512 KB, 576 levels in Java, and the deepest message
measured has 13 levels. The maximum is each library's own, from what its language's stack was measured to take (2026-12-31,
on Linux, each run a fresh process). A program that raises its max depth reads deeper messages, and its receivers read
them only when they raise theirs: a receiver whose maximum is lower cannot.

| | Maximum | Why |
|---|---|---|
| Go | 2,048 | No reader overflowed its stack at 32,768 levels, the deepest tried. What holds it down is memory: an error holds its place at each level, so refusing one message takes memory that grows with the square of the depth, some 9 MB at 2,048 levels by calculation |
| TypeScript | 1,500 | The least that overflowed: 1,936 levels in Node, 1,968 in Chromium, 3,584 in Firefox, 10,112 in WebKit |
| Scala | 1,000 | The least that overflowed: 1,712 levels on a thread's default stack, 768 on one of 512 KB. The number is Java's, as both run on the JVM |
| Java | 1,000 | The least that overflowed: 1,080 levels on a thread's default stack, 576 on one of 512 KB |

A program on the JVM that sets more than the default gives the threads that read messages the stack for it. On Apple
silicon a message of 256 levels overflows a stack of 512 KB in both libraries of the JVM; a thread's default there is 2 MB,
and a program there that gives its threads less than 1 MB sets a lower max depth.

*Max schema text* is there because the canonical text is made whole to be hashed, and a caller's descriptor chooses how
long. A schema the context compiles, its own, a caller's or the resolver's, is held to the context's setting; one
compiled with no context is held to the shared context's. The schema of the type `Descriptor` is held to the default,
whatever the setting.

| | Go | Scala | Java | TypeScript |
|---|---|---|---|---|
| max depth | `MarshalConfig.MaxDepth`, 0 for the default | `MarshalConfig.maxDepth` | `MarshalConfig.withMaxDepth` | `MarshalConfig.maxDepth` |
| its default | `DefaultMaxDepth` | `MarshalConfig.defaultMaxDepth` | `MarshalConfig.DEFAULT_MAX_DEPTH` | `DEFAULT_MAX_DEPTH` |
| its maximum | `MaxDepthLimit` | `MarshalConfig.maxDepthLimit` | `MarshalConfig.MAX_DEPTH_LIMIT` | `MAX_DEPTH_LIMIT` |
| max schema text | `MarshalConfig.MaxSchemaText`, 0 for the default | `MarshalConfig.maxSchemaText` | `MarshalConfig.withMaxSchemaText` | `MarshalConfig.maxSchemaText` |
| its default | `DefaultMaxSchemaText` | `MarshalConfig.defaultMaxSchemaText` | `MarshalConfig.DEFAULT_MAX_SCHEMA_TEXT` | `DEFAULT_MAX_SCHEMA_TEXT` |
| its maximum | `MaxSchemaTextLimit` | `MarshalConfig.maxSchemaTextLimit` | `MarshalConfig.MAX_SCHEMA_TEXT_LIMIT` | `MAX_SCHEMA_TEXT_LIMIT` |
| a value refused | `NewMarshalContext` and `Configure` panic | an `IllegalArgumentException` | an `IllegalArgumentException` | a `RangeError` |

**Each language:** the operations block, as the language blocks: Go takes a `context.Context`, and Scala and Java
block their thread (a virtual thread). TypeScript cannot block, and its resolver's operations answer a `Promise`.

| | Go | Scala | Java | TypeScript |
|---|---|---|---|---|
| the shared context | `encode.Marshal()` | `MarshalContext.shared` | `MarshalContext.SHARED` | `MarshalContext.shared` |
| the resolver | `encode.Resolver` | `a8.encode.Resolver` | `io.accur8.encode.Resolver` | `Resolver` |
| before a write | `encode.Writing(ctx, m, codec)` | `m.writing(codec)` | `m.writing(codec)` | `await m.writing(codec)` |
| a message under a hash | `encode.DecodeFrom(ctx, m, codec, hash, bytes)` | `m.decodeFrom(codec, hash, bytes)` | `m.decodeFrom(codec, hash, bytes)` | `await m.decodeFrom(codec, hash, bytes)` |
| a hash read by other means | `m.Seen(hash)` | `m.seen(hash)` | `m.seen(hash)` | `m.seen(hash)` |

## 12. A field's aliases

A field may name the names the field had before a rename, its *aliases*. A field's *names* are its name and its
aliases, each without regard to letter case.

**In the model.** An alias is declared beside the record, per field, as an instance of `Wire` on the field:

    record StartJobRequest { jobUid: Str, reason: Str }
    instance Wire[StartJobRequest.jobUid] { aliases = ["job_uid"] }

A field of an enum's case takes aliases the same way, on the field of the case:

    enum Outcome { Ok, Failed(reason: Str, code: Int) }
    instance Wire[Outcome.Failed.code] { aliases = ["status"] }

**In the descriptor.** `Field.aliases` (section 8), the aliases as the model writes them.

**Not in the hash.** An alias is not in the canonical text. A renamed field is a new name in the text, so the
type has a new hash; the alias is what lets a reader read a message written under the old one. A field given an
alias and not renamed keeps its hash.

**A descriptor that is refused.** In one record or one case's fields, no two of the fields' names are one name: an
alias that is the name of another field, an alias of another field, the field's own name, or the field's other
alias is refused. So is an empty alias and the alias `case`. The errors, where `R` is the record (`Enum.case` for
a case's fields) and `f` the field:

    R: the field f's alias "a" is already a name of a field of R, or is empty
    R: case is not a field's alias

**Transcoding** (section 10). A writer's field and a reader's field *match* when one of the names of the one is
one of the names of the other. So a reader whose field carries the alias reads an older writer, and an older
reader reads a writer whose field carries the alias: the transcoder holds both descriptors. The pair is refused
when a field matches two fields of the other side, which no rename makes. The reader's fields are taken in the
order of the reader's canonical text, and the first problem met is the error. `x` and `y` are the names as each
schema writes them: the first two of the matched fields in the order of the writer's text, and for the second
error, the reader's field that matched first and `f`'s other match:

    R: the reader's f matches two of the writer's fields, x and y
    R: the writer's f matches two of the reader's fields, x and y

**The JSON form** (section 4). A member is the field when the member's name is one of the field's names. A
writer writes the field's name only.

An enum's case and a union's member have no aliases: a case renamed, or a member whose type is renamed, is one
taken out and another put in.

## 13. Decode options

Not built, apart from the two below.

A reader is given options that say what to do where a value is narrowed (section 7, point 6): a `Timestamp` or a
`Duration` finer than a millisecond, cut or refused or rounded; a `Num` with digits the type it is read into does
not hold, refused or rounded or cut. Until they are built every library does what point 6 names as the default.

Two reader options are built in every library: a JSON reader that reads past a member the record does not have
(section 4), and the context's *unknown schema* setting (section 11).
