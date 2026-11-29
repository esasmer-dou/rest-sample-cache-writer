# Opt-In Direct Metadata Snapshot

For the separate flat JDBC row/native encode+append example, see [Fused Flat Snapshot](fused-flat-snapshot.md).

[English](direct-snapshot-example.md) | [Türkçe](direct-snapshot-example.tr.md)

This separate startup demonstrates the existing generated direct JSON writer feeding a
native-owned snapshot batch. It publishes only the existing `meta` projection. It does not
replace the ordinary application or convert customer detail/index writers.

`CustomerJsonWriter` inherits a heap-backed `Utf8JsonWriter`, not a direct producer. Reusing
that encoder would still create the JSON `byte[]`. Instead, this example declares the small
`CustomerMetadataSnapshot` record and uses its generated
`CustomerMetadataSnapshotDirectJsonWriter.INSTANCE` with `snapshot.putMetaDirect`.

## Explicit Selection

The default application and heap encoder remain unchanged. The default property is
`sample.writer.direct-meta.enabled=false`. The example's sources, tests, startup and extra
`rust-java-rest` writer dependency are included only by the `direct-snapshot-example` Maven
profile. This dependency supplies the direct writer API; no REST or Dubbo server is started.
Do not combine the example and `glowroot` startup profiles.

Build and run on the remote JDK 21/Maven host with aligned dependencies from this checkout:

```bash
cd /work/current/rest-sample-cache-writer
mvn -Pdirect-snapshot-example -DskipTests clean package
mvn -Pdirect-snapshot-example \
  -Dsample.writer.direct-meta.enabled=true \
  -Dsample.writer.projections=meta \
  -Dsample.writer.namespace=crm.customer.direct-example \
  -Dsample.writer.lock-name=crm.customer.direct-example.refresh \
  -Dsample.writer.run-once=true \
  exec:java
```

The existing classpath properties supply PostgreSQL and Redis settings. For isolated remote
services, add `-Dreactor.config.file=/work/direct-example.properties`; that file overrides the
base resource. Configure credentials, ports, schema initialization and existing timeouts
there. Do not run against production data or publish concurrently with a different writer
using the same namespace. Per-projection namespace/lock overrides must also point to the
isolated example namespace if present in your external configuration.

Require `reactor.cache.redis.snapshot-batch-enabled=true` and standalone or Sentinel Redis.
Cluster, a missing explicit opt-in, and a projection set other than `meta` are rejected.
Use the matching native binary containing direct snapshot append support; an older binary
fails rather than silently using heap encoding. For an unpackaged remote build, add
`-Drust.lib.path=/work/native/librust_hyper.so` to the Maven invocation. This is the cache/REST
library, not `librust_dubbo.so`. K-001 remains JNI; Redis ABI 6 and REST ABI 29 are unchanged.

## Preserved Contract And Bounds

- Each refresh invokes the existing single `projectionMetadata()` SQL query with unchanged
  arguments. Data selection, counts, timestamp and business mapping remain Java-owned.
- JSON field order, values, UTF-8, escaping and lookup order match `CustomerJsonWriter.meta`.
  The adapter preserves its empty-string handling for null list entries and `?` replacement
  for unpaired UTF-16 surrogates. It does not redefine the JSON contract.
- The existing projection materializer retains namespace/key layout, fenced publication,
  lease handling, configured TTL, scheduler, timeouts and refresh outcome/error reporting.
  No extra executor, retry loop or Redis call is introduced by the sample.
- One direct scratch buffer is fixed at **64 KiB per example instance** and reused under
  synchronized refresh. This is an explicit example limit, not a new global setting.
  The metadata DTO and its small lists still exist in Java; only the complete JSON `byte[]`
  is avoided on this production path. This is not a migration of customer row graphs.
- The producer is not replayed. Oversize output, callback failure or append failure aborts
  that snapshot without growing the buffer or falling back to heap JSON. The failed version
  is not published; the previous pointer is not replaced. Unpublished version keys retain
  the existing expiry behavior. A later scheduled refresh is a new refresh, not write replay.

This is a functional opt-in example. No throughput, latency, allocation or memory improvement
has been measured or claimed. Keep the legacy startup when the bounded example is unsuitable.

## Focused Remote Tests

Golden and configuration tests need no database, Redis or native execution. Run without an
external configuration override or runtime opt-in flags:

```bash
mvn -Pdirect-snapshot-example \
  -Dtest=CustomerMetadataSnapshotGoldenTest,DirectMetadataSnapshotConfigurationTest,CustomerJsonWriterTest \
  test
```

The new tests cover a literal golden, legacy byte equivalence, field/list order, integer
extremes, UTF-8, all control escapes, null/malformed strings, scratch reuse and required-size
overflow reporting. Configuration tests cover default-off and rejected unsafe selections.

Optional real PostgreSQL/Redis publication test; use isolated, seeded services and the native
library above. The DB must remain stable while the test compares direct and legacy output:

```bash
mvn -Pdirect-snapshot-example \
  -Dreactor.config.file=/work/direct-example.properties \
  -Drust.lib.path=/work/native/librust_hyper.so \
  -Dsample.writer.jdbc.integration=true \
  -Dtest=DirectMetadataSnapshotLiveTest test
```

This checks real repository data, exact stored bytes, pointer/version, key TTLs and lease
release. It does not provide a performance gate. These commands are remote-only handoff
instructions; no local runtime test is required by this change.
