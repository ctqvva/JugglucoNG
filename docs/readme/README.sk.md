<img alt="Glucy" src="../brand/lockup.svg" width="360">

**Glucy (predtým JugglucoNG)** je aplikácia s otvoreným zdrojovým kódom na kontinuálne monitorovanie glukózy pre Android a Wear OS.

<sub>[English](../../README.md) · [Беларуская](README.be.md) · [中文](README.zh.md) · [Deutsch](README.de.md) · [Español](README.es.md) · [Français](README.fr.md) · [Magyar](README.hu.md) · [Italiano](README.it.md) · [Монгол](README.mn.md) · [Nederlands](README.nl.md) · [Polski](README.pl.md) · [Português](README.pt.md) · [Português (Brasil)](README.pt-BR.md) · [Русский](README.ru.md) · **Slovenčina** · [Soomaali](README.so.md) · [Svenska](README.sv.md) · [Türkçe](README.tr.md) · [Українська](README.uk.md)</sub>

> [!WARNING]
> **Experimentálny softvér — nie je zdravotníckou pomôckou.**
>
> Glucy môže obsahovať chyby a zobrazovať nesprávne alebo oneskorené údaje, prípadne ich nezobrazovať vôbec. Nespoliehajte sa naň ako na jediný podklad pre liečbu, dávkovanie inzulínu, diagnostiku či iné zdravotné rozhodnutia. Klinicky významné hodnoty vždy overte pomocou oficiálneho systému výrobcu alebo iným vhodným spôsobom.

## Stiahnuť

