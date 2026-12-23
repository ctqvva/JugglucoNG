<img alt="Glucy" src="../brand/lockup.svg" width="360">

**Glucy (anciennement JugglucoNG)** est une application libre de mesure continue du glucose pour Android et Wear OS.

<sub>[English](../../README.md) · [Беларуская](README.be.md) · [中文](README.zh.md) · [Deutsch](README.de.md) · [Español](README.es.md) · **Français** · [Magyar](README.hu.md) · [Italiano](README.it.md) · [Монгол](README.mn.md) · [Nederlands](README.nl.md) · [Polski](README.pl.md) · [Português](README.pt.md) · [Português (Brasil)](README.pt-BR.md) · [Русский](README.ru.md) · [Slovenčina](README.sk.md) · [Soomaali](README.so.md) · [Svenska](README.sv.md) · [Türkçe](README.tr.md) · [Українська](README.uk.md)</sub>

> [!WARNING]
> **Logiciel expérimental : ce n'est pas un dispositif médical.**
>
> Glucy peut contenir des bugs et afficher des données incorrectes, tardives ou manquantes. Ne vous fiez pas uniquement à cette application pour le traitement, le dosage de l'insuline, le diagnostic ou d'autres décisions médicales. Vérifiez toujours les mesures cliniquement significatives à l'aide du système officiel du fabricant ou d'une autre méthode appropriée.

## Téléchargement

