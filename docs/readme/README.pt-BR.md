<img alt="Glucy" src="../brand/lockup.svg" width="360">

**Glucy (anteriormente JugglucoNG)** é um aplicativo de código aberto para monitoramento contínuo da glicose no Android e Wear OS.

<sub>[English](../../README.md) · [Беларуская](README.be.md) · [中文](README.zh.md) · [Deutsch](README.de.md) · [Español](README.es.md) · [Français](README.fr.md) · [Magyar](README.hu.md) · [Italiano](README.it.md) · [Монгол](README.mn.md) · [Nederlands](README.nl.md) · [Polski](README.pl.md) · [Português](README.pt.md) · **Português (Brasil)** · [Русский](README.ru.md) · [Slovenčina](README.sk.md) · [Soomaali](README.so.md) · [Svenska](README.sv.md) · [Türkçe](README.tr.md) · [Українська](README.uk.md)</sub>

> [!WARNING]
> **Software experimental — não é um dispositivo médico.**
>
> O Glucy pode conter erros e exibir dados incorretos, atrasados ou ausentes. Não confie exclusivamente no aplicativo para decidir sobre tratamentos, doses de insulina, diagnósticos ou outras decisões médicas. Sempre confirme as leituras clinicamente relevantes com o sistema oficial do fabricante ou outro método adequado.

## Download

[Baixar a versão mais recente](../../README.md#download) · [Compilações noturnas](https://github.com/ctqvva/JugglucoNG/releases?q=nightly-&expanded=true) · [Adicionar ao Obtainium](https://apps.obtainium.imranr.dev/redirect?r=obtainium://add/https://github.com/ctqvva/JugglucoNG)

<sub>Android 8.0 ou mais recente</sub>

<details>
<summary>Instalação e outras versões</summary>

Abra o APK baixado no celular. Se o Android solicitar autorização, permita a instalação pelo navegador ou gerenciador de arquivos utilizado. Faça backup das configurações e dos dados antes de atualizar; o APK correspondente atualiza a instalação existente.

| Versão | Uso indicado |
| --- | --- |
| **Celular Android** | O aplicativo padrão para celular, a escolha certa para a maioria dos usuários |
| Wear OS | Um relógio com Wear OS |
| DUB para celular | Um segundo aplicativo para celular, com seus próprios dados |
| DUB para Wear OS | O aplicativo separado correspondente no relógio com Wear OS |

Atualize as instalações padrão e DUB com os APKs correspondentes. APKs para relógios são instalados no relógio. As [compilações noturnas](https://github.com/ctqvva/JugglucoNG/releases?q=nightly-&expanded=true) são versões de teste das alterações recentes do branch main; para o celular padrão, escolha o arquivo cujo nome termina em `-phone.apk`.

Confira [todas as versões](https://github.com/ctqvva/JugglucoNG/releases) para encontrar versões anteriores.

## Verificação do APK

Para verificar a autenticidade dos APKs oficiais com o AppVerifier ou ferramentas semelhantes, use a seguinte impressão digital SHA-256 do certificado de assinatura:
`271de68a9057913f7030ae8959e43ebdb92007bd04bfe11b67c9ca4a072eff7e`

As [somas de verificação de cada APK](https://github.com/ctqvva/JugglucoNG/releases/latest/download/update-manifest.json) também estão disponíveis para as versões de celular.
</details>

![Painel, estatísticas, gerenciamento de sensores e configurações do Glucy](../screenshots/glucy-screens.png)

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

O Abbott Lingo requer um arquivo de identidade compatível.

O suporte a cada sensor é desenvolvido pela comunidade e pode mudar ou parar de funcionar à medida que os fabricantes atualizam firmware, protocolos ou serviços online.

## Recursos

**Exibição da glicose.** Painel multissensor Material 3 com seta de tendência, variação e histórico de leituras; estatísticas (tempo na faixa-alvo, GMI, gráficos de percentis AGP, relatórios exportáveis) que mantêm os intervalos de tempo selecionados; gráficos no painel de notificações; tela sempre ativa; sobreposição flutuante; widgets na tela inicial; modo escuro automático.

**Alarmes.** Sistema de alarmes personalizado: valores baixos/altos com intervalos de horário e episódios, alarmes de velocidade de variação (queda/subida rápida), avisos de expiração do sensor em limites configuráveis, alertas de perda de sinal e de previsão, alertas para seguidores. Os alarmes podem ser lidos em voz alta (TTS), adiados ou começar pela vibração; uma falha no envio não descarta silenciosamente o alarme.

**Diário e insulina.** Banco de dados de alimentos com curvas de refeições, calculadora de doses, acompanhamento de insulina ativa (IOB/eIOB) e carboidratos ativos (COB), recebimento de registros de tratamento do AAPS, sincronização de tratamentos com o Nightscout, inclusão rápida de registros.

**Previsão.** Simulação preditiva, no próprio dispositivo, de glicose, insulina e refeições, com perfis de modelo configuráveis.

**Nightscout.** Enviar leituras e registros de tratamento, acompanhar um site remoto e trocar IOB/eIOB/COB por meio de `devicestatus` nos dois papéis (mediante ativação). Há suporte a registros de insulina de ação prolongada.

**Dados.** Banco de dados local independente do sensor com exportação/importação, importação direta de TSV exportado pelo Juggluco, exportação de configurações e exportação não destrutiva de calibrações. Modelos de calibração por sensor com visualização em gráfico e tabela.

**Compartilhamento e integrações.** [Clonar o aplicativo para outro celular](../clone.md) pela rede local ou internet (ICE/TURN, sem necessidade de conta); broadcasts no estilo `glucodata` para outros aplicativos e mostradores de relógio; Health Connect; Pebble; uma [API de saída](../outbound-api.md) que envia leituras para chatbots, SMS de emergência ou qualquer webhook.

## Compilação

Requisitos: JDK 21, Android SDK com NDK e CMake, e o submódulo libjuice:

```sh
git submodule update --init

./gradlew :Common:assembleMobileDebug --no-daemon
./gradlew :Common:assembleMobileRelease --no-daemon
```

Os novos textos apresentados ao usuário devem ser adicionados a `Common/src/main/res/values/strings.xml` e a todas as localidades `values-*`.

Os utilitários de compilação estão em [scripts/](../../scripts/README.md), as ferramentas de desenvolvimento em `tools/` e as imagens da documentação em `docs/assets/`. Os arquivos históricos da raiz estão preservados em [tools/archive/root-cleanup/](../../tools/archive/root-cleanup/README.md).

## Comunidade

[Site](https://glucy.org/) · [Discord](https://discord.gg/bmc22btqjP) · [Telegram](https://t.me/glucyorg)

## Histórico de versões

Veja a [página de versões](https://github.com/ctqvva/JugglucoNG/releases) para consultar as alterações de cada compilação Alpha.

## Licença e créditos

GPL-3.0 (consulte [LICENSE.txt](../../LICENSE.txt)). Derivado do [Juggluco](https://github.com/j-kaltes/Juggluco), de Jaap Korthals Altes. Desenvolvido por [ctqvva](https://github.com/ctqvva) com contribuições da comunidade.

**Isenção de responsabilidade:** Este software é fornecido **"como está"**, sem garantia de qualquer tipo, na máxima medida permitida pela legislação aplicável. O Glucy é software experimental e **não é um dispositivo médico**. Os autores e colaboradores não oferecem garantias de precisão, confiabilidade, disponibilidade ou adequação a uma finalidade específica. Sempre confirme as leituras clinicamente relevantes com o sistema oficial do fabricante ou outro método adequado antes de tomar decisões de tratamento.
