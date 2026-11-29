# İsteğe Bağlı Birleşik Flat Snapshot

[English](fused-flat-snapshot.md) | [Türkçe](fused-flat-snapshot.tr.md)

K-001: JNI. Bu küçük örnek mevcut `direct-snapshot-example` Maven profilinde yer alır;
başlangıç sınıfı açıkça `FusedFlatSnapshotExample` seçilir. HTTP sunucusu açılmaz. Varsayılan
writer, iç içe segment JSON'u ve mevcut customer reader sözleşmesi değişmez.

## Açık Seçim

Uzak JDK 21 ortamında güncel ve uyumlu REST/cache artifact'ları ile
`mvn -Pdirect-snapshot-example -DskipTests package` çalıştırın. Ardından:

```bash
mvn -Pdirect-snapshot-example \
  -Dexec.mainClass=com.reactor.sample.cache.writer.example.FusedFlatSnapshotExample \
  -Dsample.writer.fused-flat.enabled=true -Dsample.writer.projections=flat \
  -Dsample.writer.namespace=crm.customer.flat-plan-example \
  -Dsample.writer.lock-name=crm.customer.flat-plan-example.refresh \
  -Dsample.writer.run-once=true -Dreactor.config.file=/work/flat-example.properties \
  -Drust.lib.path=/work/native/librust_hyper.so exec:java
```

Dış ayar dosyası yalıtılmış PostgreSQL/Redis adreslerini, kimlik bilgilerini ve mevcut zaman
aşımlarını sağlar. Üretim servislerini kullanmayın. `sample.writer.flat.namespace` override'ını
kaldırın; etkin namespace `*.flat-plan-example.flat` olmalıdır. Bayrak varsayılan olarak
kapalıdır. Owned snapshot batch ve standalone/Sentinel gerekir. JSON plan v1 veya bağımsız
owned plan-append capability v1 yoksa başlangıç başarısız olur. REST 29/Redis 6 değişmez;
eski binary ile varsayılan yollar kullanılmaya devam eder.

## Bir Satır, Bir Append

Örnek `forEachRawSegmentStreaming` kullanır: en fazla 64 grup, grup başına 1..1000 satır.
Küçük sonuç kontrolü yapmadan, doğrudan sınırlı JDBC cursor ile tek SELECT çalıştırır.
Böylece büyük snapshot için ilk 65 satırı okuyup atmaz ve aynı sorguyu yeniden başlatmaz.
Tek SELECT, tek ağ çağrısı demek değildir. Cursor veriyi parçalar halinde alır ve transaction
kapanışı ayrıca yapılır. Scoped grup kendi callback'i içinde bir kez tüketilir. Ödünç JDBC satırını saklamayın,
ilerletmeyin veya kapatmayın. Flat kayıt sırasıyla `id`, `customerNo`, `fullName`, `segment`,
`status` alanlarını içerir. String alanlarda SQL null korunur; id null olamaz. Bu temsil
normal iç içe business DTO değildir ve mevcut customer projection yerine konmaz.

Ham satır sorgusu yalnız bu beş kolonu seçer; e-posta ve zaman alanlarını okumaz.
Mevcut müşteri nesnesi üreten sorgu değişmez. Grubun segment değeri bir kez alınır;
satır yazıcısı kalan alanları okur. Filtreler, sıralama ve satır sınırları aynıdır.
Bir seferde en fazla 256 satır alınır. İşlem bitince, iptal edilince veya hata oluşunca
okuma transaction'ı geri alınır. Bağlantı önceki ayarına döndürülüp iade edilir.
Hata veren callback yeniden çalıştırılmaz.

8 Kasım 2026 varsayılan değişikliğiyle `forEachSegment` ve `forEachRawSegment`
ön sorgu yapmadan sınırlı cursor açar. `forEachRawSegmentStreaming` ham satır
metoduna yönlenir. Nesne üreten yol yalnız o anki grubu Java listesinde tutar;
ham yol ödünç satırları doğrudan tüketir. Yeni thread, havuz veya property eklenmez.
Durum sorgusu ve kütüphanenin `GroupQuery.bounded` planı değişmedi.
Bu sorgu tercihi flat encoder'ı açmaz ve iç içe JSON'u değiştirmez.
Her iş yükünde gecikme veya RSS düşüşü garanti edilmez; kendi yükünüzle ölçün.

