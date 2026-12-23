<img alt="Glucy" src="../brand/lockup.svg" width="360">

**Glucy (anteriormente JugglucoNG)** é uma aplicação de código aberto para a monitorização contínua da glicose em Android e Wear OS.

<sub>[English](../../README.md) · [Беларуская](README.be.md) · [中文](README.zh.md) · [Deutsch](README.de.md) · [Español](README.es.md) · [Français](README.fr.md) · [Magyar](README.hu.md) · [Italiano](README.it.md) · [Монгол](README.mn.md) · [Nederlands](README.nl.md) · [Polski](README.pl.md) · **Português** · [Português (Brasil)](README.pt-BR.md) · [Русский](README.ru.md) · [Slovenčina](README.sk.md) · [Soomaali](README.so.md) · [Svenska](README.sv.md) · [Türkçe](README.tr.md) · [Українська](README.uk.md)</sub>

> [!WARNING]
> **Software experimental — não é um dispositivo médico.**
>
> O Glucy pode conter erros e apresentar dados incorretos, atrasados ou em falta. Não o utilize como única base para decisões relativas ao tratamento, à dosagem de insulina, ao diagnóstico ou a outras decisões médicas. Confirme sempre as leituras clinicamente relevantes através do sistema oficial do fabricante ou de outro método adequado.

## Transferir