[Télécharger la version actuelle](../../README.md#download) · [Versions nightly](https://github.com/ctqvva/JugglucoNG/releases?q=nightly-&expanded=true) · [Ajouter Glucy à Obtainium](https://apps.obtainium.imranr.dev/redirect?r=obtainium://add/https://github.com/ctqvva/JugglucoNG)

Android 8.0 ou version ultérieure. La section de téléchargement contient aussi les notes de version et les variantes Wear OS et DUB.

<details>
<summary>Installation et autres versions</summary>

Ouvrez l'APK téléchargé sur le téléphone. Si Android le demande, autorisez l'installation depuis le navigateur ou le gestionnaire de fichiers utilisé. Sauvegardez vos paramètres et données avant la mise à jour ; l'APK correspondant met à jour l'installation existante.

| Variante | Utilisation |
| --- | --- |
| **Téléphone Android** | Application standard pour téléphone, adaptée à la plupart des utilisateurs |
| Wear OS | Montre Wear OS |
| Téléphone DUB | Deuxième application pour téléphone, avec ses propres données |
| Wear OS DUB | Application distincte correspondante sur une montre Wear OS |

Les installations standard et DUB se mettent à jour avec leurs APK respectifs. Les APK pour montre s'installent sur la montre. Les [nightly](https://github.com/ctqvva/JugglucoNG/releases?q=nightly-&expanded=true) sont des versions de test issues des modifications récentes de la branche principale ; choisissez le fichier se terminant par `-phone.apk` pour l'application standard sur téléphone.

Consultez [toutes les versions](https://github.com/ctqvva/JugglucoNG/releases) pour les anciennes versions.

### Vérification des APK

Pour vérifier l'authenticité des APK officiels avec AppVerifier ou un outil similaire, utilisez l'empreinte SHA-256 suivante du certificat de signature :
`271de68a9057913f7030ae8959e43ebdb92007bd04bfe11b67c9ca4a072eff7e`

Les [sommes de contrôle des APK individuels](https://github.com/ctqvva/JugglucoNG/releases/latest/download/update-manifest.json) sont aussi disponibles pour les versions téléphone.
</details>

![Glucy : tableau de bord, statistiques, gestion des capteurs et paramètres](../screenshots/glucy-screens.png)

## Capteurs compatibles

- Abbott FreeStyle Libre, Libre 2 / 2 Plus / 3 / 3 Plus
- Dexcom G7 / ONE+ / Flex
- Roche Accu-Chek SmartGuide
- i-SENS CareSens Air
- Sibionics GS1 (UE, Chine, Hematonix) / GS1 Pro / GS3 (Chine) / Sibionics 2
- MicroTech AiDex X / LinX / Vista / Smart / Lumi
- Sinocare iCan i3 / i6
- Yuwell Anytime CT3 / CT4 / CT5
- Glutec MQ RGMS-30 / V3
- Ottai M8 / X1 (SyAi)
- Medtrum TouchCare Nano (MD3658)

Abbott Lingo nécessite un fichier d'identité compatible.

La prise en charge des différents capteurs est développée par la communauté. Elle peut évoluer ou cesser de fonctionner lorsque les fabricants mettent à jour leurs micrologiciels, protocoles ou services en ligne.

## Fonctionnalités

**Affichage du glucose.** Tableau de bord multicapteur Material 3 avec flèche de tendance, variation et historique des mesures ; statistiques (temps dans la cible, GMI, percentiles AGP et rapports exportables) avec périodes mémorisées ; graphiques dans le volet de notifications ; écran toujours allumé ; affichage flottant ; widgets d'accueil ; mode sombre automatique.

**Alarmes.** Moteur d'alarmes personnalisable : valeurs basses/élevées avec plages horaires et épisodes, vitesse de variation (baisse/hausse rapide), avertissements d'expiration des capteurs à des seuils configurables, alertes de perte de signal, de prévision et de suivi à distance. Les alarmes peuvent être vocales (TTS), différées ou commencer par une vibration ; un échec de transmission ne supprime pas silencieusement l'alarme.

**Journal et insuline.** Base de données alimentaire avec courbes des repas, calculateur de doses, suivi de l'insuline active (IOB/eIOB) et des glucides actifs (COB), réception des traitements d'AAPS, synchronisation des traitements avec Nightscout et saisie rapide.

**Prévision.** Simulation prédictive du glucose, de l'insuline et des repas sur l'appareil, avec profils de modèles configurables.

**Nightscout.** Envoi des mesures et des traitements, suivi d'un site distant et échange des données IOB/eIOB/COB via `devicestatus` dans les deux rôles (facultatif). Les entrées d'insuline à action prolongée sont prises en charge.

**Données.** Base de données locale indépendante des capteurs, avec export et import, import direct des fichiers TSV exportés par Juggluco, export des paramètres et export non destructif des calibrations. Modèles de calibration propres à chaque capteur, sous forme de graphique et de tableau.

**Partage et intégrations.** [Cloner l'application sur un autre téléphone](../clone.md) par réseau local ou Internet (ICE/TURN, aucun compte nécessaire) ; diffusions de type `glucodata` pour d'autres applications et cadrans de montre ; Health Connect ; Pebble ; une [API sortante](../outbound-api.md) qui transmet les mesures à des chatbots, à des SMS d'urgence ou à tout webhook.

## Compilation

Prérequis : JDK 21, SDK Android avec NDK et CMake, ainsi que le sous-module libjuice :

```sh
git submodule update --init

./gradlew :Common:assembleMobileDebug --no-daemon
./gradlew :Common:assembleMobileRelease --no-daemon
```

Les nouveaux textes destinés à l'utilisateur doivent être ajoutés à `Common/src/main/res/values/strings.xml` et à chaque variante linguistique `values-*`.

Les assistants de compilation se trouvent dans [scripts/](../../scripts/README.md), les outils de développement dans `tools/` et les images de documentation dans `docs/assets/`. Les anciens fichiers du répertoire racine sont conservés dans [tools/archive/root-cleanup/](../../tools/archive/root-cleanup/README.md).

## Communauté

[Site web](https://glucy.org/) · [Discord](https://discord.gg/bmc22btqjP) · [Telegram](https://t.me/glucyorg)

## Historique des versions

Consultez la [page des versions](https://github.com/ctqvva/JugglucoNG/releases) pour le journal des modifications de chaque compilation Alpha.

## Licence et crédits

GPL-3.0 (voir [LICENSE.txt](../../LICENSE.txt)). Dérivée de [Juggluco](https://github.com/j-kaltes/Juggluco) de Jaap Korthals Altes. Développée par [ctqvva](https://github.com/ctqvva) avec les contributions de la communauté.

**Clause de non-responsabilité :** Ce logiciel est fourni **« en l'état »**, sans garantie d'aucune sorte, dans toute la mesure permise par la loi applicable. Glucy est un logiciel expérimental et **n'est pas un dispositif médical**. Les auteurs et contributeurs ne donnent aucune garantie quant à son exactitude, sa fiabilité, sa disponibilité ou son adéquation à un usage particulier. Vérifiez toujours les mesures cliniquement significatives avec le système officiel du fabricant ou une autre méthode appropriée avant de prendre des décisions thérapeutiques.
