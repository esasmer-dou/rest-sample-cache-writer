# Opt-In Direct Metadata Snapshot

[English](direct-snapshot-example.md) | [Türkçe](direct-snapshot-example.tr.md)

Ayrı flat JDBC satırı/native encode+append örneği: [Birleşik Flat Snapshot](fused-flat-snapshot.tr.md).

Bu ayrı başlangıç örneği, mevcut generated direct JSON writer ile native-owned snapshot
batch'e veri verir. Yalnız mevcut `meta` projection'ını yayınlar. Normal uygulamanın veya
müşteri detail/index writer'larının yerini almaz.

`CustomerJsonWriter`, direct producer değil heap tabanlı `Utf8JsonWriter` miras alır. Bu
encoder'ı çağırmak JSON `byte[]` üretimini sürdürürdü. Örnek bunun yerine küçük
`CustomerMetadataSnapshot` kaydını tanımlar ve üretilen
`CustomerMetadataSnapshotDirectJsonWriter.INSTANCE` ile `snapshot.putMetaDirect` kullanır.

## Açık Seçim

Varsayılan uygulama ve heap encoder değişmez. Varsayılan ayar
`sample.writer.direct-meta.enabled=false` değeridir. Örneğin kaynakları, testleri, başlangıç
sınıfı ve ek `rust-java-rest` writer bağımlılığı yalnız `direct-snapshot-example` Maven
profiliyle eklenir. Bu bağımlılık direct writer API'sini sağlar; REST veya Dubbo sunucusu
açılmaz. Örneği ve `glowroot` başlangıç profilini birlikte seçmeyin.

Bu checkout ile eşleşen bağımlılıkları kullanarak uzak JDK 21/Maven ortamında derleyip çalıştırın:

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

PostgreSQL ve Redis ayarlarını mevcut classpath properties sağlar. Yalıtılmış uzak servisler
için `-Dreactor.config.file=/work/direct-example.properties` ekleyin; bu dosya temel kaynağı
ezer. Kimlik bilgilerini, portları, schema başlangıcını ve mevcut timeout ayarlarını burada
tanımlayın. Üretim verisinde veya aynı namespace'e yazan farklı writer ile eşzamanlı
çalıştırmayın. Harici dosyada projection bazlı namespace/lock ayarı varsa bunlar da yalıtılmış
örnek namespace'ini göstermelidir.

`reactor.cache.redis.snapshot-batch-enabled=true` ve standalone veya Sentinel Redis gerekir.
Cluster, eksik açık onay veya `meta` dışında projection seçimi reddedilir. Direct snapshot
append desteği içeren eşleşen native binary kullanın; eski binary heap encoding'e sessizce
dönmek yerine hata verir. Paketlenmemiş uzak derleme için Maven çağrısına
`-Drust.lib.path=/work/native/librust_hyper.so` ekleyin. Bu cache/REST kütüphanesidir;
`librust_dubbo.so` değildir. K-001 uyarınca JNI korunur; Redis ABI 6 ve REST ABI 29 değişmez.

## Korunan Sözleşme Ve Sınırlar

- Her refresh, aynı argümanlarla mevcut tek `projectionMetadata()` SQL sorgusunu çağırır.
  Veri seçimi, sayılar, zaman damgası ve iş dönüşümü Java'da kalır.
- JSON alan sırası, değerler, UTF-8, escape kuralları ve lookup sırası
  `CustomerJsonWriter.meta` ile aynıdır. Adapter, null liste öğelerini boş metne ve eşleşmeyen
  UTF-16 surrogate karakterlerini `?` değerine çeviren legacy davranışı korur.
- Mevcut projection materializer; namespace/key düzenini, fenced yayını, lease yönetimini,
  TTL ayarlarını, scheduler'ı, timeout'ları ve refresh sonuç/hata bildirimlerini korur.
  Örnek ek executor, retry döngüsü veya Redis çağrısı eklemez.
- Örnek instance'ı başına tek direct scratch buffer **64 KiB** ile sabittir ve synchronized
  refresh altında yeniden kullanılır. Bu açık bir örnek sınırıdır; yeni genel ayar değildir.
  Metadata DTO'su ve küçük listeleri Java'da kalır; bu üretim yolunda yalnız tam JSON `byte[]`
  oluşmaz. Müşteri satır grafiklerinin taşınması amaçlanmaz.
- Producer tekrar çağrılmaz. Büyük çıktı, callback hatası veya append hatası buffer büyütmeden
  ve heap JSON'a dönmeden snapshot'ı iptal eder. Hatalı sürüm yayınlanmaz; önceki pointer
  değiştirilmez. Yayınlanmamış sürüm anahtarlarının mevcut expire davranışı korunur.
  Sonraki zamanlanmış refresh yeni bir çalışmadır; write replay değildir.

Bu işlevsel bir opt-in örneğidir. Throughput, gecikme, allocation veya bellek kazancı ölçülmedi
ve iddia edilmez. Sınırlı örnek uygun değilse legacy başlangıcı kullanın.

## Odaklı Uzak Testler

Golden ve ayar testleri DB, Redis veya native çalıştırma gerektirmez. Harici config override
ve runtime opt-in bayrakları vermeden çalıştırın:

```bash
mvn -Pdirect-snapshot-example \
  -Dtest=CustomerMetadataSnapshotGoldenTest,DirectMetadataSnapshotConfigurationTest,CustomerJsonWriterTest \
  test
```

Yeni testler sabit golden çıktısını, legacy byte eşitliğini, alan/liste sırasını, integer uç
değerlerini, UTF-8'i, tüm control escape'lerini, null/bozuk metinleri, buffer tekrar kullanımını
ve taşmada gereken byte sayısını denetler. Ayar testleri varsayılan kapalı durumu ve güvenli
olmayan seçimlerin reddini denetler.

İsteğe bağlı gerçek PostgreSQL/Redis yayın testi için yalıtılmış, seed içeren servisler ve
yukarıdaki native kütüphane gerekir. Direct ve legacy çıktı karşılaştırılırken DB sabit kalmalıdır:

```bash
mvn -Pdirect-snapshot-example \
  -Dreactor.config.file=/work/direct-example.properties \
  -Drust.lib.path=/work/native/librust_hyper.so \
  -Dsample.writer.jdbc.integration=true \
  -Dtest=DirectMetadataSnapshotLiveTest test
```

Test gerçek repository verisini, kaydedilen byte'ları, pointer/version ilişkisini, key TTL'lerini
ve lease bırakılmasını denetler. Performans kabulü sağlamaz. Komutlar uzak ortam için devir
talimatıdır; bu değişiklik kapsamında yerel runtime testi çalıştırılmaz.
