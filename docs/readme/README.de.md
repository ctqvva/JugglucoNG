<img alt="Glucy" src="../brand/lockup.svg" width="360">

**Glucy (ehemals JugglucoNG)** ist eine Open-Source-App zur kontinuierlichen Glukosemessung für Android und Wear OS.

<sub>[English](../../README.md) · [Беларуская](README.be.md) · [中文](README.zh.md) · **Deutsch** · [Español](README.es.md) · [Français](README.fr.md) · [Magyar](README.hu.md) · [Italiano](README.it.md) · [Монгол](README.mn.md) · [Nederlands](README.nl.md) · [Polski](README.pl.md) · [Português](README.pt.md) · [Português (Brasil)](README.pt-BR.md) · [Русский](README.ru.md) · [Slovenčina](README.sk.md) · [Soomaali](README.so.md) · [Svenska](README.sv.md) · [Türkçe](README.tr.md) · [Українська](README.uk.md)</sub>

> [!WARNING]
> **Experimentelle Software – kein Medizinprodukt.**
>
> Glucy kann Fehler enthalten und falsche, verspätete oder fehlende Daten anzeigen. Verwenden Sie die App nicht als alleinige Grundlage für Behandlung, Insulindosierung, Diagnosen oder andere medizinische Entscheidungen. Überprüfen Sie klinisch relevante Messwerte stets mit dem offiziellen System des Herstellers oder einer anderen geeigneten Methode.

## Download

