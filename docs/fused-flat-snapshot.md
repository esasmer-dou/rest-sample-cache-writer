# Opt-In Fused Flat Snapshot

[English](fused-flat-snapshot.md) | [Türkçe](fused-flat-snapshot.tr.md)

K-001: JNI. This small example uses the existing `direct-snapshot-example` Maven profile
and starts `FusedFlatSnapshotExample` explicitly. It does not start an HTTP server or change
the default writer, nested segment projection, or customer reader's JSON contract.

## Select Explicitly

On the remote JDK 21 host, with aligned current REST/cache artifacts and the matching native
library, build with `mvn -Pdirect-snapshot-example -DskipTests package`, then run:

```bash
mvn -Pdirect-snapshot-example \
  -Dexec.mainClass=com.reactor.sample.cache.writer.example.FusedFlatSnapshotExample \
  -Dsample.writer.fused-flat.enabled=true -Dsample.writer.projections=flat \
  -Dsample.writer.namespace=crm.customer.flat-plan-example \
  -Dsample.writer.lock-name=crm.customer.flat-plan-example.refresh \
  -Dsample.writer.run-once=true -Dreactor.config.file=/work/flat-example.properties \
  -Drust.lib.path=/work/native/librust_hyper.so exec:java
```

The external configuration supplies dedicated PostgreSQL/Redis addresses, credentials and
existing timeouts. Do not use production services. Remove any `sample.writer.flat.namespace`
override: the namespace must resolve to `*.flat-plan-example.flat`. The flag defaults to
false. Owned snapshot batches and standalone/Sentinel topology are required. Missing JSON
plan v1 or independent owned plan-append capability v1 fails startup; REST 29/Redis 6 do not
change. Existing binaries without the additive export keep all default paths available.

## One Row, One Append

The example uses `forEachRawSegmentStreaming`: at most 64 groups and 1..1000 rows per group.
It starts one SELECT directly through a bounded JDBC cursor, without the small-result probe.
This avoids reading and discarding the first 65 rows before reading a larger snapshot again.
One SELECT does not mean one network round trip: cursor fetches and transaction cleanup still
run. Consume each scoped group once inside its callback; do not retain/advance/close the
borrowed JDBC row. The flat record contains only `id`, `customerNo`, `fullName`, `segment`,
and `status` in that order. Strings preserve SQL null; id must be non-null. It is deliberately
not the nested business DTO, and must not be substituted for the normal customer projection.

The raw query selects only those five columns; it does not fetch email or timestamps.
The mapped customer query is unchanged. Each group supplies its segment value once;
the row encoder reads only the remaining fields. Filters, ordering and row limits stay the same.
Fetch size is at most 256 rows. The read transaction is rolled back and the connection is
restored/returned on success, cancellation or failure. A failed callback is never replayed.

As of the 2026-11-08 default change, both `forEachSegment` and `forEachRawSegment`
start a bounded cursor without a probe. `forEachRawSegmentStreaming` delegates to
the raw method. The mapped path keeps only the current group in a Java list;
the raw path consumes borrowed rows directly. No thread, pool or property is added.
Status reads and the library's explicit `GroupQuery.bounded` plan are unchanged.
This query default does not enable the flat encoder or change nested JSON.
It is not a universal latency or RSS improvement; measure your workload.

An immutable plan is registered once at startup. Each row's Java values populate one bounded
UTF-16 packet. `withPacket(producer, consumer)` avoids the `Packed` owner and its monitors
for this synchronous append. It closes `Values` before lending an exact-length, read-only
direct view to the consumer, holds the lease throughout the callback and returns it on
every exit. Neither callback argument may escape or be used asynchronously. Reentrant
calls borrow separate packets within the same global cap. There is no callback replay.
The existing `pack`/`Packed` API and default writer are unchanged; no performance gain is claimed.

The row adapter reuses one four-element `String[]` per refresh. It sends adjacent
string fields with `Values.putStrings(strings)`, then clears the array in its
existing `finally` block. The current native capability needs one JNI string
packing call per row instead of four. Older compatible native libraries keep the
individual string path. No array is retained by Rust, and no extra per-row array,
thread or pool is added. This change alone does not establish a memory gain.

One refresh reuses a single thread-owned row adapter. It reads each JDBC row synchronously,
appends its packet and clears the row values in `finally`, including when a getter or native
append fails. It does not retain the `ResultSet` or packet arguments. A callback used late,
twice or from another thread is rejected. The per-append scope guard remains separate so a
retained callback cannot accidentally write into a later row. This reduces callback setup;
it does not remove all per-row allocation or establish a memory improvement by itself.

