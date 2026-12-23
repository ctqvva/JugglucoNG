<img alt="Glucy" src="../brand/lockup.svg" width="360">

**Glucy (eski adıyla JugglucoNG)**, Android ve Wear OS için açık kaynaklı bir sürekli glikoz izleme uygulamasıdır.

<sub>[English](../../README.md) · [Беларуская](README.be.md) · [中文](README.zh.md) · [Deutsch](README.de.md) · [Español](README.es.md) · [Français](README.fr.md) · [Magyar](README.hu.md) · [Italiano](README.it.md) · [Монгол](README.mn.md) · [Nederlands](README.nl.md) · [Polski](README.pl.md) · [Português](README.pt.md) · [Português (Brasil)](README.pt-BR.md) · [Русский](README.ru.md) · [Slovenčina](README.sk.md) · [Soomaali](README.so.md) · [Svenska](README.sv.md) · **Türkçe** · [Українська](README.uk.md)</sub>

> [!WARNING]
> **Deneysel yazılımdır, tıbbi cihaz değildir.**
>
> Glucy hatalar içerebilir; yanlış, gecikmiş veya eksik veriler gösterebilir. Tedavi, insülin dozu, teşhis veya diğer tıbbi kararlar için yalnızca bu uygulamaya güvenmeyin. Klinik açıdan önemli ölçümleri her zaman üreticinin resmi sistemiyle veya başka uygun bir yöntemle doğrulayın.

## İndir

