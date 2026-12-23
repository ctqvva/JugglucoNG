<img alt="Glucy" src="../brand/lockup.svg" width="360">

**Glucy (voorheen JugglucoNG)** is een opensource-app voor continue glucosemonitoring op Android en Wear OS.

<sub>[English](../../README.md) · [Беларуская](README.be.md) · [中文](README.zh.md) · [Deutsch](README.de.md) · [Español](README.es.md) · [Français](README.fr.md) · [Magyar](README.hu.md) · [Italiano](README.it.md) · [Монгол](README.mn.md) · **Nederlands** · [Polski](README.pl.md) · [Português](README.pt.md) · [Português (Brasil)](README.pt-BR.md) · [Русский](README.ru.md) · [Slovenčina](README.sk.md) · [Soomaali](README.so.md) · [Svenska](README.sv.md) · [Türkçe](README.tr.md) · [Українська](README.uk.md)</sub>

> [!WARNING]
> **Experimentele software: geen medisch hulpmiddel.**
>
> Glucy kan fouten bevatten en onjuiste, vertraagde of ontbrekende gegevens weergeven. Vertrouw niet uitsluitend op de app voor behandeling, insulinedosering, diagnose of andere medische beslissingen. Controleer klinisch relevante metingen altijd via het officiële systeem van de fabrikant of een andere geschikte methode.

## Downloaden

