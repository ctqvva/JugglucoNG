<img alt="Glucy" src="../brand/lockup.svg" width="360">

**Glucy（原 JugglucoNG）** 是一款适用于 Android 和 Wear OS 的开源持续血糖监测应用。

<sub>[English](../../README.md) · [Беларуская](README.be.md) · **中文** · [Deutsch](README.de.md) · [Español](README.es.md) · [Français](README.fr.md) · [Magyar](README.hu.md) · [Italiano](README.it.md) · [Монгол](README.mn.md) · [Nederlands](README.nl.md) · [Polski](README.pl.md) · [Português](README.pt.md) · [Português (Brasil)](README.pt-BR.md) · [Русский](README.ru.md) · [Slovenčina](README.sk.md) · [Soomaali](README.so.md) · [Svenska](README.sv.md) · [Türkçe](README.tr.md) · [Українська](README.uk.md)</sub>

> [!WARNING]
> **实验性软件，并非医疗器械。**
>
> Glucy 可能存在缺陷，也可能显示错误、延迟或缺失的数据。请勿将其作为治疗、胰岛素剂量计算、诊断或其他医疗决策的唯一依据。具有临床意义的读数务必通过厂商的官方系统或其他适当方式核实。

## 下载

[下载最新版本](../../README.md#download) · [每日构建](https://github.com/ctqvva/JugglucoNG/releases?q=nightly-&expanded=true) · [添加到 Obtainium](https://apps.obtainium.imranr.dev/redirect?r=obtainium://add/https://github.com/ctqvva/JugglucoNG)

<sub>适用于 Android 8.0 或更高版本</sub>

<details>
<summary>安装与其他版本</summary>

在手机上打开下载的 APK。如果 Android 提示，请允许所用的浏览器或文件管理器安装应用。更新前请备份设置和数据；对应版本的 APK 会更新现有安装。

| 下载版本 | 用途 |
| --- | --- |
| **Android 手机** | 标准手机应用，适合大多数用户 |
| Wear OS | Wear OS 智能手表 |
| 手机 DUB | 独立保存数据的第二个手机应用 |
| Wear OS DUB | 手表上与之对应的独立应用 |

请使用对应的 APK 更新标准版和 DUB 版。手表 APK 应在手表上安装。[每日构建](https://github.com/ctqvva/JugglucoNG/releases?q=nightly-&expanded=true)是基于 main 分支近期变更的测试版本；普通手机版请选择文件名以 `-phone.apk` 结尾的文件。

旧版本可在[所有发布版本](https://github.com/ctqvva/JugglucoNG/releases)中查找。

## 验证 APK

使用 AppVerifier 等工具验证官方 APK 的真实性时，请使用以下签名证书 SHA-256 指纹：
`271de68a9057913f7030ae8959e43ebdb92007bd04bfe11b67c9ca4a072eff7e`

手机版还提供[各 APK 的校验和](https://github.com/ctqvva/JugglucoNG/releases/latest/download/update-manifest.json)。
</details>

![Glucy 的仪表盘、统计、传感器管理和设置](../screenshots/glucy-screens.png)

## 支持的传感器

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

Abbott Lingo 需要兼容的身份文件。

各传感器的支持均由社区开发；随着厂商固件、协议或在线服务的更新，支持情况可能发生变化，甚至失效。

## 功能

**血糖显示。** 采用 Material 3 设计的多传感器仪表盘，包含趋势箭头、变化量和读数历史；统计（目标范围内时间、GMI、AGP 百分位图和可导出报告），并保留时间范围设置；通知栏图表；息屏显示；悬浮血糖；主屏幕小组件；自动深色模式。

**警报。** 自定义警报引擎：带时段和事件设置的高低血糖警报、变化速率警报（快速下降/上升）、按可配置阈值发出的传感器到期提醒、信号丢失和血糖预测警报、跟随者警报。警报支持语音播报（TTS）、延迟或优先振动，发送失败也不会悄无声息地消耗该警报。

**日志与胰岛素。** 带进餐曲线的食物数据库、剂量计算器、活性胰岛素（IOB/eIOB）和剩余碳水化合物（COB）追踪、接收 AAPS 治疗记录、与 Nightscout 同步治疗记录、快速添加条目。

**预测。** 在设备端模拟和预测血糖、胰岛素及餐食的影响，模型配置可自定义。

**Nightscout。** 上传读数和治疗记录、跟随远程站点，并支持在两种角色下通过 `devicestatus` 交换 IOB/eIOB/COB（需主动开启）。支持记录长效胰岛素。

**数据。** 独立于传感器的本地数据库，支持导出/导入、直接导入 Juggluco 导出的 TSV 文件、导出设置，以及非破坏性校准导出。每个传感器可使用独立的校准模型，并通过图表和表格查看。

**共享与集成。** 通过局域网或互联网[将应用克隆到另一部手机](../clone.md)（ICE/TURN，无需账号）；通过 `glucodata` 风格的广播与其他应用和表盘集成；Health Connect；Pebble；通过[出站 API](../outbound-api.md)向聊天机器人、紧急短信或任意 webhook 推送读数。

## 构建

需要 JDK 21、包含 NDK 和 CMake 的 Android SDK，以及 libjuice 子模块：

```sh
git submodule update --init

./gradlew :Common:assembleMobileDebug --no-daemon
./gradlew :Common:assembleMobileRelease --no-daemon
```

面向用户的新字符串应添加到 `Common/src/main/res/values/strings.xml` 和所有 `values-*` 语言资源中。

构建辅助工具位于 [scripts/](../../scripts/README.md)，开发工具位于 `tools/`，文档图片位于 `docs/assets/`。历史根目录文件保存在 [tools/archive/root-cleanup/](../../tools/archive/root-cleanup/README.md)。

## 社区

[官方网站](https://glucy.org/) · [Discord](https://discord.gg/bmc22btqjP) · [Telegram](https://t.me/glucyorg)

## 版本历史

各 Alpha 版本的更新日志见[发布页面](https://github.com/ctqvva/JugglucoNG/releases)。

## 许可证与致谢

GPL-3.0（见 [LICENSE.txt](../../LICENSE.txt)）。基于 Jaap Korthals Altes 的 [Juggluco](https://github.com/j-kaltes/Juggluco) 分支开发。由 [ctqvva](https://github.com/ctqvva) 及社区贡献者共同开发。

**免责声明：** 在适用法律允许的最大范围内，本软件按**“现状”**提供，不附带任何形式的保证。Glucy 是实验性软件，**并非医疗器械**。作者和贡献者不对其准确性、可靠性、可用性或适合任何特定用途作出保证。做出治疗决策前，务必使用厂商官方系统或其他适当方法核实具有临床意义的读数。
