<img alt="Glucy" src="../brand/lockup.svg" width="360">

**Glucy (tidigare JugglucoNG)** är en app med öppen källkod för kontinuerlig glukosmätning på Android och Wear OS.

<sub>[English](../../README.md) · [Беларуская](README.be.md) · [中文](README.zh.md) · [Deutsch](README.de.md) · [Español](README.es.md) · [Français](README.fr.md) · [Magyar](README.hu.md) · [Italiano](README.it.md) · [Монгол](README.mn.md) · [Nederlands](README.nl.md) · [Polski](README.pl.md) · [Português](README.pt.md) · [Português (Brasil)](README.pt-BR.md) · [Русский](README.ru.md) · [Slovenčina](README.sk.md) · [Soomaali](README.so.md) · **Svenska** · [Türkçe](README.tr.md) · [Українська](README.uk.md)</sub>

> [!WARNING]
> **Experimentell programvara – inte en medicinteknisk produkt.**
>
> Glucy kan innehålla fel och visa felaktiga, fördröjda eller saknade data. Använd inte appen som enda underlag för behandling, insulindosering, diagnos eller andra medicinska beslut. Kontrollera alltid kliniskt betydelsefulla mätvärden med tillverkarens officiella system eller en annan lämplig metod.

## Nedladdning

