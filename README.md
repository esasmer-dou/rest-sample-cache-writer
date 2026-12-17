# rest-sample-cache-writer

[English](README.md) | [Türkçe](README.tr.md)

[![Java 21](https://img.shields.io/badge/Java-21-orange.svg)](#requirements)
[![Platform 4.10.1](https://img.shields.io/badge/rust--java--rest-4.10.1-blue.svg)](https://github.com/esasmer-dou/rust-java-rest)
[![Release 0.9.0](https://img.shields.io/badge/release-0.9.0-green.svg)](CHANGELOG.md)

Reference **CQRS background scheduler** that reads customer records from PostgreSQL and atomically materializes versioned JSON snapshots into Redis through Rust JNI (`rust-java-rest:4.10.1` + `java-rust-cache:0.10.0`). Designed to pair with [rest-sample-cache-reader](https://github.com/esasmer-dou/rest-sample-cache-reader).

```text
PostgreSQL (read-only cursor) ─► HikariCP + rust-java-jdbc ─► CustomerJsonWriter ─► Rust Redis JNI (distributed lock + atomic swap) ─► Redis
```

---

## Requirements

- **Java 21** · **Maven 3.9+**
- **PostgreSQL 16** (source database) and **Redis 7** (target cache)

---

## Quick Start

### 1. Build

```bash
mvn clean package
```

### 2. Run a One-Shot Snapshot (CLI / CronJob Mode)

```bash
java \
  -Dsample.writer.run-once=true \
  -Dsample.db.jdbc-url=jdbc:postgresql://127.0.0.1:15432/reactor_sample \
  -Dsample.db.username=reactor \
  -Dsample.db.password=reactor \
  -Dreactor.cache.redis.host=127.0.0.1 \
  -Dreactor.cache.redis.port=6379 \
  -jar target/rest-sample-cache-writer-0.9.0.jar
```

### 3. Run as a Continuous Scheduler

```bash
mvn exec:java
```

Multiple writer replicas can run safely at the same time—each projection (`detail`, `segment`, `status`, `campaign`, `meta`) acquires a bounded Redis distributed lock (`sample.writer.lock-name`) before writing and flips the active version pointer atomically once all keys are populated.

---

## Projections Written

| Projection | Redis Consumer Route (`rest-sample-cache-reader`) |
|---|---|
| `detail` | `GET /api/v1/cache/customers/{id}` and `/by-customer-no` |
| `segment` | `GET /api/v1/cache/customers/segments/{segment}` |
| `status` | `GET /api/v1/cache/customers/statuses/{status}` |
| `campaign` | `GET /api/v1/cache/customers/campaigns/{campaign}/candidates` |
| `meta` | `GET /api/v1/cache/customers/meta` |

---

## Optional Maven Profiles

| Profile | Description |
|---|---|
| *(default)* | Streaming cursor materializer with batched Redis snapshot writes |
| `-Pdirect-snapshot-example` | Opt-in direct-buffer & flat snapshot examples (`sample.writer.direct-meta.enabled`, `sample.writer.fused-flat.enabled`) |
| `-Pglowroot` | Adds optional Glowroot telemetry integration (`0.10.0`) |

---

## Tuning Guide

Defaults live in [rest-sample-cache-writer.properties](src/main/resources/rest-sample-cache-writer.properties). Keep `cache-ttl-ms` comfortably longer than `interval-ms + lock-ttl-ms` so readers never observe an expired snapshot between refresh cycles:

```properties
# Scheduler cadence & safety budgets
sample.writer.run-once=false
sample.writer.initial-delay-ms=1000
sample.writer.interval-ms=60000
sample.writer.scheduler-threads=2
sample.writer.lock-ttl-ms=300000            # > worst-case refresh duration
sample.writer.cache-ttl-ms=600000           # >= 2x interval-ms + safety margin

# Production PostgreSQL settings
sample.db.schema-init=false                 # manage schema with Flyway/Liquibase
sample.db.read-only=true
sample.db.maximum-pool-size=2

# Native Redis batched snapshot pipeline
reactor.cache.redis.snapshot-batch-enabled=true
reactor.cache.redis.read-connections=1
reactor.cache.redis.write-connections=1
```

Ready-made overlays:
- [production.properties](src/main/resources/config/production.properties)
- [advanced-tuning.properties](src/main/resources/config/advanced-tuning.properties)

---

## Further Reading

- [Direct Snapshot Example](docs/direct-snapshot-example.md) · [Fused Flat Snapshot](docs/fused-flat-snapshot.md) · [Functional Operations](docs/functional-operations.md) · [Changelog](CHANGELOG.md)