[Güncel sürümü indir](../../README.md#download) · [Gecelik derlemeler](https://github.com/ctqvva/JugglucoNG/releases?q=nightly-&expanded=true) · [Obtainium'a ekle](https://apps.obtainium.imranr.dev/redirect?r=obtainium://add/https://github.com/ctqvva/JugglucoNG)

<sub>Android 8.0 veya üzeri</sub>

<details>
<summary>Kurulum ve diğer sürümler</summary>

İndirdiğiniz APK dosyasını telefonunuzda açın. Android sorarsa kullandığınız tarayıcının veya dosya yöneticisinin uygulama yüklemesine izin verin. Güncellemeden önce ayarları ve verileri yedekleyin; mevcut kurulumunuz doğru APK ile güncellenir.

| İndirilecek sürüm | Kullanım amacı |
| --- | --- |
| **Android telefon** | Standart telefon uygulaması; çoğu kullanıcı için doğru seçim |
| Wear OS | Wear OS işletim sistemli saat |
| Telefon DUB | Kendi verilerini tutan ikinci telefon uygulaması |
| Wear OS DUB | Saatte buna karşılık gelen ayrı uygulama |

Standart ve DUB kurulumlarını kendilerine uygun APK ile güncelleyin. Saat APK'ları saatin üzerine kurulur. [Gecelik derlemeler](https://github.com/ctqvva/JugglucoNG/releases?q=nightly-&expanded=true), main dalındaki son değişikliklerden üretilen test sürümleridir; standart telefon için adı `-phone.apk` ile biten dosyayı seçin.

Eski sürümler için [tüm sürümlere](https://github.com/ctqvva/JugglucoNG/releases) göz atın.

## APK doğrulama

AppVerifier veya benzeri araçlarla resmi APK'ların özgünlüğünü doğrulamak için şu SHA-256 imza sertifikası parmak izini kullanın:
`271de68a9057913f7030ae8959e43ebdb92007bd04bfe11b67c9ca4a072eff7e`

Telefon derlemeleri için [APK başına sağlama toplamları](https://github.com/ctqvva/JugglucoNG/releases/latest/download/update-manifest.json) da mevcuttur.
</details>

![Glucy ana ekranı, istatistikler, sensör yönetimi ve ayarlar](../screenshots/glucy-screens.png)

## Desteklenen sensörler

- Abbott FreeStyle Libre, Libre 2 / 2 Plus / 3 / 3 Plus
- Dexcom G7 / ONE+ / Flex
- Roche Accu-Chek SmartGuide
- i-SENS CareSens Air
- Sibionics GS1 (EU, Chinese, Hematonix) / GS1 Pro / GS3 (China) / Sibionics 2
- MicroTech AiDex X / LinX / Vista / Smart / Lumi
- Sinocare iCan i3 / i6
- Yuwell Anytime CT3 / CT4 / CT5
- Glutec MQ RGMS-30 / V3
- Ottai M8 / X1 (SyAi)
- Medtrum TouchCare Nano (MD3658)

Abbott Lingo uyumlu bir kimlik dosyası gerektirir.

Her sensöre yönelik destek topluluk tarafından geliştirilir. Üreticiler donanım yazılımını, protokolleri veya çevrimiçi hizmetlerini güncelledikçe destek değişebilir veya çalışmayı bırakabilir.

## Özellikler

**Glikoz gösterimi.** Eğilim oku, değişim miktarı ve ölçüm geçmişi bulunan Material 3 çoklu sensör ana ekranı; seçilen zaman aralıklarını hatırlayan istatistikler (hedef aralıkta geçirilen süre, GMI, AGP yüzdelik grafikleri, dışa aktarılabilir raporlar); bildirim panelinde grafikler; sürekli açık ekran; yüzen gösterim; ana ekran widget'ları ve otomatik koyu mod.

**Alarmlar.** Özelleştirilebilir alarm sistemi: zaman aralıkları ve epizotlar içeren düşük/yüksek glikoz alarmları, değişim hızı alarmları (hızlı düşüş/yükseliş), ayarlanabilir eşiklerde sensörün kullanım süresinin dolmasına ilişkin uyarılar, sinyal kaybı ve tahmin alarmları, takipçi alarmları. Alarmlar sesli okunabilir (TTS), geciktirilebilir veya önce titreşimle bildirilebilir; bildirimin iletilememesi alarmın sessizce tüketilmesine yol açmaz.

**Günlük ve insülin.** Öğün eğrileri içeren gıda veri tabanı, doz hesaplayıcı, aktif insülin (IOB/eIOB) ve aktif karbonhidrat (COB) takibi, AAPS üzerinden tedavi kayıtlarını alma, Nightscout ile tedavi senkronizasyonu ve hızlı kayıt ekleme.

**Tahmin.** Ayarlanabilir model profilleriyle glikoz, insülin ve öğünlerin cihaz üzerinde tahmine dayalı simülasyonu.

**Nightscout.** Ölçümleri ve tedavi kayıtlarını yükleme, uzak bir siteyi takip etme ve her iki rolde de `devicestatus` üzerinden IOB/eIOB/COB alışverişi (isteğe bağlı). Uzun etkili insülin kayıtları desteklenir.

**Veriler.** Sensörden bağımsız, içe/dışa aktarma destekleyen yerel veri tabanı; Juggluco TSV çıktısını doğrudan içe aktarma; ayarları dışa aktarma; mevcut verileri değiştirmeden kalibrasyon dışa aktarma. Grafik ve tablo görünümleriyle sensör başına kalibrasyon modelleri.

**Paylaşım ve entegrasyonlar.** Yerel ağ veya internet üzerinden [uygulamayı başka bir telefona klonlama](../clone.md) (ICE/TURN, hesap gerekmez); diğer uygulamalar ve saat kadranları için `glucodata` tarzında yayınlar; Health Connect; Pebble; ölçümleri sohbet botlarına, acil SMS'e veya herhangi bir webhook'a gönderen bir [giden veri API'si](../outbound-api.md).

## Derleme

Gereksinimler: JDK 21, NDK ve CMake içeren Android SDK ve libjuice alt modülü:

```sh
git submodule update --init

./gradlew :Common:assembleMobileDebug --no-daemon
./gradlew :Common:assembleMobileRelease --no-daemon
```

Kullanıcıya gösterilen yeni metinler `Common/src/main/res/values/strings.xml` dosyasına ve tüm `values-*` yerel ayarlarına eklenir.

Derleme yardımcıları [scripts/](../../scripts/README.md), geliştirici araçları `tools/`, belge görselleri `docs/assets/` dizinindedir. Eski kök dizin dosyaları [tools/archive/root-cleanup/](../../tools/archive/root-cleanup/README.md) altında saklanır.

## Topluluk

[Web sitesi](https://glucy.org/) · [Discord](https://discord.gg/bmc22btqjP) · [Telegram](https://t.me/glucyorg)

## Sürüm geçmişi

Her Alpha derlemesinin değişiklik günlüğü için [Sürümler sayfasına](https://github.com/ctqvva/JugglucoNG/releases) bakın.

## Lisans ve katkıda bulunanlar

GPL-3.0 (bkz. [LICENSE.txt](../../LICENSE.txt)). Jaap Korthals Altes'in [Juggluco](https://github.com/j-kaltes/Juggluco) projesinden çatallanmıştır. [ctqvva](https://github.com/ctqvva) tarafından topluluğun katkılarıyla geliştirilmiştir.

**Sorumluluk reddi:** Bu yazılım, yürürlükteki yasaların izin verdiği en geniş ölçüde, herhangi bir garanti olmaksızın **"olduğu gibi"** sunulur. Glucy deneysel bir yazılımdır ve **tıbbi cihaz değildir**. Yazarlar ve katkıda bulunanlar yazılımın doğruluğu, güvenilirliği, kullanılabilirliği veya belirli bir amaca uygunluğu konusunda hiçbir garanti vermez. Tedavi kararı vermeden önce klinik açıdan önemli ölçümleri her zaman üreticinin resmi sistemiyle veya başka uygun bir yöntemle doğrulayın.
