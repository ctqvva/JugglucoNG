<img alt="Glucy" src="../brand/lockup.svg" width="360">

**Glucy (anteriormente JugglucoNG)** es una aplicación de código abierto para la monitorización continua de glucosa en Android y Wear OS.

<sub>[English](../../README.md) · [Беларуская](README.be.md) · [中文](README.zh.md) · [Deutsch](README.de.md) · **Español** · [Français](README.fr.md) · [Magyar](README.hu.md) · [Italiano](README.it.md) · [Монгол](README.mn.md) · [Nederlands](README.nl.md) · [Polski](README.pl.md) · [Português](README.pt.md) · [Português (Brasil)](README.pt-BR.md) · [Русский](README.ru.md) · [Slovenčina](README.sk.md) · [Soomaali](README.so.md) · [Svenska](README.sv.md) · [Türkçe](README.tr.md) · [Українська](README.uk.md)</sub>

> [!WARNING]
> **Software experimental: no es un producto sanitario.**
>
> Glucy puede contener errores y mostrar datos incorrectos, retrasados o incompletos. No la utilices como única base para el tratamiento, la dosificación de insulina, el diagnóstico u otras decisiones médicas. Comprueba siempre los valores clínicamente significativos mediante el sistema oficial del fabricante u otro método adecuado.

## Descarga

