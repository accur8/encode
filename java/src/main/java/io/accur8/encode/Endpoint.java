package io.accur8.encode;

/**
 * An endpoint a model declares: the endpoint's name on the wire (service.v1.Method), its request and its response.
 * Generated code states one for each {@code instance name: Endpoint[Request, Response] {}}.
 */
public record Endpoint<Q, A>(String name, Codec<Q> request, Codec<A> response) {}
