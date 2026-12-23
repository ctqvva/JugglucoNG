<img alt="Glucy" src="../brand/lockup.svg" width="360">

**A Glucy (korábban JugglucoNG)** egy nyílt forráskódú, folyamatos glükózmonitorozásra szolgáló alkalmazás Androidra és Wear OS-re.

<sub>[English](../../README.md) · [Беларуская](README.be.md) · [中文](README.zh.md) · [Deutsch](README.de.md) · [Español](README.es.md) · [Français](README.fr.md) · **Magyar** · [Italiano](README.it.md) · [Монгол](README.mn.md) · [Nederlands](README.nl.md) · [Polski](README.pl.md) · [Português](README.pt.md) · [Português (Brasil)](README.pt-BR.md) · [Русский](README.ru.md) · [Slovenčina](README.sk.md) · [Soomaali](README.so.md) · [Svenska](README.sv.md) · [Türkçe](README.tr.md) · [Українська](README.uk.md)</sub>

> [!WARNING]
> **Kísérleti szoftver — nem orvostechnikai eszköz.**
>
> A Glucy hibákat tartalmazhat, és pontatlan vagy késleltetett adatokat jeleníthet meg, illetve előfordulhat, hogy egyáltalán nem jelenít meg adatokat. Ne hagyatkozzon kizárólag erre az alkalmazásra a kezelés, az inzulinadagolás, a diagnózis vagy más orvosi döntés során. A klinikailag jelentős értékeket mindig ellenőrizze a gyártó hivatalos rendszerével vagy más megfelelő módszerrel.

## Letöltés