[Descargar la versión actual](../../README.md#download) · [Compilaciones nightly](https://github.com/ctqvva/JugglucoNG/releases?q=nightly-&expanded=true) · [Añadir Glucy a Obtainium](https://apps.obtainium.imranr.dev/redirect?r=obtainium://add/https://github.com/ctqvva/JugglucoNG)

Android 8.0 o posterior. En la sección de descargas también encontrarás las notas de versión y las variantes Wear OS y DUB.

<details>
<summary>Instalación y otras versiones</summary>

Abre el APK descargado en el teléfono. Si Android lo solicita, permite la instalación desde el navegador o gestor de archivos utilizado. Haz una copia de seguridad de los ajustes y datos antes de actualizar; el APK correspondiente actualiza la instalación existente.

| Variante | Uso |
| --- | --- |
| **Teléfono Android** | Aplicación estándar para el teléfono; la opción adecuada para la mayoría de los usuarios |
| Wear OS | Reloj con Wear OS |
| Teléfono DUB | Segunda aplicación para el teléfono con datos propios |
| Wear OS DUB | Aplicación independiente correspondiente en un reloj Wear OS |

Las instalaciones estándar y DUB se actualizan con sus respectivos APK. Los APK del reloj se instalan en el propio reloj. Las [nightlies](https://github.com/ctqvva/JugglucoNG/releases?q=nightly-&expanded=true) son compilaciones de prueba con los cambios recientes de la rama principal; elige el archivo terminado en `-phone.apk` para el teléfono estándar.

Consulta [todas las versiones](https://github.com/ctqvva/JugglucoNG/releases) para encontrar versiones anteriores.

### Verificación de APK

Para comprobar la autenticidad de los APK oficiales con AppVerifier o herramientas similares, utiliza la siguiente huella SHA-256 del certificado de firma:
`271de68a9057913f7030ae8959e43ebdb92007bd04bfe11b67c9ca4a072eff7e`

También están disponibles las [sumas de comprobación de cada APK](https://github.com/ctqvva/JugglucoNG/releases/latest/download/update-manifest.json) para las compilaciones de teléfono.
</details>

![Glucy: panel, estadísticas, gestión de sensores y ajustes](../screenshots/glucy-screens.png)

## Sensores compatibles

- Abbott FreeStyle Libre, Libre 2 / 2 Plus / 3 / 3 Plus
- Dexcom G7 / ONE+ / Flex
- Roche Accu-Chek SmartGuide
- i-SENS CareSens Air
- Sibionics GS1 (UE, China, Hematonix) / GS1 Pro / GS3 (China) / Sibionics 2
- MicroTech AiDex X / LinX / Vista / Smart / Lumi
- Sinocare iCan i3 / i6
- Yuwell Anytime CT3 / CT4 / CT5
- Glutec MQ RGMS-30 / V3
- Ottai M8 / X1 (SyAi)
- Medtrum TouchCare Nano (MD3658)

Abbott Lingo requiere un archivo de identidad compatible.

La comunidad desarrolla la compatibilidad con cada sensor, que puede cambiar o dejar de funcionar cuando los fabricantes actualicen el firmware, los protocolos o los servicios en línea.

## Funciones

**Visualización de glucosa.** Panel multisensor Material 3 con flecha de tendencia, variación e historial de lecturas; estadísticas (tiempo en rango, GMI, percentiles AGP e informes exportables) con intervalos de tiempo persistentes; gráficos en el panel de notificaciones; pantalla siempre activa; superposición flotante; widgets de pantalla de inicio; modo oscuro automático.

**Alarmas.** Motor de alarmas configurable: hipoglucemia e hiperglucemia con franjas horarias y episodios, alarmas por velocidad de cambio (descenso o aumento rápido), avisos de caducidad del sensor con umbrales configurables, pérdida de señal, pronóstico y alertas para seguidores. Las alarmas pueden reproducirse por síntesis de voz (TTS), retrasarse o comenzar por vibración; un fallo de entrega no descarta silenciosamente la alarma.

**Diario e insulina.** Base de datos de alimentos con curvas de comidas, calculadora de dosis, seguimiento de insulina activa (IOB/eIOB) y carbohidratos activos (COB), recepción de tratamientos de AAPS, sincronización de tratamientos con Nightscout y registros rápidos.

**Predicción.** Simulación predictiva de glucosa, insulina y comidas en el dispositivo, con perfiles de modelo configurables.

**Nightscout.** Subida de lecturas y tratamientos, seguimiento de un sitio remoto e intercambio de IOB/eIOB/COB por `devicestatus` en ambos roles (opcional). Admite registros de insulina de acción prolongada.

**Datos.** Base de datos local independiente del sensor con exportación e importación, importación directa de los archivos TSV de Juggluco, exportación de ajustes y exportación no destructiva de calibraciones. Modelos de calibración por sensor con vistas de gráfico y tabla.

**Compartición e integraciones.** [Clonar la aplicación a otro teléfono](../clone.md) mediante LAN o Internet (ICE/TURN, sin necesidad de cuenta); emisiones al estilo `glucodata` para otras aplicaciones y esferas de reloj; Health Connect; Pebble; una [API de salida](../outbound-api.md) para enviar lecturas a chatbots, SMS de emergencia o cualquier webhook.

## Compilación

Requisitos: JDK 21, Android SDK con NDK y CMake, y el submódulo libjuice:

```sh
git submodule update --init

./gradlew :Common:assembleMobileDebug --no-daemon
./gradlew :Common:assembleMobileRelease --no-daemon
```

Los nuevos textos visibles por el usuario se incluyen en `Common/src/main/res/values/strings.xml` y en todas las variantes de idioma `values-*`.

Las herramientas de compilación están en [scripts/](../../scripts/README.md), las de desarrollo en `tools/` y las imágenes de documentación en `docs/assets/`. Los archivos antiguos del directorio raíz se conservan en [tools/archive/root-cleanup/](../../tools/archive/root-cleanup/README.md).

## Comunidad

[Sitio web](https://glucy.org/) · [Discord](https://discord.gg/bmc22btqjP) · [Telegram](https://t.me/glucyorg)

## Historial de versiones

Consulta el registro de cambios de cada compilación Alpha en la [página de versiones](https://github.com/ctqvva/JugglucoNG/releases).

## Licencia y créditos

GPL-3.0 (véase [LICENSE.txt](../../LICENSE.txt)). Derivada de [Juggluco](https://github.com/j-kaltes/Juggluco), de Jaap Korthals Altes. Desarrollada por [ctqvva](https://github.com/ctqvva) con aportaciones de la comunidad.

**Aviso legal:** El software se proporciona **«tal cual»**, sin garantías de ningún tipo, en la máxima medida permitida por la legislación aplicable. Glucy es software experimental y **no es un producto sanitario**. Los autores y colaboradores no ofrecen garantías sobre su precisión, fiabilidad, disponibilidad ni idoneidad para un fin determinado. Comprueba siempre las lecturas clínicamente significativas con el sistema oficial del fabricante u otro método adecuado antes de tomar decisiones sobre el tratamiento.
