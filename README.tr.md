# rest-sample-cache-writer

[English](README.md) | [Türkçe](README.tr.md)

[![Java 21](https://img.shields.io/badge/Java-21-orange.svg)](#gereksinimler)
[![Platform 4.10.1](https://img.shields.io/badge/rust--java--rest-4.10.1-blue.svg)](https://github.com/esasmer-dou/rust-java-rest)
[![Sürüm 0.9.0](https://img.shields.io/badge/release-0.9.0-green.svg)](CHANGELOG.md)

PostgreSQL'den müşteri kayıtlarını okuyup sürümlü JSON snapshot'larını Rust JNI üzerinden atomik biçimde Redis'e yazan referans **CQRS zamanlayıcı servisi** (`rust-java-rest:4.10.1` + `java-rust-cache:0.10.0`). [rest-sample-cache-reader](https://github.com/esasmer-dou/rest-sample-cache-reader) ile birlikte çalışacak şekilde tasarlanmıştır.

```text
PostgreSQL (salt okunur imleç) ─► HikariCP + rust-java-jdbc ─► CustomerJsonWriter ─► Rust Redis JNI (dağıtık kilit + atomik geçiş) ─► Redis
```

---

## Gereksinimler

- **Java 21** · **Maven 3.9+**
- **PostgreSQL 16** (kaynak veritabanı) ve **Redis 7** (hedef önbellek)

---

## Hızlı Başlangıç

### 1. Derleyin

```bash
mvn clean package
```

### 2. Tek Seferlik Snapshot Çalıştırın (CLI / CronJob Modu)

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

### 3. Sürekli Zamanlayıcı Olarak Çalıştırın

```bash
mvn exec:java
```

Birden fazla writer kopyası güvenle paralel çalışabilir—her projeksiyon (`detail`, `segment`, `status`, `campaign`, `meta`) yazmadan önce sınırlı bir Redis dağıtık kilidi (`sample.writer.lock-name`) alır ve tüm anahtarlar yazıldığında aktif sürüm işaretçisini atomik olarak değiştirir.

---

## Yazılan Projeksiyonlar

| Projeksiyon | Redis Tüketici Uç Noktası (`rest-sample-cache-reader`) |
|---|---|
| `detail` | `GET /api/v1/cache/customers/{id}` ve `/by-customer-no` |
| `segment` | `GET /api/v1/cache/customers/segments/{segment}` |
| `status` | `GET /api/v1/cache/customers/statuses/{status}` |
| `campaign` | `GET /api/v1/cache/customers/campaigns/{campaign}/candidates` |
| `meta` | `GET /api/v1/cache/customers/meta` |

---

## İsteğe Bağlı Maven Profilleri

| Profil | Açıklama |
|---|---|
| *(varsayılan)* | Toplu Redis snapshot yazımıyla akan imleç (streaming cursor) materyalizasyonu |
| `-Pdirect-snapshot-example` | İsteğe bağlı direct-buffer ve düz snapshot örnekleri (`sample.writer.direct-meta.enabled`, `sample.writer.fused-flat.enabled`) |
| `-Pglowroot` | İsteğe bağlı Glowroot telemetri entegrasyonunu (`0.10.0`) ekler |

---

## Tuning Rehberi

Varsayılan ayarlar [rest-sample-cache-writer.properties](src/main/resources/rest-sample-cache-writer.properties) içindedir. Okuyucuların yenileme aralarında süresi dolmuş snapshot görmemesi için `cache-ttl-ms` değerini daima `interval-ms + lock-ttl-ms` toplamından büyük tutun:

```properties
# Zamanlayıcı ritmi ve güvenlik bütçeleri
sample.writer.run-once=false
sample.writer.initial-delay-ms=1000
sample.writer.interval-ms=60000
sample.writer.scheduler-threads=2
sample.writer.lock-ttl-ms=300000            # en kötü yenileme süresinden büyük olmalı
sample.writer.cache-ttl-ms=600000           # >= 2x interval-ms + güvenlik payı

# Üretim PostgreSQL ayarları
sample.db.schema-init=false                 # şemayı Flyway/Liquibase ile yönetin
sample.db.read-only=true
sample.db.maximum-pool-size=2

# Native Redis toplu snapshot hattı
reactor.cache.redis.snapshot-batch-enabled=true
reactor.cache.redis.read-connections=1
reactor.cache.redis.write-connections=1
```

Hazır katman dosyaları:
- [production.properties](src/main/resources/config/production.properties)
- [advanced-tuning.properties](src/main/resources/config/advanced-tuning.properties)

---

## İlgili Rehberler

- [Direct Snapshot Örneği](docs/direct-snapshot-example.tr.md) · [Birleşik Düz Snapshot](docs/fused-flat-snapshot.tr.md) · [Fonksiyonel Operasyonlar](docs/functional-operations.tr.md) · [Kullanıcı Rehberi](docs/USER_GUIDE.tr.md) · [Değişiklik Günlüğü](CHANGELOG.md)
