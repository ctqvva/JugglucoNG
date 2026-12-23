<img alt="Glucy" src="../brand/lockup.svg" width="360">

**Glucy (in precedenza JugglucoNG)** è un'applicazione open source per il monitoraggio continuo del glucosio su Android e Wear OS.

<sub>[English](../../README.md) · [Беларуская](README.be.md) · [中文](README.zh.md) · [Deutsch](README.de.md) · [Español](README.es.md) · [Français](README.fr.md) · [Magyar](README.hu.md) · **Italiano** · [Монгол](README.mn.md) · [Nederlands](README.nl.md) · [Polski](README.pl.md) · [Português](README.pt.md) · [Português (Brasil)](README.pt-BR.md) · [Русский](README.ru.md) · [Slovenčina](README.sk.md) · [Soomaali](README.so.md) · [Svenska](README.sv.md) · [Türkçe](README.tr.md) · [Українська](README.uk.md)</sub>

> [!WARNING]
> **Software sperimentale: non è un dispositivo medico.**
>
> Glucy può contenere errori e mostrare dati errati, in ritardo o mancanti. Non utilizzarla come unico riferimento per il trattamento, il dosaggio dell'insulina, la diagnosi o altre decisioni mediche. Verifica sempre le letture clinicamente significative con il sistema ufficiale del produttore o un altro metodo appropriato.

## Download