[Zum aktuellen Download](../../README.md#download) · [Nächtliche Builds](https://github.com/ctqvva/JugglucoNG/releases?q=nightly-&expanded=true) · [Glucy zu Obtainium hinzufügen](https://apps.obtainium.imranr.dev/redirect?r=obtainium://add/https://github.com/ctqvva/JugglucoNG)

Android 8.0 oder neuer. Im Downloadbereich stehen auch Versionshinweise und die Varianten für Wear OS und DUB zur Verfügung.

<details>
<summary>Installation und weitere Versionen</summary>

Öffnen Sie die heruntergeladene APK auf dem Smartphone. Falls Android danach fragt, erlauben Sie die Installation über den verwendeten Browser oder Dateimanager. Sichern Sie vor dem Update Einstellungen und Daten; die passende APK aktualisiert die bestehende Installation.

| Variante | Verwendungszweck |
| --- | --- |
| **Android-Smartphone** | Standard-App für das Smartphone; für die meisten Nutzer die richtige Wahl |
| Wear OS | Smartwatch mit Wear OS |
| Smartphone DUB | Zweite Smartphone-App mit eigenen Daten |
| Wear OS DUB | Passende separate App auf einer Wear-OS-Uhr |

Standard- und DUB-Installationen werden mit der jeweils passenden APK aktualisiert. APKs für die Uhr werden auf der Uhr installiert. [Nightlies](https://github.com/ctqvva/JugglucoNG/releases?q=nightly-&expanded=true) sind Testversionen mit den neuesten Änderungen des Hauptentwicklungszweigs; für die Standard-App auf dem Smartphone wählen Sie die Datei mit der Endung `-phone.apk`.

Ältere Versionen finden Sie unter [alle Releases](https://github.com/ctqvva/JugglucoNG/releases).

### APK-Verifizierung

Mit AppVerifier oder ähnlichen Tools können Sie die Echtheit offizieller APKs anhand dieses SHA-256-Fingerabdrucks des Signaturzertifikats überprüfen:
`271de68a9057913f7030ae8959e43ebdb92007bd04bfe11b67c9ca4a072eff7e`

Für Smartphone-Builds gibt es auch [Prüfsummen der einzelnen APKs](https://github.com/ctqvva/JugglucoNG/releases/latest/download/update-manifest.json).
</details>

![Glucy: Übersicht, Statistik, Sensorverwaltung und Einstellungen](../screenshots/glucy-screens.png)

## Unterstützte Sensoren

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

Abbott Lingo benötigt eine kompatible Identitätsdatei.

Die Unterstützung der einzelnen Sensoren wird von der Community entwickelt und kann sich ändern oder ausfallen, wenn Hersteller Firmware, Protokolle oder Onlinedienste aktualisieren.

## Funktionen

**Glukoseanzeige.** Material-3-Übersicht für mehrere Sensoren mit Trendpfeil, Wertänderung und Messwertverlauf; Statistik (Zeit im Zielbereich, GMI, AGP-Perzentilansichten, exportierbare Berichte) mit dauerhaft gespeicherten Zeiträumen; Diagramme im Benachrichtigungsbereich; Always-on-Display; schwebende Anzeige; Startbildschirm-Widgets; automatischer Dunkelmodus.

**Alarme.** Konfigurierbares Alarmsystem: niedrige und hohe Werte mit Zeiträumen und Episoden, Änderungsratenalarme (schnelles Sinken/Steigen), Sensorablaufwarnungen mit einstellbaren Schwellen, Signalverlust- und Prognosealarme sowie Alarme für Mitlesende. Alarme können per Sprachausgabe (TTS), verzögert oder zunächst durch Vibration erfolgen. Ein fehlgeschlagener Zustellversuch verwirft den Alarm nicht unbemerkt.

**Tagebuch und Insulin.** Lebensmitteldatenbank mit Mahlzeitenkurven, Dosisrechner, Verfolgung von aktivem Insulin (IOB/eIOB) und noch wirksamen Kohlenhydraten (COB), Übernahme von Behandlungsdaten aus AAPS, Synchronisation mit Nightscout und Schnelleinträge.

**Prognose.** Vorhersagesimulation von Glukose, Insulin und Mahlzeiten auf dem Gerät mit konfigurierbaren Modellprofilen.

**Nightscout.** Messwerte und Behandlungen hochladen, eine entfernte Instanz verfolgen und IOB/eIOB/COB in beiden Rollen über `devicestatus` austauschen (optional). Einträge für lang wirkendes Insulin werden unterstützt.

**Daten.** Sensorunabhängige lokale Datenbank mit Export und Import, direkter Import der Juggluco-TSV-Exporte, Export von Einstellungen und nicht destruktive Kalibrierungsexporte. Sensorspezifische Kalibrierungsmodelle mit Diagramm- und Tabellenansichten.

**Freigabe und Integrationen.** [App auf ein anderes Smartphone klonen](../clone.md) über LAN oder Internet (ICE/TURN, kein Konto erforderlich); Broadcasts im `glucodata`-Stil für andere Apps und Zifferblätter; Health Connect; Pebble; eine [ausgehende API](../outbound-api.md) zur Übermittlung von Messwerten an Chatbots, Notfall-SMS oder beliebige Webhooks.

## Build erstellen

Voraussetzungen: JDK 21, Android SDK mit NDK und CMake sowie das Submodul libjuice:

```sh
git submodule update --init

./gradlew :Common:assembleMobileDebug --no-daemon
./gradlew :Common:assembleMobileRelease --no-daemon
```

Neue benutzerseitige Texte gehören in `Common/src/main/res/values/strings.xml` und in alle Sprachverzeichnisse `values-*`.

Build-Hilfen liegen in [scripts/](../../scripts/README.md), Entwicklerwerkzeuge in `tools/` und Dokumentationsbilder in `docs/assets/`. Frühere Dateien aus dem Stammverzeichnis sind in [tools/archive/root-cleanup/](../../tools/archive/root-cleanup/README.md) archiviert.

## Community

[Website](https://glucy.org/) · [Discord](https://discord.gg/bmc22btqjP) · [Telegram](https://t.me/glucyorg)

## Versionsverlauf

Die Änderungen zu jeder Alpha-Version finden Sie auf der [Release-Seite](https://github.com/ctqvva/JugglucoNG/releases).

## Lizenz und Danksagung

GPL-3.0 (siehe [LICENSE.txt](../../LICENSE.txt)). Abspaltung von [Juggluco](https://github.com/j-kaltes/Juggluco) von Jaap Korthals Altes. Entwickelt von [ctqvva](https://github.com/ctqvva) mit Beiträgen der Community.

**Haftungsausschluss:** Diese Software wird im größtmöglichen gesetzlich zulässigen Umfang **„wie besehen“** und ohne jegliche ausdrückliche oder stillschweigende Gewährleistung bereitgestellt. Glucy ist experimentelle Software und **kein Medizinprodukt**. Die Autoren und Mitwirkenden übernehmen keine Garantie für Genauigkeit, Zuverlässigkeit, Verfügbarkeit oder Eignung für einen bestimmten Zweck. Überprüfen Sie klinisch relevante Messwerte stets mit dem offiziellen System des Herstellers oder einer anderen geeigneten Methode, bevor Sie Behandlungsentscheidungen treffen.
