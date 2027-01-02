// Accur8 Encode, the TypeScript library: typed messages in msgpack and JSON (../spec/README.md is the spec).

export { EncodeError, Json, Money, Num, MAX_DURATION_MILLIS, MAX_SCALE, MAX_TIMESTAMP_MILLIS, MIN_TIMESTAMP_MILLIS, PlainDate, PlainTime, at, base64, durationText, isCurrency, isJson, isNum, parseDuration, parseTimestamp, timestampText, unbase64 } from "./prims.js";
export { DEFAULT_MAX_DEPTH, MAX_DEPTH_LIMIT } from "./depth.js";
export { DEFAULT_MAX_SCHEMA_TEXT, MAX_SCHEMA_TEXT_LIMIT } from "./schema_limits.js";
export { Reader, Writer, noCase } from "./msgpack.js";
export { JsonReader, JsonWriter, jsonString, member } from "./json.js";
export { Codec, Endpoint, compileDescriptorJson, jsonMissing, jsonNoValue, jsonTwice, noCaseSet, notACase, readJsonList, readJsonMap, readList, readMap, writeJsonList, writeJsonMap, writeList, writeMap } from "./codec.js";
export type { CodecParts } from "./codec.js";
export { Schema, compile, typeWords } from "./descriptor.js";
export type { Case, Declared, Descriptor, Field, Scalar, Shape, Type } from "./descriptor.js";
export { CaseValue, Entries, MemberValue, Millis, Rec } from "./values.js";
export type { Value } from "./values.js";
export { descriptorJson, descriptorMsgpack, descriptorOfDescriptor, descriptorSchema, readDescriptor, readDescriptorJson } from "./descriptor_message.js";
export { DEFAULT_REGISTER_RETRY_MILLIS, DEFAULT_REGISTRY_TIMEOUT_MILLIS, DEFAULT_SEEN_EVERY_MILLIS, MAX_SENT_SCHEMAS, MarshalContext, UnknownSchemaError } from "./marshal.js";
export type { Decoded, MarshalConfig, Resolver } from "./marshal.js";
export { Transcoder } from "./transcode.js";