[Ladda ner aktuell version](../../README.md#download) · [Nightly-versioner](https://github.com/ctqvva/JugglucoNG/releases?q=nightly-&expanded=true) · [Lägg till Glucy i Obtainium](https://apps.obtainium.imranr.dev/redirect?r=obtainium://add/https://github.com/ctqvva/JugglucoNG)

Android 8.0 eller senare. I nedladdningsavsnittet finns även versionsinformation samt Wear OS- och DUB-varianterna.

<details>
<summary>Installation och andra versioner</summary>

Öppna den nedladdade APK-filen på telefonen. Om Android frågar, tillåt installation från webbläsaren eller filhanteraren du använde. Säkerhetskopiera inställningar och data före uppdatering; rätt APK-fil uppdaterar din befintliga installation.

| Variant | Användning |
| --- | --- |
| **Android-telefon** | Standardappen på telefonen; rätt val för de flesta |
| Wear OS | En Wear OS-klocka |
| Telefon DUB | En andra telefonapp med egna data |
| Wear OS DUB | Motsvarande separata app på en Wear OS-klocka |

Standard- och DUB-installationer uppdateras med respektive APK. APK-filer för klockor installeras direkt på klockan. [Nightly-versioner](https://github.com/ctqvva/JugglucoNG/releases?q=nightly-&expanded=true) är testversioner med de senaste ändringarna från huvudgrenen; välj filen som slutar på `-phone.apk` för standardappen på telefonen.

Se [alla utgåvor](https://github.com/ctqvva/JugglucoNG/releases) för äldre versioner.

### Verifiering av APK-filer

För att kontrollera att officiella APK-filer är äkta med AppVerifier eller liknande verktyg, använd följande SHA-256-fingeravtryck för signeringscertifikatet:
`271de68a9057913f7030ae8959e43ebdb92007bd04bfe11b67c9ca4a072eff7e`

[Kontrollsummor för enskilda APK-filer](https://github.com/ctqvva/JugglucoNG/releases/latest/download/update-manifest.json) finns också för telefonversionerna.
</details>

![Glucy: översikt, statistik, sensorhantering och inställningar](../screenshots/glucy-screens.png)

## Sensorer som stöds

- Abbott FreeStyle Libre, Libre 2 / 2 Plus / 3 / 3 Plus
- Dexcom G7 / ONE+ / Flex
- Roche Accu-Chek SmartGuide
- i-SENS CareSens Air
- Sibionics GS1 (EU, Kina, Hematonix) / GS1 Pro / GS3 (Kina) / Sibionics 2
- MicroTech AiDex X / LinX / Vista / Smart / Lumi
- Sinocare iCan i3 / i6
- Yuwell Anytime CT3 / CT4 / CT5
- Glutec MQ RGMS-30 / V3
- Ottai M8 / X1 (SyAi)
- Medtrum TouchCare Nano (MD3658)

Abbott Lingo kräver en kompatibel identitetsfil.

Stöd för enskilda sensorer utvecklas av gemenskapen och kan ändras eller sluta fungera när tillverkarna uppdaterar inbyggd programvara, protokoll eller nättjänster.

## Funktioner

**Visning av glukos.** Material 3-översikt för flera sensorer med trendpil, förändring och mäthistorik; statistik (tid inom målintervallet, GMI, AGP-percentiler, exporterbara rapporter) med sparade tidsintervall; diagram i aviseringspanelen; alltid aktiv skärm; flytande visning; widgetar på startskärmen; automatiskt mörkt läge.

**Larm.** Anpassningsbart larmsystem: låga och höga värden med tidsintervall och episoder, larm vid snabb förändring (snabb sänkning/höjning), varningar vid sensorers utgång med inställbara trösklar, signalförlust, prognos och larm för följare. Larm kan läsas upp (TTS), fördröjas eller börja med vibration; misslyckad leverans gör inte att ett larm försvinner obemärkt.

**Dagbok och insulin.** Livsmedelsdatabas med måltidskurvor, dosberäknare, uppföljning av aktivt insulin (IOB/eIOB) och aktiva kolhydrater (COB), mottagning av behandlingsdata från AAPS, synkronisering av behandlingar med Nightscout och snabbregistrering.

**Prognos.** Prediktiv simulering av glukos, insulin och måltider på enheten, med konfigurerbara modellprofiler.

**Nightscout.** Ladda upp mätningar och behandlingar, följ en fjärransluten instans och utbyt IOB/eIOB/COB via `devicestatus` i båda rollerna (valfritt). Registrering av långverkande insulin stöds.

**Data.** Lokal sensoroberoende databas med export/import, direktimport av Jugglucos TSV-export, export av inställningar och icke-destruktiv export av kalibreringar. Kalibreringsmodeller för varje sensor med diagram- och tabellvyer.

**Delning och integrationer.** [Klona appen till en annan telefon](../clone.md) via LAN eller internet (ICE/TURN, inget konto krävs); utsändningar i `glucodata`-stil för andra appar och urtavlor; Health Connect; Pebble; ett [utgående API](../outbound-api.md) för att skicka mätvärden till chattbotar, nöd-SMS eller valfria webhooks.

## Bygga appen

Krav: JDK 21, Android SDK med NDK och CMake samt undermodulen libjuice:

```sh
git submodule update --init

./gradlew :Common:assembleMobileDebug --no-daemon
./gradlew :Common:assembleMobileRelease --no-daemon
```

Nya användarsynliga texter läggs till i `Common/src/main/res/values/strings.xml` och i varje språkvariant `values-*`.

Bygghjälpmedel finns i [scripts/](../../scripts/README.md), utvecklingsverktyg i `tools/` och dokumentationsbilder i `docs/assets/`. Historiska filer från rotkatalogen har bevarats i [tools/archive/root-cleanup/](../../tools/archive/root-cleanup/README.md).

## Gemenskap

[Webbplats](https://glucy.org/) · [Discord](https://discord.gg/bmc22btqjP) · [Telegram](https://t.me/glucyorg)

## Versionshistorik

Se [utgåvesidan](https://github.com/ctqvva/JugglucoNG/releases) för ändringsloggen för varje Alpha-version.

## Licens och medverkande

GPL-3.0 (se [LICENSE.txt](../../LICENSE.txt)). Förgrening av [Juggluco](https://github.com/j-kaltes/Juggluco) av Jaap Korthals Altes. Utvecklad av [ctqvva](https://github.com/ctqvva) med bidrag från gemenskapen.

**Ansvarsfriskrivning:** Programvaran tillhandahålls **i befintligt skick**, utan garantier av något slag, i den utsträckning som tillämplig lag tillåter. Glucy är experimentell programvara och **inte en medicinteknisk produkt**. Författarna och de medverkande lämnar inga garantier om noggrannhet, tillförlitlighet, tillgänglighet eller lämplighet för ett visst syfte. Kontrollera alltid kliniskt betydelsefulla mätvärden med tillverkarens officiella system eller en annan lämplig metod innan du fattar behandlingsbeslut.
