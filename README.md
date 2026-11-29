# rest-sample-cache-writer

## Version 0.8.3

Sample `0.8.3` uses REST/platform `4.9.0`, cache `0.9.2` and model `0.5.3`.
Java business code and native ABIs are unchanged. Upgrade the aligned dependencies together.
[Upgrade and usage notes](docs/RELEASE_NOTES_v0.8.3.md).

[English](README.md) | [Türkçe](README.tr.md)

Read customer data from PostgreSQL and publish it to Redis. Run once or set a separate refresh interval for each data group.

Use [Quick Start](#quick-start) to run this sample on its own.

To run all four samples with PostgreSQL and Redis, follow the [shared Compose setup](https://github.com/esasmer-dou/rest-sample-cache-reader/blob/master/README.md#compose).

## Start With 0.8.3

### Optional Flat JSON Writer

[Usage guide](docs/functional-operations.md) · [Release notes](docs/RELEASE_NOTES_v0.8.3.md)

This separate example does not replace the normal nested customer projections.
Use the normal writer for nested objects, collections or decimal values. The
guide includes the build profile, run command and ownership rules. Fewer Java
construction sites do not by themselves guarantee lower RSS or better p99.

Feature, run and error map: [Usage examples](docs/functional-operations.md).

A small scheduled application that reads PostgreSQL and publishes ready JSON snapshots to Redis.

- Java owns SQL, business mapping, and scheduling decisions.
- Rust owns Redis I/O through `java-rust-cache`.
- The process does not expose a REST API.
- The process does not use Dubbo.
- Each projection has its own schedule, TTL, and distributed lock.

Current versions: `rust-java-platform-parent:4.9.0`, `java-rust-cache:0.9.2`, `rust-sample-model:0.5.3`.

## Read This First

Choose this sample when one scheduled process owns PostgreSQL-to-Redis materialization. Do not add a
REST server or a Redis read plane to this process unless it has a separate measured responsibility.

| Goal | Go to |
| --- | --- |
| Run PostgreSQL, Redis, and one publish | [Quick Start](#quick-start) |
| Understand TTL, refresh, and lock safety | [Schedule, TTL, and Lock](#schedule-ttl-and-lock) |
| Choose standalone, Sentinel, or Cluster | [Redis Topology](#redis-topology) |
| Run more than one replica | [Multiple Replicas](#multiple-replicas) |
| Understand the agent boundary | [Glowroot Agent Use](#glowroot-agent-use) |

The POM uses `rust-java-platform-parent` and one `rust-java-starter-cache-writer` dependency. This
starter intentionally does not pull the REST runtime into the scheduled writer process. Code
generators stay on the compiler path and are not packaged as production classes.

The separate, default-off [direct metadata snapshot example](docs/direct-snapshot-example.md)
adds the direct writer dependency only through its own Maven profile. The normal heap startup
is unchanged; this example makes no performance claim.

## Current Checkout

This update aligns the platform with REST `4.9.0` and optional agent `0.7.1`.
Use the native file packaged with the dependency you selected. Do not mix older SO/DLL files.
Business code, URLs and configuration keys stay the same. Telemetry remains disabled by default.
The HTTP micro memory gate does not guarantee the same overhead for a database job or a richer profile.

Version `0.8.3` uses platform parent `4.9.0`. Rebuild the application with the aligned
dependencies. See [release notes](docs/RELEASE_NOTES_v0.8.3.md). Runtime settings and URLs are unchanged.

- The managed writer launcher creates and closes the PostgreSQL resource in one lifecycle.
- Generated projection registry wiring replaces repeated projection lookup code.
- SQL queries and JSON business mapping remain explicit Java code.
- Projection names, refresh intervals, TTL rules, locks, and Redis keys are unchanged.
- The cache writer verifies Redis ABI `6` and its packaged SHA-256. It does not start a REST runtime.

## Declarative Flow

| You write | Generated or managed for you | Not created in this process |
| --- | --- | --- |
| SQL and batch repository | Repository lifecycle and shutdown order | REST server |
| Projection materializer | Projection registry and schedules | Redis read pool |
| JSON business shape | Bounded publish pipeline | Dubbo runtime |
| Per-projection interval, TTL, and lock | Scheduler and fenced lock ownership | Duplicate schedule wiring |

The framework removes lifecycle and registry boilerplate. SQL, data selection, and JSON business
shape remain explicit Java code so the cache contract stays reviewable.

## Start Here

Use this sample when REST pods should read prepared data instead of querying PostgreSQL on every request.

A projection is a cache view prepared for one endpoint group, such as customer detail or campaign candidates.

```text
PostgreSQL -> this writer -> Redis -> cache reader -> HTTP client
```

```mermaid
flowchart LR
    DB["PostgreSQL"] --> R["Java repository"]
    R --> M["Projection materializer"]
    M -->|"fenced native publish"| C["Redis"]
    C --> API["Cache reader REST API"]
```

## Quick Start

### 1. Start PostgreSQL and Redis

Run from PowerShell:

```powershell
docker rm -f rs-cache-postgres-test rs-cache-redis-test 2>$null

docker run -d --name rs-cache-postgres-test `
  -e POSTGRES_DB=reactor_sample `
  -e POSTGRES_USER=reactor `
  -e POSTGRES_PASSWORD=reactor `
  -p 15432:5432 postgres:15.7-alpine

docker run -d --name rs-cache-redis-test `
  -p 16379:6379 redis:8.2.1-alpine3.22
```

### 2. Publish one snapshot

Run from this repository:

```powershell
$env:GITHUB_PACKAGES_TOKEN="YOUR_TOKEN_WITH_READ_PACKAGES"

mvn -q `
  "-Dsample.writer.run-once=true" `
  "-Dsample.writer.initial-delay-ms=0" `
  "-Dsample.db.jdbc-url=jdbc:postgresql://127.0.0.1:15432/reactor_sample" `
  "-Dsample.db.username=reactor" `
  "-Dsample.db.password=reactor" `
  "-Dreactor.cache.redis.host=127.0.0.1" `
  "-Dreactor.cache.redis.port=16379" `
  clean compile exec:java
```

Expected log:

```text
cache refresh published projection=detail version=<version> keys=<count>
```

### 3. Read the data

Start [`rest-sample-cache-reader`](https://github.com/esasmer-dou/rest-sample-cache-reader). The reader uses the same Redis instance.

## What Is Published

| Projection | Default namespace | Typical use |
|---|---|---|
| `detail` | `crm.customer.detail` | Customer profile |
| `segment` | `crm.customer.segment` | Customers in a segment |
| `status` | `crm.customer.status` | Active or passive customer list |
| `campaign` | `crm.customer.campaign` | Campaign candidates |
| `meta` | `crm.customer.meta` | Snapshot status and version |

Activate only the projections you need:

```properties
sample.writer.projections=detail,segment,status,campaign,meta
```

For example, a campaign-only process can use:

```properties
sample.writer.projections=campaign,meta
```

## Optional Direct Segment Publication

The current checkout can write the `segment` projection directly from JDBC rows.
The existing heap writer stays the default; other projections are unchanged.
Keep the Quick Start DB/Redis settings and add
`"-Dsample.writer.direct-segment.enabled=true"` to the Maven startup command,
or set these properties in your startup overlay:

```properties
sample.writer.direct-segment.enabled=true
reactor.cache.redis.snapshot-batch-enabled=true
```

Restart to change this choice. It requires standalone Redis or Sentinel and a
matching JNI library with owned snapshot batching and direct append support.
Missing support fails startup; it does not silently select the heap path.
This is the normal segment materializer, not the separate metadata example.

- Each scoped group is consumed fully, once, on its callback thread. Do not retain
  the group or its borrowed `ResultSet`, or advance/close that result set yourself.
- Limits are 64 groups, 1..1000 rows per group (`sample.writer.segment-index-limit`,
  default 100), and 1 MiB encoded JSON per group. One startup-owned direct buffer
  is reused; overlapping direct segment refreshes are rejected, not queued.
- Java encodes the JSON. The owned batch copies its encoded range through JNI
  before the callback returns, so the next group can safely reuse the buffer.
  This is not a Rust JSON encoder or a zero-copy append.
- After consuming rows, do not retry the callback, rerun SQL or switch to the heap
  writer on failure/overflow. Pre-publication interruption aborts publication and
  preserves the interrupt flag. A network commit already in progress can still
  have an ambiguous outcome; it is not automatically replayed.

The direct query reads only `id`, `customer_no`, `full_name`, `segment` and
`status`. Filtering, ordering and row limits stay the same. The encoder reuses
the group's segment value instead of reading it again for each customer.
JSON shape, TTL and fencing remain unchanged. Functional tests do not prove
lower memory use or faster refreshes; measure those separately.

## Schedule, TTL, and Lock

Released sample `0.8.0` enables `reactor.cache.redis.snapshot-batch-enabled=true`
with cache `0.9.0`. The library's own default is still off. On standalone Redis and
Sentinel, a matching native library completes a small refresh in two Redis write
calls: acquire the lease and fencing token, then write the
last batch, publish its version and release the lease. Cluster keeps the existing
slot-aware path. Older native libraries keep the existing path as well.
Keys, TTL, owner checks and fencing are preserved. Larger snapshots still flush
bounded batches; a tail above 1 MiB uses the ordinary batch writer. The final
publish verifies the remote lock owner, not just a local flag. Ambiguous network
failures are not silently replayed. No extra worker or retained payload pool is added.

To use the legacy publication path, set `REACTOR_CACHE_REDIS_SNAPSHOT_BATCH_ENABLED=false`.
The SQL reads and published JSON stay the same. The difference is five Redis write
calls instead of two for a small refresh. Measure the end-to-end job duration in
your deployment; fewer calls do not guarantee a specific p99.

The matching native library uses `EVALSHA` for these two fixed scripts. This caches
the Lua program in Redis, not customer data or SQL results. A missing script
uses `EVAL` once; subsequent calls send its digest. Explicit denial of the
`EVALSHA` command also keeps the existing `EVAL` path. Timeouts and Lua runtime
errors are not replayed. `snapshot_script_cache_misses` and
`snapshot_script_acl_fallbacks` in cache metrics show these fallback cases.
Wire bytes include the additional cold-cache commands; `write_calls` counts
the two logical write operations, not individual script-cache retries.

Segment and status refreshes use one bounded cursor SELECT per projection,
for both small and large results. There is no preliminary query or replay.
The query limits the group count and the number of customers in each group.
Only the current group is mapped into Java objects. This avoids one extra query per segment
or status. Detail refreshes still use ID-based pages. They read at most one extra
row to check whether another page exists. With 128 customers and
`sample.writer.page-size=64`, two SELECTs replace the previous three. The extra
row is not passed to the callback; it is read again on the next page. Each
callback still receives at most 64 rows, after the JDBC connection is released.
This trades at most one extra row mapping per page for removing the final empty
query. Very small pages therefore have a higher relative mapping cost. It is not
a zero-allocation pagination path. Pages do not share a database transaction;
rows inserted during a refresh can be picked up by the next refresh.
JSON shapes, TTL, replica locks and atomic snapshot publication are unchanged.

Campaign and metadata reads start inside the snapshot callback. If the worker
is already interrupted, the refresh stops before querying the database. The
previously published snapshot remains available. Cancellation is not retried.

The `meta` projection reads counts, segment names and status names in one SQL
statement. These values share the same database snapshot. The limits remain 64
segment names and 32 status names. Blank names are removed after those limits,
as before. JDBC arrays and the connection are released after the read. No extra
pool, thread, cache or property is needed. Redis leases and fencing remain in
place: this reduces database round trips, not consistency checks.

Every projection is independent.

```properties
sample.writer.campaign.interval-ms=30000
sample.writer.campaign.cache-ttl-ms=120000
sample.writer.campaign.lock-name=crm.customer.campaign.refresh
sample.writer.campaign.lock-ttl-ms=120000
```

This means:

1. With default fixed-delay scheduling, the next campaign attempt starts 30 seconds after completion.
2. The published Redis data has a 120-second TTL; this is not a reader freshness limit.
3. A 120-second Redis lease protects publication, with owner/fencing checks against stale writers.
4. Another replica may refresh a different projection at the same time.

Keep cache TTL longer than the interval, expected build/outage time and safety margin.
Only a TTL at or below the interval is raised to interval plus
`sample.writer.cache-ttl-safety-margin-ms` and logged; that minimum is not an outage guarantee.
Lock TTL is separate: it is not a job timeout. Size it for the complete refresh and
network margin; expired work can still compute, but cannot publish under a stale lease.

## Redis Topology

| Environment | Set |
|---|---|
| Local Redis | `reactor.cache.redis.topology=standalone` |
| Redis Sentinel | `reactor.cache.redis.topology=sentinel` plus Sentinel nodes and master name |
| Redis Cluster | `reactor.cache.redis.topology=cluster` plus cluster nodes |

The writer is intentionally write-only:

```properties
reactor.cache.redis.access-mode=write-only
```

## Small Linux/OpenJ9 Pods

You can test `-XX:-TransparentHugePage` as an optional Linux/OpenJ9 setting. It is
not enabled by default in this sample image. With it, OpenJ9 no longer asks Linux
to promote its allocations to huge pages. This can reduce resident memory without
reducing the heap limit or disabling JIT. It is not a heap cap and does not change
the node's global settings. Native allocations can still use huge pages.

Do not copy a consumer's memory setting to the writer without testing it.
The writer has a different compilation and refresh workload. This option can
also increase peak RSS; keep it only if repeated refresh tests show a benefit.

Overriding `JAVA_TOOL_OPTIONS` replaces the image's entire value. For the existing
small-pod image, keep these options together:

```yaml
env:
  - name: JAVA_TOOL_OPTIONS
    value: >-
      -Xms24m -Xmx96m -Xss192k -Xgc:threads=1
      -XX:ActiveProcessorCount=1 -Xtune:virtualized -XX:-TransparentHugePage
```

This recipe is for OpenJ9. Scheduler threads, refresh intervals, Redis batches,
TTL and Hikari limits are unchanged. Compare refresh duration and RSS over the
same number of successful refreshes. Lower RSS is not a gain if publishing slows
down or misses its interval.

### OpenJ9 Startup Compilation Peak

If a fresh writer pod briefly uses much more memory before its first refresh,
check the JIT log before reducing the heap. OpenJ9 can compile the JDK's large,
generated `SystemModules` module descriptor method during startup. Compiler
scratch memory is separate from the Java heap and the native packet pool.

For this specific cause, test the following optional setting. It excludes only
that generated JDK method from compilation. JIT stays enabled for application
code. It is independent of the huge-page setting above and is not an image
default. Use the same OpenJ9 build for your comparison.

```yaml
env:
  - name: JAVA_TOOL_OPTIONS
    value: >-
      -Xms24m -Xmx96m -Xss192k -Xgc:threads=1
      -XX:ActiveProcessorCount=1 -Xtune:virtualized
      -Xjit:exclude={jdk/internal/module/SystemModules*.moduleDescriptors*}
```

This replaces the full `JAVA_TOOL_OPTIONS` value. Keep any other JVM options
required by your deployment. Compare cold startup peak RSS, refreshes per second
and p99 refresh duration. Keep the option only when your workload benefits; it
does not cap total RSS or fix Redis/SQL waits. Remove the exclusion to roll back.
Native checksum verification, locks, TTL and refresh behavior stay unchanged.

### Optional JIT Working-Memory Limit

Use this only if the JIT log identifies a large compilation of your refresh
callback. The startup exclusion above does not limit compilation of application
code. Reducing the heap does not limit the compiler's temporary working memory.

The following combination passed a focused byte-array/owned/fused snapshot
comparison on Semeru 21.0.12.15 / OpenJ9 0.61.0. JIT remained enabled. The test
used one CPU, one compilation thread and the same snapshot data in every arm.
This is an optional, version-specific recipe. It is not the image default.

```yaml
env:
  - name: JAVA_TOOL_OPTIONS
    value: >-
      -Xms16m -Xmx64m -Xss256k -XX:ActiveProcessorCount=1
      -Xshareclasses:none -XcompilationThreads1
      -Xjit:exclude={jdk/internal/module/SystemModules*.moduleDescriptors*},scratchSpaceLimit=16384,scratchSpaceLowerBound=16384,scratchSpaceLimitKBForHotCompilations=16384,scratchSpaceFactorWhenJSR292Workload=1
```

The three capacity values use KiB: `16384` is 16 MiB. The JSR292 workload
multiplier is `1`; it is not a byte size. These options control compiler working
memory, not total JVM memory or total RSS. These are advanced OpenJ9 options,
not cache-library properties. Check support again when changing the JVM build.
Do not apply them to HotSpot.

In this focused comparison, owned/fused refresh throughput improved by
2.77–7.13% and writer-thread allocation fell by about 20%. All six comparisons
passed the p99 and +3 MiB RSS/peak checks. This measures the code **and** the
runtime recipe together. It is not a code-only gain or a guarantee for every
service. A long-running Java-heavy workload was not qualified by this test.

Keep your deployment's other required JVM options. Compare cold-start peak,
refresh throughput and p99 before adopting the recipe. To roll back only this
limit, remove the four `scratchSpace...` options. Do not disable JIT. Cache
keys, snapshot consistency, locks, TTL and Java business code do not change.

## Configuration

The application reads configuration in this order:

1. `src/main/resources/rest-sample-cache-writer.properties`
2. Files passed through `reactor.config.file` or `REACTOR_CONFIG_FILE`
3. JVM `-D...` values and supported environment variables

| File | Purpose |
|---|---|
| `rest-sample-cache-writer.properties` | Local DB, scheduler, projection, lock, and Redis defaults |
| `config/production.properties` | Production HikariCP limits, TTLs, and Redis timeouts |
| `config/advanced-tuning.properties` | Larger batches, projection-specific locks, and Redis pipeline tuning |

Use the production overlay:

```powershell
java "-Dreactor.config.file=src/main/resources/config/production.properties" ...
```

Important starting values:

| Property | Start with | Change when |
|---|---:|---|
| `sample.db.maximum-pool-size` | `2` | DB wait is high and PostgreSQL has capacity |
| `sample.writer.scheduler-threads` | `2` | Independent projections cannot finish on time |
| `sample.writer.page-size` | `500` | Measure DB latency and heap before increasing |
| `reactor.cache.redis.write-connections` | `2` | Redis write queue is the measured bottleneck |
| `reactor.cache.redis.max-write-inflight` | `4` | Increase only if Redis can handle more concurrent writes |

Do not increase all limits together. That hides the real bottleneck and increases RSS.

## Glowroot Agent Use

The default build adds no agent dependency. Business logic and existing settings stay unchanged.
Choose the optional `glowroot` Maven profile when this process needs telemetry.

```powershell
$env:REACTOR_GLOWROOT_ENABLED="true"
$env:REACTOR_GLOWROOT_PROFILE="micro"
$env:REACTOR_GLOWROOT_COLLECTOR_ADDRESS="http://127.0.0.1:8181"
$env:REACTOR_GLOWROOT_AGENT_ID="cache-writer-local"
mvn -Pglowroot clean compile exec:java
```

The profile adds `java-rust-glowroot-cache-adapter:0.7.1`.
`TelemetryCacheWriterApplication` uses the existing writer lifecycle. Projection names come from current settings. Select transaction type `Scheduler`, name `cache-refresh:<projection>` in Collector UI.

No Spring or REST server is added. Enabled telemetry uses the isolated Rust exporter.
No Java executor is created. Payloads, SQL values and customer data are not sent.
A normal lock skip is not an error. Failed results and exceptions count as errors. Writes are not retried.

Set `REACTOR_GLOWROOT_ENABLED=false` to turn telemetry off.
Build without the `glowroot` profile to remove its dependencies as well.
Adding the bootstrap JAR alone does not start this lifecycle.

Add a server with id `github-glowroot` to Maven `settings.xml`.
Use a valid `read:packages` token. SSH does not download Maven packages.
Start with `micro`. The HTTP gate's 3 MiB steady paired-median bound is not
a per-load memory guarantee for this application.

[Setup and profile details](https://github.com/esasmer-dou/java-rust-glowroot-agent/blob/v0.7.1/docs/functional-operations.md)

## Multiple Replicas

Multiple replicas are supported.

- The scheduler avoids overlapping scheduled runs of one projection in this process; Redis leases coordinate replicas.
- Publication checks the current lock owner/fencing token. Lease expiry can overlap computation, not authorize stale publication.
- Different projections can run concurrently within the configured scheduler and connection limits.
- Normal completion releases the lease early. After a crash, another replica may acquire it on its next attempt after expiry.

Use a stable, different `lock-name` for every projection, identical across replicas
of that projection. Reader and writer projection namespaces must also match.

## Code Map

| File | Why it matters |
|---|---|
| `RestSampleCacheWriterApplication.java` | Starts the projection scheduler |
| `CustomerCacheMaterializer.java` | Implements the projection refresher; generated registry connects each projection |
| `PostgresCustomerRepository.java` | Owns SQL and database paging |
| `CustomerJsonWriter.java` | Writes JSON without an extra Java object tree |
| `rest-sample-cache-writer.properties` | Local settings |

The application uses the managed four-argument `ProjectionWriterApplication.runCache(...)` overload.
Two method references create the repository and materializer. The library owns Redis, scheduler,
repository, and shutdown order. SQL queries and JSON business shape remain explicit Java code.

## Maven Package Access

GitHub Packages requires a token with `read:packages`. The token also needs access to the private `rust-sample-model` repository.

Add these server IDs to `~/.m2/settings.xml`:

```xml
<servers>
  <server>
    <id>github</id>
    <username>YOUR_GITHUB_USERNAME</username>
    <password>${env.GITHUB_PACKAGES_TOKEN}</password>
  </server>
  <server>
    <id>github-rust-sample-model</id>
    <username>YOUR_GITHUB_USERNAME</username>
    <password>${env.GITHUB_PACKAGES_TOKEN}</password>
  </server>
</servers>
```

## Common Problems

| Symptom | Check |
|---|---|
| Maven returns `401` | Token, private repository access, and server IDs |
| Writer cannot connect to PostgreSQL | JDBC URL, port, username, and password |
| Reader sees old or missing data | Projection namespace, refresh interval, TTL, and writer logs |
| Two replicas publish the same data | Projection lock names must match across replicas |
| Redis memory grows too quickly | Reduce retained versions, TTLs, index limits, or active projections |
| `reactor.glowroot.enabled=true` produces no data | Build/run with `-Pglowroot` so `TelemetryCacheWriterApplication` and the cache adapter are included; check collector/agent ID. This headless process has no REST diagnostics endpoint |

## Production Checklist

- Keep `reactor.cache.redis.access-mode=write-only`.
- Keep every TTL longer than its projection refresh interval.
- Give every independently scheduled projection a stable, unique lock name.
- Keep SQL paging and batch size bounded; do not load the full source table into one list.
- Size Hikari connections from database capacity, not scheduler thread count.
- Make publish idempotent and use fenced ownership before moving the active snapshot version.
- Test two replicas, lock handover, Redis restart/failover, DB timeout, partial publish, and recovery.
- Measure publish duration, schedule lag, DB pool wait, Redis p99, RSS, and retained versions.
- Do not add Spring Boot or the REST runtime only for telemetry.

## Frequent Refreshes Without Schedule Drift

Segment and status reads use `GroupQuery.cursor(sql)` by default. There is no probe or query
replay. The default summary writer reads only `id`, `customer_no`, `full_name`,
`segment` and `status`. It writes borrowed rows directly into a bounded JSON buffer;
it does not build a customer list or read unused email and timestamp columns.
The `index.size` count is filled in while creating the final output after consuming
the cursor once. The encoded customer array is not shifted in scratch memory first. JSON field
order and payload bytes stay unchanged. Existing typed repository methods remain
available for business logic that needs full customer objects.

One refresh owns the scratch buffer. It starts at 4 KiB and reuses up to 32 KiB
between groups. This avoids repeatedly shrinking and growing ordinary summaries.
A new group drops scratch capacity above 32 KiB. There is no global or thread-local
buffer pool. The existing 1 MiB JSON limit still applies. Each completed group
returns its own `byte[]`, so later buffer reuse cannot change queued data.
This is not a response cache or a zero-copy path. Failures and interruption stop
the refresh before publication; the cursor is never retried.

The cursor holds one database connection until its callback completes, including
any Redis batch flush in that callback. Keep callbacks short and avoid unrelated
I/O. Detail paging is different: its connection is released before the page callback.
No database result cache is introduced. Other repositories can explicitly choose
either plan; the library's bounded-query behavior has not changed.
Java still owns validation, JSON generation and the Redis fenced publication.
The detail writer prepares its fixed JSON section headers once with
`Utf8JsonWriter.literal(...)`. It copies these immutable bytes directly into
the bounded output buffer. Customer values still use the escaping field API.
No instruction interpreter, reflection, worker or per-thread buffer is added.

The `campaign` refresh uses the same five summary columns. It selects active
customers in ascending ID order and clamps `sample.writer.campaign-candidate-limit`
to `1..1000`. The cursor writes one bounded payload, without a customer list.
`selection.candidateCount` is filled in directly in the final output after the
single pass, without shifting the candidate array in scratch memory. The JSON structure
and existing typed repository methods stay unchanged.

For campaign refreshes, the JDBC connection closes before the payload is sent to
Redis. A successful empty query publishes an empty `candidates` array. A query,
encoding, cancellation or connection-close failure stops publication; it does not
publish an empty replacement. This removes unused columns and DTO creation, not
the final `byte[]` allocation. The existing 1 MiB JSON limit still applies.

For short refresh intervals, `sample.writer.phase-anchored=true` keeps the initial
spacing between projections. The default `false` waits a full interval after each
job finishes; different job durations can gradually bring jobs together.

```properties
sample.writer.phase-anchored=true
sample.writer.interval-ms=500
sample.writer.detail.initial-delay-ms=2000
sample.writer.segment.initial-delay-ms=2100
sample.writer.status.initial-delay-ms=2200
sample.writer.campaign.initial-delay-ms=2300
sample.writer.meta.initial-delay-ms=2400
```

Missed time slots are skipped, not replayed. Jobs still use the configured thread
limit and projection locks. No thread or queue is added. Keep TTL longer than the
interval, expected job/outage duration and safety margin. Keep the default when
your job needs a full quiet interval after completion. This setting changes
scheduling, not the DB rows, JSON content or publication consistency.

This opt-in option is not a p99 fix or a new production default. Measure
your job duration separately before enabling it.

## Glossary

| Term | Meaning |
| --- | --- |
| Projection | A cache view prepared for one endpoint or query family |
| Refresh interval | How often that projection is rebuilt |
| TTL | How long Redis keeps data without another successful refresh |
| Fenced lock | Lock ownership that prevents a stale replica from publishing |
| Active version | Snapshot version that readers currently resolve |
| Materializer | Java code that reads source rows and creates the cache representation |
| Bootstrap agent JAR | Small JAR that maps `-javaagent` arguments to properties and contains no runtime |

## More Detail

- [Turkish user guide](docs/USER_GUIDE.tr.md)
- [Turkish PDF guide](docs/rest-sample-cache-writer-user-guide.tr.pdf) (earlier snapshot; use Markdown for these corrections)
- [Production settings](src/main/resources/config/production.properties)
- [Advanced tuning](src/main/resources/config/advanced-tuning.properties)
- [v0.8.0 release notes](docs/RELEASE_NOTES_v0.8.0.md)