[Scarica la versione attuale](../../README.md#download) · [Build nightly](https://github.com/ctqvva/JugglucoNG/releases?q=nightly-&expanded=true) · [Aggiungi Glucy a Obtainium](https://apps.obtainium.imranr.dev/redirect?r=obtainium://add/https://github.com/ctqvva/JugglucoNG)

Android 8.0 o successivo. Nella sezione Download trovi anche le note di rilascio e le varianti Wear OS e DUB.

<details>
<summary>Installazione e altre versioni</summary>

Apri l'APK scaricato sul telefono. Se Android lo richiede, consenti l'installazione dal browser o dal gestore file utilizzato. Esegui un backup di impostazioni e dati prima dell'aggiornamento; l'APK corrispondente aggiorna l'installazione esistente.

| Variante | Utilizzo |
| --- | --- |
| **Telefono Android** | L'app standard per il telefono, adatta alla maggior parte degli utenti |
| Wear OS | Un orologio Wear OS |
| Telefono DUB | Seconda app per telefono con dati propri |
| Wear OS DUB | La corrispondente app separata su un orologio Wear OS |

Le installazioni standard e DUB si aggiornano con i rispettivi APK. Gli APK per orologio si installano direttamente sull'orologio. Le [nightly](https://github.com/ctqvva/JugglucoNG/releases?q=nightly-&expanded=true) sono build di prova basate sulle modifiche recenti del ramo principale; per l'app standard sul telefono scegli il file che termina con `-phone.apk`.

Per le versioni precedenti consulta [tutte le release](https://github.com/ctqvva/JugglucoNG/releases).

### Verifica degli APK

Per verificare l'autenticità degli APK ufficiali con AppVerifier o strumenti simili, utilizza la seguente impronta SHA-256 del certificato di firma:
`271de68a9057913f7030ae8959e43ebdb92007bd04bfe11b67c9ca4a072eff7e`

Per le build per telefono sono disponibili anche i [checksum dei singoli APK](https://github.com/ctqvva/JugglucoNG/releases/latest/download/update-manifest.json).
</details>

![Glucy: schermata principale, statistiche, gestione dei sensori e impostazioni](../screenshots/glucy-screens.png)

## Sensori supportati

- Abbott FreeStyle Libre, Libre 2 / 2 Plus / 3 / 3 Plus
- Dexcom G7 / ONE+ / Flex
- Roche Accu-Chek SmartGuide
- i-SENS CareSens Air
- Sibionics GS1 (UE, Cina, Hematonix) / GS1 Pro / GS3 (Cina) / Sibionics 2
- MicroTech AiDex X / LinX / Vista / Smart / Lumi
- Sinocare iCan i3 / i6
- Yuwell Anytime CT3 / CT4 / CT5
- Glutec MQ RGMS-30 / V3
- Ottai M8 / X1 (SyAi)
- Medtrum TouchCare Nano (MD3658)

Abbott Lingo richiede un file di identità compatibile.

Il supporto per i singoli sensori è sviluppato dalla comunità e può cambiare o smettere di funzionare quando i produttori aggiornano firmware, protocolli o servizi online.

## Funzionalità

**Visualizzazione del glucosio.** Schermata multisensore Material 3 con freccia di tendenza, variazione e storico delle letture; statistiche (tempo nell'intervallo, GMI, percentili AGP, report esportabili) con intervalli temporali persistenti; grafici nell'area notifiche; display sempre attivo; sovrapposizione mobile; widget della schermata iniziale; modalità scura automatica.

**Allarmi.** Motore di allarmi personalizzabile: bassi/alti con fasce orarie ed episodi, allarmi per velocità di variazione (discesa/salita rapida), avvisi di scadenza del sensore con soglie configurabili, perdita del segnale, previsioni e allarmi per chi segue a distanza. Gli allarmi possono essere vocali (TTS), ritardati o partire con una vibrazione; un errore di consegna non elimina silenziosamente l'allarme.

**Diario e insulina.** Database alimentare con curve dei pasti, calcolatore della dose, monitoraggio dell'insulina attiva (IOB/eIOB) e dei carboidrati attivi (COB), ricezione dei trattamenti da AAPS, sincronizzazione dei trattamenti con Nightscout e inserimento rapido.

**Previsione.** Simulazione predittiva di glucosio, insulina e pasti direttamente sul dispositivo, con profili di modello configurabili.

**Nightscout.** Caricamento di letture e trattamenti, monitoraggio di un sito remoto e scambio di IOB/eIOB/COB tramite `devicestatus` in entrambi i ruoli (facoltativo). Sono supportate le registrazioni di insulina a lunga durata d'azione.

**Dati.** Database locale indipendente dal sensore con esportazione/importazione, importazione diretta dei file TSV esportati da Juggluco, esportazione delle impostazioni e esportazione non distruttiva delle calibrazioni. Modelli di calibrazione per singolo sensore con grafici e tabelle.

**Condivisione e integrazioni.** [Clonazione dell'app su un altro telefono](../clone.md) tramite LAN o Internet (ICE/TURN, senza account); broadcast in stile `glucodata` per altre app e quadranti; Health Connect; Pebble; un'[API in uscita](../outbound-api.md) che invia le letture a chatbot, SMS di emergenza o qualunque webhook.

## Compilazione

Requisiti: JDK 21, Android SDK con NDK e CMake, e il sottomodulo libjuice:

```sh
git submodule update --init

./gradlew :Common:assembleMobileDebug --no-daemon
./gradlew :Common:assembleMobileRelease --no-daemon
```

Le nuove stringhe visibili all'utente vanno inserite in `Common/src/main/res/values/strings.xml` e in ogni variante linguistica `values-*`.

Gli strumenti ausiliari per la compilazione sono in [scripts/](../../scripts/README.md), quelli per lo sviluppo in `tools/` e le immagini della documentazione in `docs/assets/`. I vecchi file della directory principale sono conservati in [tools/archive/root-cleanup/](../../tools/archive/root-cleanup/README.md).

## Comunità

[Sito web](https://glucy.org/) · [Discord](https://discord.gg/bmc22btqjP) · [Telegram](https://t.me/glucyorg)

## Cronologia delle versioni

Consulta la [pagina delle release](https://github.com/ctqvva/JugglucoNG/releases) per il registro delle modifiche di ogni build Alpha.

## Licenza e crediti

GPL-3.0 (vedi [LICENSE.txt](../../LICENSE.txt)). Derivato da [Juggluco](https://github.com/j-kaltes/Juggluco) di Jaap Korthals Altes. Sviluppato da [ctqvva](https://github.com/ctqvva) con i contributi della comunità.

**Esclusione di responsabilità:** Il software viene fornito **«così com'è»**, senza garanzie di alcun tipo, nella massima misura consentita dalla legge applicabile. Glucy è software sperimentale e **non è un dispositivo medico**. Gli autori e i collaboratori non garantiscono accuratezza, affidabilità, disponibilità o idoneità a uno scopo particolare. Verifica sempre le letture clinicamente significative usando il sistema ufficiale del produttore o un altro metodo appropriato prima di prendere decisioni sul trattamento.
