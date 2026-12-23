<img alt="Glucy" src="../brand/lockup.svg" width="360">

**Glucy (dawniej JugglucoNG)** to aplikacja o otwartym kodzie źródłowym do ciągłego monitorowania glukozy na Androidzie i Wear OS.

<sub>[English](../../README.md) · [Беларуская](README.be.md) · [中文](README.zh.md) · [Deutsch](README.de.md) · [Español](README.es.md) · [Français](README.fr.md) · [Magyar](README.hu.md) · [Italiano](README.it.md) · [Монгол](README.mn.md) · [Nederlands](README.nl.md) · **Polski** · [Português](README.pt.md) · [Português (Brasil)](README.pt-BR.md) · [Русский](README.ru.md) · [Slovenčina](README.sk.md) · [Soomaali](README.so.md) · [Svenska](README.sv.md) · [Türkçe](README.tr.md) · [Українська](README.uk.md)</sub>

> [!WARNING]
> **Oprogramowanie eksperymentalne — nie jest wyrobem medycznym.**
>
> Glucy może zawierać błędy i wyświetlać nieprawidłowe lub opóźnione dane, a także nie wyświetlać ich wcale. Nie należy opierać leczenia, dawkowania insuliny, diagnozy ani innych decyzji medycznych wyłącznie na tej aplikacji. Zawsze weryfikuj klinicznie istotne odczyty za pomocą oficjalnego systemu producenta lub innej odpowiedniej metody.

## Pobieranie