[Download de huidige versie](../../README.md#download) · [Nightly-builds](https://github.com/ctqvva/JugglucoNG/releases?q=nightly-&expanded=true) · [Glucy toevoegen aan Obtainium](https://apps.obtainium.imranr.dev/redirect?r=obtainium://add/https://github.com/ctqvva/JugglucoNG)

Android 8.0 of hoger. In het downloadgedeelte vind je ook de release-opmerkingen en de Wear OS- en DUB-varianten.

<details>
<summary>Installatie en andere versies</summary>

Open de gedownloade APK op je telefoon. Geef indien Android daarom vraagt toestemming voor installatie vanuit de browser of bestandsbeheerder die je hebt gebruikt. Maak voor een update een back-up van je instellingen en gegevens; de bijbehorende APK werkt je bestaande installatie bij.

| Variant | Gebruik |
| --- | --- |
| **Android-telefoon** | De standaardapp voor de telefoon; de juiste keuze voor de meeste gebruikers |
| Wear OS | Een Wear OS-horloge |
| Telefoon DUB | Een tweede telefoonapp met eigen gegevens |
| Wear OS DUB | De bijbehorende aparte app op een Wear OS-horloge |

Standaard- en DUB-installaties worden met hun bijbehorende APK bijgewerkt. APK's voor het horloge installeer je op het horloge zelf. [Nightlies](https://github.com/ctqvva/JugglucoNG/releases?q=nightly-&expanded=true) zijn testversies met recente wijzigingen uit de hoofdbranch; kies voor de standaardapp op de telefoon het bestand dat eindigt op `-phone.apk`.

Bekijk [alle releases](https://github.com/ctqvva/JugglucoNG/releases) voor oudere versies.

### APK's verifiëren

Gebruik de volgende SHA-256-vingerafdruk van het ondertekeningscertificaat om met AppVerifier of vergelijkbare tools de echtheid van officiële APK's te verifiëren:
`271de68a9057913f7030ae8959e43ebdb92007bd04bfe11b67c9ca4a072eff7e`

Voor telefoonbuilds zijn ook [controlesommen van afzonderlijke APK's](https://github.com/ctqvva/JugglucoNG/releases/latest/download/update-manifest.json) beschikbaar.
</details>

![Glucy: dashboard, statistieken, sensorbeheer en instellingen](../screenshots/glucy-screens.png)

## Ondersteunde sensoren

- Abbott FreeStyle Libre, Libre 2 / 2 Plus / 3 / 3 Plus
- Dexcom G7 / ONE+ / Flex
- Roche Accu-Chek SmartGuide
- i-SENS CareSens Air
- Sibionics GS1 (EU, China, Hematonix) / GS1 Pro / GS3 (China) / Sibionics 2
- MicroTech AiDex X / LinX / Vista / Smart / Lumi
- Sinocare iCan i3 / i6
- Yuwell Anytime CT3 / CT4 / CT5
- Glutec MQ RGMS-30 / V3
- Ottai M8 / X1 (SyAi)
- Medtrum TouchCare Nano (MD3658)

Voor Abbott Lingo is een compatibel identiteitsbestand nodig.

De community ontwikkelt ondersteuning voor afzonderlijke sensoren. Deze kan veranderen of wegvallen wanneer fabrikanten firmware, protocollen of online diensten bijwerken.

## Functies

**Glucoseweergave.** Material 3-dashboard voor meerdere sensoren met trendpijl, waardeverschil en meetgeschiedenis; statistieken (tijd binnen bereik, GMI, AGP-percentielen en exporteerbare rapporten) met opgeslagen tijdsbereiken; grafieken in het meldingenpaneel; always-on-display; zwevende weergave; widgets voor het startscherm; automatische donkere modus.

**Alarmen.** Aanpasbaar alarmsysteem: laag/hoog met tijdvakken en episodes, alarmen voor de veranderingssnelheid (snel dalend/stijgend), waarschuwingen voor het verlopen van sensoren met instelbare drempels, waarschuwingen voor signaalverlies en voorspellingen en alarmen voor volgers. Alarmen kunnen worden uitgesproken (TTS), vertraagd of eerst als trilling worden gegeven; een mislukte aflevering laat het alarm niet ongemerkt verdwijnen.

**Dagboek en insuline.** Voedingsdatabase met maaltijdcurves, dosiscalculator, bijhouden van actieve insuline (IOB/eIOB) en actieve koolhydraten (COB), ontvangst van behandelgegevens uit AAPS, synchronisatie van behandelingen met Nightscout en snelle invoer.

**Voorspelling.** Voorspellende simulatie van glucose, insuline en maaltijden op het apparaat, met instelbare modelprofielen.

**Nightscout.** Upload metingen en behandelingen, volg een externe site en wissel IOB/eIOB/COB uit via `devicestatus` in beide rollen (optioneel). Invoer van langwerkende insuline wordt ondersteund.

**Gegevens.** Sensoronafhankelijke lokale database met export/import, directe import van Juggluco-TSV-exports, export van instellingen en niet-destructieve export van kalibraties. Kalibratiemodellen per sensor met grafieken en tabellen.

**Delen en integraties.** [Kloon de app naar een andere telefoon](../clone.md) via LAN of internet (ICE/TURN, geen account vereist); broadcasts in `glucodata`-stijl voor andere apps en wijzerplaten; Health Connect; Pebble; een [uitgaande API](../outbound-api.md) die metingen naar chatbots, nood-sms of willekeurige webhooks stuurt.

## Bouwen

Vereisten: JDK 21, Android SDK met NDK en CMake, en de libjuice-submodule:

```sh
git submodule update --init

./gradlew :Common:assembleMobileDebug --no-daemon
./gradlew :Common:assembleMobileRelease --no-daemon
```

Nieuwe zichtbare teksten voor gebruikers worden toegevoegd aan `Common/src/main/res/values/strings.xml` en elke taalvariant `values-*`.

Bouwscripts staan in [scripts/](../../scripts/README.md), ontwikkelaarstools in `tools/` en afbeeldingen voor documentatie in `docs/assets/`. Historische bestanden uit de hoofdmap zijn bewaard in [tools/archive/root-cleanup/](../../tools/archive/root-cleanup/README.md).

## Community

[Website](https://glucy.org/) · [Discord](https://discord.gg/bmc22btqjP) · [Telegram](https://t.me/glucyorg)

## Versiegeschiedenis

Zie de [releases-pagina](https://github.com/ctqvva/JugglucoNG/releases) voor de wijzigingen in elke Alpha-build.

## Licentie en erkenning

GPL-3.0 (zie [LICENSE.txt](../../LICENSE.txt)). Afgeleid van [Juggluco](https://github.com/j-kaltes/Juggluco) door Jaap Korthals Altes. Ontwikkeld door [ctqvva](https://github.com/ctqvva) met bijdragen van de community.

**Disclaimer:** Deze software wordt **'zoals ze is'** geleverd, zonder enige garantie, voor zover de toepasselijke wetgeving dit toestaat. Glucy is experimentele software en **geen medisch hulpmiddel**. De auteurs en bijdragers geven geen garanties over nauwkeurigheid, betrouwbaarheid, beschikbaarheid of geschiktheid voor een bepaald doel. Controleer klinisch relevante metingen altijd via het officiële systeem van de fabrikant of een andere geschikte methode voordat je behandelbeslissingen neemt.