**[Aktuális verzió letöltése](../../README.md#download)** · [Éjszakai buildek](https://github.com/ctqvva/JugglucoNG/releases?q=nightly-&expanded=true) · [Glucy hozzáadása az Obtainiumhoz](https://apps.obtainium.imranr.dev/redirect?r=obtainium://add/https://github.com/ctqvva/JugglucoNG)

Android 8.0 vagy újabb · [Kiadási megjegyzések](https://github.com/ctqvva/JugglucoNG/releases)

<details>
<summary>Telepítés és egyéb verziók</summary>

Nyissa meg a letöltött APK-t a telefonon. Ha az Android engedélyt kér, engedélyezze a telepítést a használt böngészőből vagy fájlkezelőből. Frissítés előtt készítsen biztonsági másolatot a beállításokról és az adatokról; a megfelelő APK frissíti a meglévő telepítést.

- **Android (telefon)** — a szokásos telefonos alkalmazás, a legtöbb felhasználó számára megfelelő választás.
- **Wear OS** — Wear OS órára készült alkalmazás.
- **Phone DUB** — második telefonos alkalmazás saját adatokkal.
- **Wear OS DUB** — a megfelelő különálló alkalmazás Wear OS órára.

A szokásos és a DUB-változatok a hozzájuk tartozó APK-val frissíthetők. Az órához való APK-t az órára kell telepíteni. Az [éjszakai buildek](https://github.com/ctqvva/JugglucoNG/releases?q=nightly-&expanded=true) a fő ág legfrissebb változásainak tesztverziói; a szokásos telefonos alkalmazáshoz a `-phone.apk` végződésű fájlt válassza. A régebbi verziók az [összes kiadás](https://github.com/ctqvva/JugglucoNG/releases) között találhatók.

## Az APK ellenőrzése

A hivatalos APK-k hitelességének AppVerifierrel vagy hasonló eszközzel történő ellenőrzéséhez használja az aláíró tanúsítvány következő SHA-256-ujjlenyomatát:
`271de68a9057913f7030ae8959e43ebdb92007bd04bfe11b67c9ca4a072eff7e`

A telefonra készült buildekhez az [egyes APK-k ellenőrzőösszegei](https://github.com/ctqvva/JugglucoNG/releases/latest/download/update-manifest.json) is elérhetők.
</details>

![A Glucy kezdőképernyője, statisztikái, szenzorkezelése és beállításai](../screenshots/glucy-screens.png)

## Támogatott szenzorok

- Abbott FreeStyle Libre, Libre 2 / 2 Plus / 3 / 3 Plus
- Dexcom G7 / ONE+ / Flex
- Roche Accu-Chek SmartGuide
- i-SENS CareSens Air
- Sibionics GS1 (EU, kínai, Hematonix) / GS1 Pro / GS3 (Kína) / Sibionics 2
- MicroTech AiDex X / LinX / Vista / Smart / Lumi
- Sinocare iCan i3 / i6
- Yuwell Anytime CT3 / CT4 / CT5
- Glutec MQ RGMS-30 / V3
- Ottai M8 / X1 (SyAi)
- Medtrum TouchCare Nano (MD3658)

Az Abbott Lingo kompatibilis azonosítófájlt igényel.

Az egyes szenzorok támogatását a közösség fejleszti; a támogatás változhat vagy megszűnhet, ha a gyártók frissítik a firmware-t, a protokollokat vagy az online szolgáltatásokat.

## Funkciók

**Glükóz megjelenítése.** Material 3 irányítópult több szenzorral, trendnyíllal, deltával és mérési előzményekkel; statisztikák (céltartományban töltött idő, GMI, AGP-percentilisnézetek, exportálható jelentések) megjegyzett időtartományokkal; diagramok az értesítési sávban; mindig bekapcsolt kijelző; lebegő kijelzés; kezdőképernyős widgetek; automatikus sötét mód.

**Riasztások.** Saját riasztási rendszer alacsony/magas glükózszinthez időtartományokkal és epizódokkal, gyors csökkenéshez/emelkedéshez, a szenzor lejáratához beállítható küszöbértékekkel, jelvesztéshez, előrejelzéshez és követőkhöz. A riasztások felolvashatók (TTS), késleltethetők vagy rezgéssel kezdődhetnek; az eredménytelen kézbesítés nem okozza a riasztás észrevétlen elmaradását.

**Napló és inzulin.** Élelmiszer-adatbázis az étkezések felszívódási görbéivel, dóziskalkulátor, aktív inzulin (IOB/eIOB) és szénhidrát (COB) nyomon követése, kezelési bejegyzések átvétele az AAPS-ből, szinkronizálása a Nightscouttal, gyors bejegyzésfelvétel.

**Előrejelzés.** A glükóz, az inzulin és az étkezések előrejelző szimulációja az eszközön, állítható modellprofilokkal.

**Nightscout.** Mérési és kezelési adatok feltöltése, távoli webhely követése, valamint IOB/eIOB/COB adatcsere a `devicestatus` segítségével mindkét szerepben (engedélyezés esetén). A hosszú hatású inzulin bejegyzései is támogatottak.

**Adatok.** Szenzortól független helyi adatbázis exportálással és importálással; a Juggluco TSV-exportjának közvetlen importálása, beállítások exportja és nem destruktív kalibrációexport. Szenzoronkénti kalibrációs modellek diagram- és táblázatnézetekkel.

**Megosztás és integrációk.** [Az alkalmazás klónozása másik telefonra](../clone.md) helyi hálózaton vagy interneten keresztül (ICE/TURN, fiók nélkül); `glucodata` jellegű üzenetszórás más alkalmazásoknak és óralapoknak; Health Connect; Pebble; [kimenő API](../outbound-api.md), amely méréseket továbbít chatbotoknak, vészhelyzeti SMS-ekben vagy tetszőleges webhookra.

## Fordítás

Követelmények: JDK 21, Android SDK NDK-val és CMake-kel, valamint a libjuice almodul:

```sh
git submodule update --init

./gradlew :Common:assembleMobileDebug --no-daemon
./gradlew :Common:assembleMobileRelease --no-daemon
```

Az új felhasználói felületi szövegek a `Common/src/main/res/values/strings.xml` fájlba és minden `values-*` nyelvi változatba kerülnek.

A buildet segítő szkriptek a [scripts/](../../scripts/README.md), a fejlesztői eszközök a `tools/`, a dokumentáció képei pedig a `docs/assets/` könyvtárban találhatók. A gyökérkönyvtár korábbi fájljai a [tools/archive/root-cleanup/](../../tools/archive/root-cleanup/README.md) alatt vannak megőrizve.

## Közösség

[Weboldal](https://glucy.org/) · [Discord](https://discord.gg/bmc22btqjP) · [Telegram](https://t.me/glucyorg)

## Verzióelőzmények

Az egyes Alpha-buildek változáslistáját a [kiadások oldalán](https://github.com/ctqvva/JugglucoNG/releases) találja.

## Licenc és közreműködők

GPL-3.0 (lásd: [LICENSE.txt](../../LICENSE.txt)). Jaap Korthals Altes [Juggluco](https://github.com/j-kaltes/Juggluco) projektjének forkja. Fejlesztője [ctqvva](https://github.com/ctqvva), a közösség közreműködésével.

**Felelősség kizárása:** A szoftvert **„jelen állapotában”** biztosítjuk, bármiféle garancia nélkül, a jogszabályok által megengedett legteljesebb mértékben. A Glucy kísérleti szoftver, és **nem orvostechnikai eszköz**. A szerzők és a közreműködők nem garantálják a pontosságát, megbízhatóságát, elérhetőségét vagy bármely célra való alkalmasságát. A kezelési döntések meghozatala előtt mindig ellenőrizze a klinikailag jelentős értékeket a gyártó hivatalos rendszerével vagy más megfelelő módszerrel.