Değişmez plan başlangıçta bir kez kaydedilir. Java değerleri sınırlı bir UTF-16 packet'e
yazılır. `withPacket(producer, consumer)` bu senkron append için `Packed` sahibi ve onun
monitor kilitlerini oluşturmaz. Consumer'a tam uzunlukta, salt okunur direct görünümü
vermeden önce `Values` kapanır. Lease callback bitene kadar tutulur ve her çıkışta iade
edilir. Callback argümanlarını saklamayın veya asenkron kullanmayın. İç içe çağrılar aynı
global sınır içinde ayrı packet ödünç alır; callback tekrarlanmaz. Mevcut `pack`/`Packed`
API'si ve varsayılan writer değişmez; performans kazancı iddiası yoktur.

Satır adapter'ı her yenilemede dört elemanlı tek bir `String[]` dizisini yeniden
kullanır. Yan yana String alanlarını `Values.putStrings(strings)` ile gönderir.
Mevcut `finally` bloğu diziyi temizler. Güncel native yetenek, satır başına dört
String paketleme çağrısı yerine tek JNI çağrısı yapar. Eski uyumlu native
kütüphaneler tekil String yolunu korur. Rust diziyi saklamaz. Satır başına ek
dizi, thread veya havuz oluşturulmaz. Bu değişiklik tek başına bellek kazancının
kanıtı değildir.

Her yenileme, kendi thread'ine bağlı tek satır adapter'ını tekrar kullanır. Adapter JDBC
satırını senkron okur ve packet'i ekler. Getter veya native append hata verse de satır
değerlerini `finally` içinde temizler. `ResultSet` ve packet argümanlarını saklamaz. Geç,
ikinci kez veya başka thread'den kullanılan callback reddedilir. Her append'in kapsam
koruması ayrıdır; saklanmış bir callback sonraki satıra yazamaz. Bu düzen callback hazırlığını
azaltır. Satır başına bütün tahsislerin kalktığı veya belleğin düştüğü anlamına gelmez.

`snapshot.putByIdPlan(id, producer)` aynı callback thread'inde tam bir packet append ister.
Rust packet'i doğrular, çıktı boyutunu bulur, JSON'u owned buffer'a kodlar ve mevcut batch'e
taşır: **tek JNI encode+append çağrısı**. Bu yolda Java JSON buffer'ı veya JSON `byte[]`
üretilmez. En fazla 256 byte olan owned JSON, sınırlı stack alanında bir kez doğrulanıp
kodlanır; ardından tek bir owned buffer'a kopyalanır. Daha büyük JSON için önce doğrulama
ve boyut hesabı yapılır, sonra o boyut için ayrılan buffer'a kodlanır. İki yol da JDBC/Java
callback'ini tekrar çalıştırmaz. Batch bütçesi yalnız JSON uzunluğunu değil, buffer'ın
gerçekte tuttuğu kapasiteyi sayar. Sınırlı flush,
TTL, fencing ve belirsiz yazmayı tekrar etmeme kuralları korunur. Yakalanmış callback/native
hatasından sonra da publish yapılamaz; heap fallback yoktur. Daha önce flush edilmiş fakat
yayınlanmamış version key'leri normal TTL ile silinir.

Yalnız flat integer/long/boolean/string/null desteklenir: 32 plan, plan başına 16 alan,
alan adında 128 UTF-8 byte, packet başına 16 KiB ve toplam 32 eşzamanlı lease. İç içe veri,
liste, floating point ve decimal için generated Java writer kalır. Bozuk Unicode reddedilir.
Batch sınırı key/framing ve tutulan kapasite dahil 1 MiB'dir. Driver string'leri, packet/view
nesneleri ve native owned tahsisleri devam eder. Tahsissiz çalışma, JDBC'den sıfır kopya
veya ölçülmüş RSS/RPS/p99 kazancı iddiası yoktur.

## Hedefli Doğrulama