**[Pobierz aktualną wersję](../../README.md#download)** · [Kompilacje nocne](https://github.com/ctqvva/JugglucoNG/releases?q=nightly-&expanded=true) · [Dodaj Glucy do Obtainium](https://apps.obtainium.imranr.dev/redirect?r=obtainium://add/https://github.com/ctqvva/JugglucoNG)

Android 8.0 lub nowszy · [Informacje o wydaniach](https://github.com/ctqvva/JugglucoNG/releases)

<details>
<summary>Instalacja i pozostałe wersje</summary>

Otwórz pobrany plik APK na telefonie. Jeśli Android o to poprosi, zezwól na instalowanie z użytej przeglądarki lub menedżera plików. Przed aktualizacją utwórz kopię zapasową ustawień i danych; odpowiedni APK zaktualizuje istniejącą instalację.

- **Android (telefon)** — standardowa aplikacja na telefon, odpowiednia dla większości użytkowników.
- **Wear OS** — aplikacja na zegarek Wear OS.
- **Phone DUB** — druga aplikacja na telefon z własnymi danymi.
- **Wear OS DUB** — odpowiadająca jej osobna aplikacja na zegarek Wear OS.

Wersje standardowe i DUB aktualizuje się za pomocą odpowiednich APK. Pliki APK dla zegarków instaluje się na zegarku. [Kompilacje nocne](https://github.com/ctqvva/JugglucoNG/releases?q=nightly-&expanded=true) to testowe kompilacje najnowszych zmian głównej gałęzi; dla standardowego telefonu wybierz plik z końcówką `-phone.apk`. Starsze wersje znajdziesz na stronie [wszystkich wydań](https://github.com/ctqvva/JugglucoNG/releases).

## Weryfikacja APK

Aby zweryfikować autentyczność oficjalnych plików APK przy użyciu AppVerifier lub podobnych narzędzi, użyj następującego odcisku certyfikatu podpisu SHA-256:
`271de68a9057913f7030ae8959e43ebdb92007bd04bfe11b67c9ca4a072eff7e`

Dla wersji telefonicznych dostępne są również [sumy kontrolne poszczególnych APK](https://github.com/ctqvva/JugglucoNG/releases/latest/download/update-manifest.json).
</details>

![Ekran główny, statystyki, zarządzanie sensorami i ustawienia Glucy](../screenshots/glucy-screens.png)

## Obsługiwane sensory

- Abbott FreeStyle Libre, Libre 2 / 2 Plus / 3 / 3 Plus
- Dexcom G7 / ONE+ / Flex
- Roche Accu-Chek SmartGuide
- i-SENS CareSens Air
- Sibionics GS1 (UE, Chiny, Hematonix) / GS1 Pro / GS3 (Chiny) / Sibionics 2
- MicroTech AiDex X / LinX / Vista / Smart / Lumi
- Sinocare iCan i3 / i6
- Yuwell Anytime CT3 / CT4 / CT5
- Glutec MQ RGMS-30 / V3
- Ottai M8 / X1 (SyAi)
- Medtrum TouchCare Nano (MD3658)

Abbott Lingo wymaga zgodnego pliku identyfikacyjnego.

Obsługa poszczególnych sensorów jest rozwijana przez społeczność i może się zmienić lub przestać działać, gdy producenci zaktualizują oprogramowanie sprzętowe, protokoły lub usługi online.

## Funkcje

**Wyświetlanie glukozy.** Ekran główny Material 3 obsługujący wiele sensorów, strzałkę trendu, deltę i historię odczytów; statystyki (czas w zakresie, GMI, widoki percentyli AGP, raporty do eksportu) z zapamiętywaniem zakresów czasowych; wykresy w panelu powiadomień; zawsze włączony ekran; pływająca nakładka; widżety ekranu głównego; automatyczny tryb ciemny.

**Alarmy.** Własny mechanizm alarmów niskiej/wysokiej glukozy z przedziałami czasowymi i epizodami, szybkim spadkiem/wzrostem, końcem pracy sensora z konfigurowalnymi progami, utratą sygnału, prognozami i alarmami dla obserwatorów. Alarmy mogą być odczytywane głosowo (TTS), opóźnione lub zaczynać się od wibracji; nieudane doręczenie nie powoduje cichego pominięcia alarmu.

**Dziennik i insulina.** Baza żywności z krzywymi wchłaniania posiłków, kalkulator dawek, śledzenie aktywnej insuliny (IOB/eIOB) oraz węglowodanów (COB), pobieranie wpisów leczenia z AAPS, synchronizacja leczenia z Nightscout i szybkie dodawanie wpisów.

**Prognozowanie.** Symulacja glukozy, insuliny i posiłków na urządzeniu, z konfigurowalnymi profilami modelu.

**Nightscout.** Przesyłanie odczytów i wpisów leczenia, obserwowanie zdalnej witryny oraz wymiana IOB/eIOB/COB przez `devicestatus` w obu rolach (opcjonalnie). Obsługiwane są wpisy dotyczące insuliny długodziałającej.

**Dane.** Lokalna baza niezależna od sensora z eksportem i importem, bezpośredni import plików TSV wyeksportowanych z Juggluco, eksport ustawień i niedestrukcyjny eksport kalibracji. Modele kalibracji dla poszczególnych sensorów z widokami wykresów i tabel.

**Udostępnianie i integracje.** [Klonowanie aplikacji na inny telefon](../clone.md) przez LAN lub internet (ICE/TURN, bez konta); rozgłaszanie w stylu `glucodata` dla innych aplikacji i tarcz zegarka; Health Connect; Pebble; [wychodzące API](../outbound-api.md) przekazujące odczyty do chatbotów, awaryjnych SMS-ów lub dowolnego webhooka.

## Kompilacja

Wymagania: JDK 21, Android SDK z NDK i CMake oraz podmoduł libjuice:

```sh
git submodule update --init

./gradlew :Common:assembleMobileDebug --no-daemon
./gradlew :Common:assembleMobileRelease --no-daemon
```

Nowe teksty interfejsu należy umieszczać w `Common/src/main/res/values/strings.xml` i we wszystkich wersjach językowych `values-*`.

Skrypty pomocnicze kompilacji znajdują się w [scripts/](../../scripts/README.md), narzędzia deweloperskie w `tools/`, a obrazy dokumentacji w `docs/assets/`. Historyczne pliki z katalogu głównego są zachowane w [tools/archive/root-cleanup/](../../tools/archive/root-cleanup/README.md).

## Społeczność

[Witryna](https://glucy.org/) · [Discord](https://discord.gg/bmc22btqjP) · [Telegram](https://t.me/glucyorg)

## Historia wersji

Listę zmian każdej kompilacji Alpha można znaleźć na [stronie wydań](https://github.com/ctqvva/JugglucoNG/releases).

## Licencja i autorzy

GPL-3.0 (zob. [LICENSE.txt](../../LICENSE.txt)). Fork projektu [Juggluco](https://github.com/j-kaltes/Juggluco) autorstwa Jaap Korthals Altesa. Rozwijany przez [ctqvva](https://github.com/ctqvva) z udziałem społeczności.

**Zastrzeżenie:** oprogramowanie jest udostępniane **„takie, jakie jest”**, bez jakichkolwiek gwarancji, w maksymalnym zakresie dopuszczonym przez obowiązujące przepisy. Glucy to oprogramowanie eksperymentalne, **nie jest wyrobem medycznym**. Autorzy i współtwórcy nie zapewniają jego dokładności, niezawodności, dostępności ani przydatności do jakiegokolwiek celu. Przed podjęciem decyzji dotyczących leczenia zawsze weryfikuj klinicznie istotne odczyty za pomocą oficjalnego systemu producenta lub innej odpowiedniej metody.