`snapshot.putByIdPlan(id, producer)` requires exactly one packet append on the callback's
thread. Rust validates/sizes and encodes the packet into an owned JSON buffer, then moves
that buffer into the existing snapshot batch in **one JNI append call**. No Java JSON buffer
or JSON `byte[]` is produced on this path. For owned JSON up to 256 bytes, Rust validates
and encodes once into bounded stack scratch, then copies the result into one owned buffer.
For larger JSON, it validates/counts first and encodes into a buffer reserved for that size.
Neither path replays the JDBC/Java callback. The batch charges actual retained buffer
capacity, not only JSON length. Existing bounded flush, TTL, fenced publication and ambiguous-write
no-replay rules remain in force. A caught callback/native error still prevents publication;
there is no heap fallback. Previously flushed unpublished keys expire normally.

Plans support only flat integer/long/boolean/string/null fields: 32 plans, 16 fields, 128 UTF-8
bytes per field name, 16 KiB per packet and 32 global in-flight leases. Nested values, lists,
floating point and decimals remain on the generated Java writer. Malformed Unicode is
rejected. Batch storage remains bounded to 1 MiB including keys/framing/retained capacity.
Driver strings, packet wrappers/read-only views and native owned allocations remain; this
is not allocation-free, zero-copy from JDBC, or a demonstrated RSS/RPS/p99 improvement.

## Focused Verification

`NativeJsonPlanTest` covers packet lifetime/reentry/concurrent close. `PlanSnapshotWriteLiveTest`
covers native JSON parity, bounds/poison, callback scope, byte-bound flushing, interrupted
publication and lease loss. `FusedFlatSnapshotConfigurationTest` covers explicit startup;
`FusedFlatSnapshotLiveTest` compares actual seeded PostgreSQL rows with the existing Java
JSON writer's flat output and checks publication. Runtime tests are EmaTech-only, serial,
using a fresh native artifact and isolated services. The current handoff records actual
compile/runtime results separately; test source presence is not a PASS claim.

The 2026-11-02 EmaTech functional run passed 18 unit and 17 native/live tests, with no
skips, against matching full v16 and dedicated fresh Redis/PostgreSQL fixtures. This includes
caught pre-JNI/native validation errors and producer failure after a successful append:
publication stays poisoned, the previous pointer is preserved and callbacks are not replayed.
This is functional evidence only, not a performance or broad memory acceptance result.

A separate follow-up on 2026-11-02 passed 25 writer tests on OpenJ9 21 with the matching
full v19 native library and isolated PostgreSQL/Redis. It checked the five-column raw query,
the unchanged mapped query, segment grouping, JSON parity and publication safety after the
SQL/getter/string changes. This follow-up is not a new throughput or peak-memory acceptance.

The 2026-11-07 adapter follow-up passed 13 focused unit and 4 real PostgreSQL/Redis tests on
OpenJ9 21, without skips. These cover row ownership, failure cleanup, cancellation and the
unchanged JSON/publication contract. The separate current three-pair A/B kept throughput
and p99 within their limits, but one pair exceeded the peak-RSS allowance. The example stays
opt-in; it is not a proven RSS reduction or a replacement for the default writer.

The 2026-11-08 cursor follow-up passed 99 focused tests on EmaTech. It checked
empty and populated results, Turkish text, one SELECT, bounds and cleanup after
callback failure. The default-settings test was rerun without the external opt-in
overlay; the original harness failure is retained in the evidence.

The three-pair writer comparison removed the repeated query and reduced average
RSS in this workload. One pair exceeded the p99 allowance by reporting a 19.51%
increase against the allowed 10%. The project owner subsequently selected the
no-probe cursor as the sample's segment-read default. This does not turn that
performance result into a pass. The flat encoder remains an explicit example with
a separate JSON contract. The earlier comparison is not a new benchmark of the
normal nested writer.

The subsequent default-change check passed 112 focused tests on EmaTech OpenJ9 21,
with no failures or skips. It covered both default segment query paths and actual
PostgreSQL-to-Redis publication through the normal materializer, without enabling
the direct-segment or flat options. Nested JSON matched the independent query/writer
output byte for byte. Bounds, failed-publication safety and connection cleanup stayed
intact. This was a correctness check, not a new performance comparison.