`NativeJsonPlanTest` lease ömrü, reentry ve eşzamanlı close'u kapsar.
`PlanSnapshotWriteLiveTest` native JSON eşitliği, sınır/hata sonrası publish engeli,
callback kapsamı, byte sınırında flush, interrupt ve lease kaybını denetler.
`FusedFlatSnapshotConfigurationTest` açık başlangıç seçimlerini;
`FusedFlatSnapshotLiveTest` gerçek seed içeren PostgreSQL satırlarını mevcut Java writer'ın
flat çıktısıyla karşılaştırır. Runtime testleri yalnız EmaTech'te, seri ve yalıtılmış
servislerde çalışır. Devir notunda derleme ve gerçek runtime sonuçları ayrı kaydedilir;
test kaynağının eklenmiş olması PASS değildir.

2026-11-02 EmaTech fonksiyonel çalışmasında uyumlu full v16 ve yeni, yalıtılmış
Redis/PostgreSQL ile 18 unit ve 17 native/live test geçti; atlanan test yoktu. Yakalanmış
pre-JNI/native doğrulama hataları ve başarılı append sonrasındaki producer hatası da kapsandı:
publish engeli ve eski pointer korunur; callback tekrar çalıştırılmaz. Bu sonuç performans
veya genel bellek kabulü değildir.

2026-11-02 tarihli ayrı takip çalışmasında OpenJ9 21, uyumlu full v19 native dosya ve
yalıtılmış PostgreSQL/Redis ile 25 writer testi geçti. Beş kolonlu ham sorgu, değişmeyen
nesne üreten sorgu, segment gruplama, JSON eşitliği ve güvenli publish akışı kontrol edildi.
Bu sonuç SQL/getter/string düzenlemelerinin işlevini doğrular. Yeni bir throughput veya
tepe bellek kabulü değildir.

2026-11-07 tarihli adapter kontrolünde OpenJ9 21 üzerinde 13 birim ve 4 gerçek PostgreSQL/Redis
testi geçti. Atlanan test yoktu. Satır sahipliği, hata sonrası temizlik, iptal ve değişmeyen
JSON/yayın sözleşmesi kontrol edildi. Ayrı üç çiftlik güncel A/B'de hız ve p99 sınırları
korundu; bir çiftte tepe RSS sınırı aşıldı. Örnek isteğe bağlı kalır. Kanıtlanmış RSS düşüşü
veya varsayılan writer'ın yerine geçen bir çözüm olarak sunulmaz.

2026-11-08 tarihli cursor kontrolünde EmaTech üzerinde 99 hedefli test geçti.
Boş ve dolu sonuçlar, Türkçe metin, tek SELECT, sınırlar ve callback hatasından
sonra kaynakların kapanması kontrol edildi. Varsayılan-ayar testi dış opt-in ayarı
olmadan tekrar çalıştırıldı. İlk test koşucusu hatası kanıtlarda korundu.

Üç çiftlik writer karşılaştırmasında tekrar sorgu kaldırıldı. Bu iş yükünde
ortalama RSS azaldı. Bir çiftte p99 %19,51 arttı; izin verilen artış %10'dur.
Proje sahibi sonraki kararıyla ön sorgusuz cursor'ı sample segment okumasında
varsayılan seçti. Bu karar başarısız performans sonucunu geçmiş saymaz.
Flat encoder, farklı JSON sözleşmesi olan açık seçimli örnek olarak kalır.
Önceki karşılaştırma, normal iç içe writer için yeni bir benchmark değildir.

Varsayılan değişikliğinden sonra EmaTech OpenJ9 21 üzerinde 112 hedefli test geçti.
Başarısız veya atlanan test yoktu. Her iki varsayılan segment sorgusu ve normal
materializer ile gerçek PostgreSQL'den Redis'e yayın kontrol edildi. Direct-segment
ve flat seçenekleri açılmadı. İç içe JSON, bağımsız sorgu/yazıcı çıktısıyla byte
düzeyinde eşleşti. Sınırlar, hatalı yayının engellenmesi ve bağlantıların kapanması
korundu. Bu kontrol doğruluk testidir; yeni bir performans karşılaştırması değildir.