**[Stiahnuť aktuálnu verziu](../../README.md#download)** · [Nočné zostavy](https://github.com/ctqvva/JugglucoNG/releases?q=nightly-&expanded=true) · [Pridať Glucy do Obtainium](https://apps.obtainium.imranr.dev/redirect?r=obtainium://add/https://github.com/ctqvva/JugglucoNG)

Android 8.0 alebo novší · [Poznámky k vydaniam](https://github.com/ctqvva/JugglucoNG/releases)

<details>
<summary>Inštalácia a ďalšie verzie</summary>

Otvorte stiahnutý súbor APK v telefóne. Ak to Android vyžiada, povoľte inštaláciu z použitého prehliadača alebo správcu súborov. Pred aktualizáciou zálohujte nastavenia a údaje; zodpovedajúci súbor APK aktualizuje existujúcu inštaláciu.

- **Android (telefón)** — štandardná aplikácia pre telefón, vhodná pre väčšinu používateľov.
- **Wear OS** — aplikácia pre hodinky Wear OS.
- **Phone DUB** — druhá aplikácia pre telefón s vlastnými údajmi.
- **Wear OS DUB** — zodpovedajúca samostatná aplikácia pre hodinky Wear OS.

Štandardné verzie aj DUB sa aktualizujú zodpovedajúcim APK. APK pre hodinky sa inštalujú do hodiniek. [Nočné zostavy](https://github.com/ctqvva/JugglucoNG/releases?q=nightly-&expanded=true) sú testovacie zostavy posledných zmien hlavnej vetvy; pre štandardný telefón vyberte súbor s koncovkou `-phone.apk`. Staršie verzie nájdete medzi [všetkými vydaniami](https://github.com/ctqvva/JugglucoNG/releases).

## Overenie APK

Na overenie pravosti oficiálnych APK pomocou AppVerifier alebo podobných nástrojov použite nasledujúci odtlačok podpisového certifikátu SHA-256:
`271de68a9057913f7030ae8959e43ebdb92007bd04bfe11b67c9ca4a072eff7e`

Pre zostavy na telefón sú k dispozícii aj [kontrolné súčty jednotlivých APK](https://github.com/ctqvva/JugglucoNG/releases/latest/download/update-manifest.json).
</details>

![Hlavná obrazovka, štatistiky, správa senzorov a nastavenia Glucy](../screenshots/glucy-screens.png)

## Podporované senzory

- Abbott FreeStyle Libre, Libre 2 / 2 Plus / 3 / 3 Plus
- Dexcom G7 / ONE+ / Flex
- Roche Accu-Chek SmartGuide
- i-SENS CareSens Air
- Sibionics GS1 (EÚ, Čína, Hematonix) / GS1 Pro / GS3 (Čína) / Sibionics 2
- MicroTech AiDex X / LinX / Vista / Smart / Lumi
- Sinocare iCan i3 / i6
- Yuwell Anytime CT3 / CT4 / CT5
- Glutec MQ RGMS-30 / V3
- Ottai M8 / X1 (SyAi)
- Medtrum TouchCare Nano (MD3658)

Abbott Lingo vyžaduje kompatibilný identifikačný súbor.

Podporu jednotlivých senzorov vyvíja komunita a môže sa zmeniť alebo prestať fungovať, keď výrobcovia aktualizujú firmvér, protokoly či online služby.

## Funkcie

**Zobrazenie glukózy.** Hlavná obrazovka Material 3 s podporou viacerých senzorov, šípkou trendu, deltou a históriou hodnôt; štatistiky (čas v cieľovom rozsahu, GMI, percentilové zobrazenia AGP, exportovateľné reporty) so zapamätaním časových rozsahov; grafy v paneli oznámení; stále zapnutý displej; plávajúca vrstva; miniaplikácie na domovskej obrazovke; automatický tmavý režim.

**Alarmy.** Vlastný systém alarmov pre nízku/vysokú glukózu s časovými intervalmi a epizódami, rýchlosť zmeny (rýchly pokles/nárast), koniec životnosti senzora s nastaviteľnými prahmi, stratu signálu, predpoveď a alarmy pre sledujúcich. Alarmy môžu byť hlasové (TTS), oneskorené alebo najprv vibrovať; neúspešné doručenie nespôsobí tiché vynechanie alarmu.

**Denník a inzulín.** Databáza potravín s krivkami vstrebávania jedla, kalkulačka dávok, sledovanie aktívneho inzulínu (IOB/eIOB) a sacharidov (COB), prijímanie záznamov o liečbe z AAPS, synchronizácia liečby s Nightscout, rýchle pridávanie záznamov.

**Predpoveď.** Simulácia glukózy, inzulínu a jedál na zariadení s nastaviteľnými profilmi modelu.

**Nightscout.** Nahrávanie hodnôt a záznamov o liečbe, sledovanie vzdialenej stránky a výmena IOB/eIOB/COB cez `devicestatus` v oboch rolách (voliteľné). Podporované sú záznamy o dlhodobo pôsobiacom inzulíne.

**Údaje.** Lokálna databáza nezávislá od senzora s exportom a importom, priamy import TSV exportu Juggluco, export nastavení a nedeštruktívny export kalibrácií. Kalibračné modely pre každý senzor s grafickým a tabuľkovým zobrazením.

**Zdieľanie a integrácie.** [Klonovanie aplikácie do iného telefónu](../clone.md) cez LAN alebo internet (ICE/TURN, bez účtu); vysielanie v štýle `glucodata` pre iné aplikácie a ciferníky; Health Connect; Pebble; [odchádzajúce API](../outbound-api.md) na posielanie hodnôt chatbotom, núdzových SMS alebo do ľubovoľného webhooku.

## Zostavenie

Požiadavky: JDK 21, Android SDK s NDK a CMake a podmodul libjuice:

```sh
git submodule update --init

./gradlew :Common:assembleMobileDebug --no-daemon
./gradlew :Common:assembleMobileRelease --no-daemon
```

Nové texty používateľského rozhrania pridávajte do `Common/src/main/res/values/strings.xml` a všetkých jazykových variantov `values-*`.

Pomocné skripty zostavenia sú v [scripts/](../../scripts/README.md), vývojárske nástroje v `tools/` a obrázky dokumentácie v `docs/assets/`. Historické súbory z koreňového adresára sú zachované v [tools/archive/root-cleanup/](../../tools/archive/root-cleanup/README.md).

## Komunita

[Webová stránka](https://glucy.org/) · [Discord](https://discord.gg/bmc22btqjP) · [Telegram](https://t.me/glucyorg)

## História verzií

Zoznam zmien každej zostavy Alpha nájdete na [stránke vydaní](https://github.com/ctqvva/JugglucoNG/releases).

## Licencia a autori

GPL-3.0 (pozri [LICENSE.txt](../../LICENSE.txt)). Odvodené od projektu [Juggluco](https://github.com/j-kaltes/Juggluco) autora Jaap Korthals Altesa. Vyvíja [ctqvva](https://github.com/ctqvva) s prispením komunity.

**Vyhlásenie o vylúčení zodpovednosti:** Tento softvér sa poskytuje **„tak, ako je“**, bez akýchkoľvek záruk, v maximálnom rozsahu povolenom zákonom. Glucy je experimentálny softvér a **nie je zdravotníckou pomôckou**. Autori a prispievatelia neposkytujú záruky týkajúce sa jeho presnosti, spoľahlivosti, dostupnosti ani vhodnosti na akýkoľvek účel. Pred rozhodnutiami o liečbe vždy overte klinicky významné hodnoty oficiálnym systémom výrobcu alebo iným vhodným spôsobom.
