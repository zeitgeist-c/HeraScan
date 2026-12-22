# HeraScan — Android için cihaz üzerinde çalışan belge tarayıcı

> English: [README.md](./README.md)

**Kâğıdı tara, PDF al, geri oku. Hiçbir şey telefondan çıkmaz.**

HeraScan, tek aktiviteli bir Jetpack Compose uygulaması: kamera geçişini veya galeriden seçilen görseli çok sayfalı PDF'e çevirir, metni ML Kit ile çevrimdışı okur ve sonucu yeniden açıp adını değiştirebileceğin veya silebileceğin yerel bir geçmişte tutar.

Her adım — tarama, OCR, geçmiş — cihazda çalışır. Hesap yok, yükleme yok, sunucu yok.

![HeraScan · boş ana ekran](./docs/screenshots/01-home.png)

---

## İçindekiler

- [Ne yapar](#ne-yapar)
- [Ekranlar, tek tek](#ekranlar-tek-tek)
  - [1. Ana ekran](#1-ana-ekran)
  - [2. Tarama sonucu](#2-tarama-sonucu)
  - [3. Kırpma ve döndürme](#3-kırpma-ve-döndürme)
  - [4. Belgeyi adlandır](#4-belgeyi-adlandır)
  - [5. Geçmiş](#5-geçmiş)
  - [6. PDF görüntüleyici](#6-pdf-görüntüleyici)
- [Kurulum](#kurulum)
- [İzinler](#izinler)
- [Dosyalar nereye gider](#dosyalar-nereye-gider)
- [Kaynaktan derleme](#kaynaktan-derleme)
- [Bilinen sınırlar](#bilinen-sınırlar)
- [Lisans](#lisans)

---

## Ne yapar

| Yetenek | Ayrıntı |
|---|---|
| **Belge tarayıcı** | ML Kit Document Scanner, FULL modu, galeriden içe aktarma, sayfa eklemeyle belge başına 1.000 sayfaya kadar |
| **Çıktılar** | sayfa başına JPEG ve birleşik PDF (1.000 sayfa / 1 GB sınırına kadar) |
| **Çevrimdışı OCR** | cihaz üzerinde Latin metin tanıma, sayfa bazında sonuçlar geçmişe kaydedilir |
| **PDF görüntüleyici** | taranan PDF içinde uygulama içi sayfalama |
| **Kaydet ve paylaş** | PDF ve OCR metni `Documents/HeraScan` altına, FileProvider ile paylaşım |
| **Geçmiş** | başlık ve metni ara, eşleşen PDF sayfasını aç, yeniden adlandır veya sil |
| **PDF içe aktarma** | Android dosya seçicisinden veya başka bir uygulamadan PDF aç |
| **Aranabilir PDF** | seçilebilir metin ekle, istersen özgün dosyayı koruyarak çıktı boyutunu küçült |
| **Yerel yedek** | şifresiz ZIP oluştur, geri yüklemeden önce eklenecek kayıtları gör |
| **Akıllı adlandırma** | varsayılan ad, seçili dilde tarih ve saat içerir |
| **Önbellek temizliği** | 24 saatten eski geçici paylaşım dosyaları açılışta silinir |
| **Diller** | 13 arayüz dili, ilk açılışta varsayılan İngilizce |
| **Material 3** | Compose, küçük resimler için Coil, sabit görünüm için dinamik renk kapalı |

---

## Ekranlar, tek tek

### 1. Ana ekran

![Ana ekran](./docs/screenshots/01-home.png)

Boş durum ve uygulamanın belge yüklü olmayan tek ekranı.

- **Başlık** — logo, `HeraScan` ve çalışan sürüm (`v0.6.2`).
- **Boş illüstrasyon** — *"No Documents Scanned Yet"*, altında ipucu: *"Take a photo or pick from gallery"*.
- **New Scan** — sağ alttaki mavi eylem düğmesi.

İllüstrasyona veya **New Scan**'e dokunmak ML Kit tarayıcısına devreder. Öğrenilecek bir uygulama içi kamera önizlemesi yok: yakalama, kırpma ve filtreleme sistem arayüzünde yapılır.

### 2. Tarama sonucu

![Tarama sonucu](./docs/screenshots/02-scan-result.png)

Tarama kaydedildiğinde sonuç kartı ekranın üstüne gelir.

- **CURRENT SCAN** — belge adı, sayfa sayısı ve sayfa küçük resimleri.
- **PDF bloğu** — üretilen dosya (`Document 27 October 2026 03:10.pdf`), sayfa sayısı ve **View PDF**.
- **ACTIONS** — dört yol, her birinin altında hedefi yazılı:
  - **Share PDF** → *Choose app*
  - **Save PDF** → *Documents/HeraScan*
  - **Share Image** → *First page*
  - **View PDF** → *In-app*
- **Read Text** — *Extract text with OCR · AI-powered*, bütün sayfalar için çevrimdışı OCR geçişi.

Her eylem nereye gittiğini kendi altında yazar; dokunmadan önce tahmin etmek gerekmez.

### 3. Kırpma ve döndürme

![Kırpma ve döndürme](./docs/screenshots/03-crop-rotate.png)

Sayfalar kesinleşmeden önceki ML Kit inceleme adımı.

- **Filters** — sayfaya uygulanan renk ve kontrast ön ayarları.
- **Crop & rotate** — sayfa başına köşe ayarı ve döndürme.
- **Sayfa şeridi** — `Page 1 of N`, yeni sayfa ekle veya bir sayfayı sil.
- **Discard scans** — bütün partiyi atar.
- **Next** — partiyi kabul eder ve adlandırmaya geçer.

Yakalama bilerek ML Kit'e bırakılmıştır: kenar algılama ve perspektif düzeltme onun işi, uygulama bunları yeniden yazmaz.

### 4. Belgeyi adlandır

![Belgeyi adlandır](./docs/screenshots/04-name-document.png)

Taramayı kapatan adlandırma diyaloğu.

- **Başlık** — *Name Your Document*.
- **İpucu** — *"Give it a meaningful name to find it easily later"*.
- **Varsayılan** — seçili dilde tarama tarihi ve saatini içeren ad (`Belge 27 Ekim 2026 03:06`).
- **Cancel** / **Save**.

Ad hem PDF dosya adı hem geçmiş kaydı olur; bu yüzden varsayılan rastgele bir kimlik değil, okunabilir bir addır.

### 5. Geçmiş

![Geçmiş](./docs/screenshots/05-history.png)

Belgeler oluştuktan sonraki ana ekran.

- **SCAN HISTORY** — sayfalanmış ızgara, en yenisi önce, sayfa boyu 20.
- Her karo ilk sayfanın küçük resmini, belge adını ve tarihini (`27 Oct 2026`) gösterir.
- **Uzun basma veya üç nokta menüsü** üzerinden sayfa ekleme, yeniden adlandırma veya onay sonrası silme yapılır.

Geçmiş bir Room tablosu ve Paging 3'tür; uzun bir arşiv bile kaydırırken ucuz kalır, ilk ekranı çizmek için bütün satırları yüklemez.

### 6. PDF görüntüleyici

![PDF görüntüleyici](./docs/screenshots/06-pdf-viewer.png)

Sonuç kartındaki **View PDF** veya bir geçmiş kaydından açılan uygulama içi okuyucu.

- **Sayfa göstergesi** — `Page 1 / 2`.
- **Dikey sayfalama** — ekran başına bir sayfa, aralarında kaydırma.
- **Düzenleme yok** — görüntüleyici okur; belgeyi değiştirmek için yeniden taranır veya silinir.

Paylaşmadan önce PDF'in okunabildiğini kontrol etmenin en hızlı yolu buradan açmaktır.

---

## Kurulum

HeraScan APK olarak dağıtılır:

1. `HeraScan-0.6.2.apk` dosyasını cihaza kopyala.
2. İstenirse o kaynaktan kuruluma izin ver.
3. Uygulamayı aç ve Google Play Hizmetleri tarayıcısıyla bir tarama başlat.

Android 7.0 (API 24) veya üzeri, tarama için Google Play Hizmetleri gerekir.

## İzinler

| İzin | Neden |
|---|---|
| **Kamera** | ML Kit tarayıcı arayüzü üzerinden sayfa yakalama |
| **Depolama** | Android 7–9, `Documents/HeraScan` altına dosya yazmak için izin ister |
| **İlk kurulum** | Google Play Hizmetleri tarayıcı modülünü indirmek için ağ bağlantısı isteyebilir |

Hesap yok, analitik yok, çökme raporu yok.

## Dosyalar nereye gider

| Ürün | Konum |
|---|---|
| Dışa aktarılan PDF | `Documents/HeraScan` |
| OCR metni | `Documents/HeraScan` |
| Geçmiş | uygulama içi Room veritabanı, PDF ve sayfa görselleri için uygulamaya özel depolama |
| Geçici paylaşım kopyaları | uygulama önbelleği, 24 saati geçince açılışta temizlenir |

Geçmiş kaydını silmek uygulamanın kaydını kaldırır; Documents'a yazılmış dosyalar yerinde kalır.

## Kaynaktan derleme

Gereksinimler arasında JDK 17, Android SDK 35 ve depodaki Gradle wrapper bulunur. `local.properties` dosyasındaki `sdk.dir` değerini kendi Android SDK yoluna göre ayarla.

```powershell
./gradlew test lint assembleDebug
```

Sürüm APK'sı:

```powershell
./gradlew assembleRelease
```

Yerel sürüm imzası `keystore.properties` dosyasından okunur. Sürüm derlemeleri imza yapılandırması ister; `keystore.properties` veya `HERASCAN_RELEASE_KEYSTORE` yoksa derleme hata verir. GitHub yayın iş akışı `HERASCAN_KEYSTORE_BASE64`, `HERASCAN_STORE_PASSWORD`, `HERASCAN_KEY_ALIAS` ve `HERASCAN_KEY_PASSWORD` depo sırlarını kullanır. Mevcut kurulumlarla aynı yayın anahtarını kullanın.

## Bilinen sınırlar

- **Paket kimliği `com.seninadin.herascan`.** Cihazdaki uygulama kimliğidir: değiştirmek her kurulu sürümü ayrı bir uygulama yapar ve güncellemeleri keser. Kaynak depo adıyla ilgisi yoktur.
- **OCR yalnız Latin alfabesi.** Başka yazı sistemleri farklı bir ML Kit tanıyıcısı ister.
- **Uygulama içi kamera yok.** Tarama Google'ın ML Kit tarayıcı arayüzünden geçer; Google Play hizmetleri olmayan cihaz tarayamaz.
- **Yerel yedek elle oluşturulur.** Cihaz değiştirmeden veya uygulamayı kaldırmadan önce yedek oluşturup doğrula. Arşiv belge ve okunan metin içerdiği için güvenilir bir konum seç.
- **Toplu dışa aktarma yok.** Belgeler tek tek paylaşılır.

## Lisans

MIT — bkz. [LICENSE](./LICENSE).