[Transferir a versão mais recente](../../README.md#download) · [Compilações noturnas](https://github.com/ctqvva/JugglucoNG/releases?q=nightly-&expanded=true) · [Adicionar ao Obtainium](https://apps.obtainium.imranr.dev/redirect?r=obtainium://add/https://github.com/ctqvva/JugglucoNG)

<sub>Android 8.0 ou posterior</sub>

<details>
<summary>Instalação e outras versões</summary>

Abra o APK transferido no telemóvel. Se o Android solicitar autorização, permita a instalação a partir do navegador ou gestor de ficheiros utilizado. Faça uma cópia de segurança das definições e dos dados antes de atualizar; o APK correspondente atualiza a instalação existente.

| Versão | Utilização |
| --- | --- |
| **Telemóvel Android** | A aplicação normal para telemóvel; a escolha adequada para a maioria dos utilizadores |
| Wear OS | Um relógio com Wear OS |
| DUB para telemóvel | Uma segunda aplicação para telemóvel, com os seus próprios dados |
| DUB para Wear OS | A aplicação separada correspondente no relógio com Wear OS |

Atualize as instalações normais e DUB com os APK correspondentes. Os APK para relógio são instalados no relógio. As [compilações noturnas](https://github.com/ctqvva/JugglucoNG/releases?q=nightly-&expanded=true) são versões de teste de alterações recentes do ramo main; para a versão normal de telemóvel, escolha o ficheiro cujo nome termina em `-phone.apk`.

Consulte [todas as versões](https://github.com/ctqvva/JugglucoNG/releases) para encontrar versões anteriores.

## Verificação do APK

Para verificar a autenticidade dos APK oficiais com o AppVerifier ou ferramentas semelhantes, utilize a seguinte impressão digital SHA-256 do certificado de assinatura:
`271de68a9057913f7030ae8959e43ebdb92007bd04bfe11b67c9ca4a072eff7e`

As [somas de verificação de cada APK](https://github.com/ctqvva/JugglucoNG/releases/latest/download/update-manifest.json) também estão disponíveis para as versões de telemóvel.
</details>

![Painel, estatísticas, gestão de sensores e definições do Glucy](../screenshots/glucy-screens.png)

## Sensores compatíveis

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

O Abbott Lingo requer um ficheiro de identidade compatível.

A compatibilidade com cada sensor é desenvolvida pela comunidade e pode mudar ou deixar de funcionar à medida que os fabricantes atualizam o firmware, os protocolos ou os serviços online.

## Funcionalidades

**Visualização da glicose.** Painel multissensor Material 3 com seta de tendência, variação e histórico de leituras; estatísticas (tempo no intervalo-alvo, GMI, gráficos de percentis AGP, relatórios exportáveis) que conservam os intervalos de tempo escolhidos; gráficos no painel de notificações; ecrã sempre ativo; sobreposição flutuante; widgets no ecrã principal; modo escuro automático.

**Alarmes.** Sistema de alarmes personalizado: valores baixos/altos com intervalos horários e episódios, alarmes de velocidade de variação (descida/subida rápida), avisos de expiração do sensor com limiares configuráveis, alertas de perda de sinal e de previsão, alertas para seguidores. Os alarmes podem ser lidos em voz alta (TTS), adiados ou começar por vibrar; uma falha de entrega não consome silenciosamente o alarme.

**Diário e insulina.** Base de dados de alimentos com curvas de refeições, calculadora de doses, acompanhamento da insulina ativa (IOB/eIOB) e dos hidratos de carbono ativos (COB), receção de tratamentos do AAPS, sincronização de tratamentos com Nightscout, criação rápida de registos.

**Previsão.** Simulação preditiva, no próprio dispositivo, da glicose, da insulina e das refeições, com perfis de modelo configuráveis.

**Nightscout.** Enviar leituras e registos de tratamento, seguir um site remoto e trocar IOB/eIOB/COB através de `devicestatus` em ambos os papéis (mediante ativação). São suportados registos de insulina de ação prolongada.

**Dados.** Base de dados local independente do sensor com exportação/importação, importação direta do TSV exportado pelo Juggluco, exportação de definições e exportação não destrutiva de calibrações. Modelos de calibração por sensor com visualização em gráfico e tabela.

**Partilha e integrações.** [Clonar a aplicação para outro telemóvel](../clone.md) pela rede local ou Internet (ICE/TURN, sem necessidade de conta); broadcasts ao estilo `glucodata` para outras aplicações e mostradores de relógio; Health Connect; Pebble; uma [API de saída](../outbound-api.md) que envia leituras para chatbots, SMS de emergência ou qualquer webhook.

## Compilação

Requisitos: JDK 21, Android SDK com NDK e CMake, e o submódulo libjuice:

```sh
git submodule update --init

./gradlew :Common:assembleMobileDebug --no-daemon
./gradlew :Common:assembleMobileRelease --no-daemon
```

Os novos textos apresentados ao utilizador devem ser adicionados a `Common/src/main/res/values/strings.xml` e a todas as localizações `values-*`.

Os auxiliares de compilação encontram-se em [scripts/](../../scripts/README.md), as ferramentas de desenvolvimento em `tools/` e as imagens da documentação em `docs/assets/`. Os ficheiros históricos da raiz estão preservados em [tools/archive/root-cleanup/](../../tools/archive/root-cleanup/README.md).

## Comunidade

[Site](https://glucy.org/) · [Discord](https://discord.gg/bmc22btqjP) · [Telegram](https://t.me/glucyorg)

## Histórico de versões

Consulte a [página de versões](https://github.com/ctqvva/JugglucoNG/releases) para conhecer as alterações de cada compilação Alpha.

## Licença e créditos

GPL-3.0 (ver [LICENSE.txt](../../LICENSE.txt)). Derivado do [Juggluco](https://github.com/j-kaltes/Juggluco) de Jaap Korthals Altes. Desenvolvido por [ctqvva](https://github.com/ctqvva) com contribuições da comunidade.

**Exclusão de responsabilidade:** Este software é fornecido **"tal como está"**, sem garantias de qualquer espécie, na medida máxima permitida pela lei aplicável. O Glucy é software experimental e **não é um dispositivo médico**. Os autores e colaboradores não oferecem garantias quanto à sua exatidão, fiabilidade, disponibilidade ou adequação a qualquer finalidade particular. Confirme sempre as leituras clinicamente relevantes através do sistema oficial do fabricante ou de outro método adequado antes de tomar decisões de tratamento.
