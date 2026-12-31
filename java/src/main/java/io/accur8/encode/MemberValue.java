package io.accur8.encode;

/** A union's member, in a value a Schema reads or writes (Values): the member's index in the msgpack form, and the value. */
public record MemberValue(int index, Object value) {}
