// The benchmark's message as protobuf-es holds one: orderpb/order_pb.ts is protoc-gen-es's output for
// ../../bench/orderpb/order.proto, the message of the Go and the Scala benchmarks. protobuf-es holds an int64 as
// a bigint, and the proto is used as the other two benchmarks have it.
//
//   protoc --plugin=protoc-gen-es=node_modules/.bin/protoc-gen-es --es_out=bench/orderpb \
//     --es_opt=target=ts,import_extension=js -I ../bench/orderpb ../bench/orderpb/order.proto

import { create } from "@bufbuild/protobuf";
import { LineSchema, OrderSchema, type Order as OrderPb } from "./orderpb/order_pb.js";
import type { Order } from "./order.js";

export function protoOrder(order: Order): OrderPb {
  return create(OrderSchema, {
    id: order.id,
    customer: order.customer,
    placedMillis: BigInt(order.placed.getTime()),
    priority: BigInt(order.priority),
    rush: order.rush,
    status: order.status,
    ...(order.note === null ? {} : { note: order.note }),
    lines: order.lines.map((l) => create(LineSchema, { sku: l.sku, qty: BigInt(l.qty), priceCents: BigInt(l.priceCents) })),
    tags: Object.fromEntries(Array.from(order.tags, ([k, v]) => [k, BigInt(v)])),
  });
}
