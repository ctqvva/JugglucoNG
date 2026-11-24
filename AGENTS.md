# JugglucoNG — навигация для агента

Домен-правила (CT3 freeze, dispatch, gotchas): `CLAUDE.md`.
Долгоживущие факты: `~/.opencode/projects/Users-jetcat-Projects-Dia-JugglucoNG/memory/MEMORY.md`.
Если после двух одинаковых вызовов инструмента нет нового результата — остановиться, сменить стратегию или сообщить о блокере. Не крутить `glob`/`read`/`grep` в цикле.

## Строение репозитория

- Единственный Gradle-модуль: `Common` (`settings.gradle:19`). Папок `app/`, `mobile/`, `wear/`, `buildSrc/` нет — телефон и часы это **product flavours** внутри `Common`.
- `Common/src/` — source sets: `main`, `mobile`, `wear`, `mobileSi`, `mobileSiGoogle`, `mobileSiNogoogle`, `mobileNosi`, `nosi`, `nodex`, `wearSi`, `libre3`, `libreOld`, `dex`, `test`, `testMobile`, `testWear`, `releasedub`.
- `Common/build.gradle` — вся реальная конфигурация; `build.gradle` корня — только плагины. AGP 9.3.2, NDK 29.0.14206865, CMake 4.1.2, minSdk 26, KSP 2.3.11, CI на Java 21.
- Flavours: размерность `wearos` → `mobile` / `wear` (versionCode +1 000 000, targetSdk 35). Build types: `debug`, `release`, `releasedub` (`.dub`), `releasedub2` (`.dub2`).
- `Common/src/libreOld/java` — спящая копия; `mobileNosi/`, `nosi/`, `nodex/` — исторические, в текущие flavours не включены.
- В `main` подключены через `sourceSets` (`Common/build.gradle:344`): `Common/src/dex/java`, `Common/src/libre3/java` (`NFC.java`, `libre3init.java`, `ECDHCrypto.java`).
- Прочее: `docs/` (40+ заметок, `architecture/`, `superpowers/{plans,specs}`, `reviews/`), `scripts/` (сборка/релиз), `tools/` (Python-пробы устройств, `ican-capture/`, `fixtures/`), `fw/` (прошивки вендора), `apks/` (референсные APK), `.worktrees/` (~30 worktree — перед правкой проверить ветку), `.github/workflows/`.

## Драйверы и код

- Kotlin-драйверы: `Common/src/main/java/tk/glucodata/drivers/` — общие базы `Managed*.kt` в корне, подпапки `aidex/` (+`adaptive2/`, `bloodcontrol/`), `anytime/` (CT2/CT3/CT4/CT5), `sibionics/` (+`adaptive2/`), `medtrum/`, `icanhealth/`, `ottai/`, `mq/`, `api/`, `nightscout/`.
- Имена файлов: `<Vendor><Role>.kt` — `*Driver`, `*BleManager`, `*Registry`, `*Parser`, `*Crypto`, `*Constants`, `*Algorithm`, `*NativeGlucoseMirror`, `*Firmware*`.
- Легаси BLE/NFC на Java в корне `Common/src/main/java/tk/glucodata/`: `DexGattCallback.java`, `DexcomBluetoothSlot.java`, `Libre2GattCallback.java`, `Libre3.java`, `SuperGattCallback.java`, `SensorBluetooth.java`, `Natives.java`.
- Нативная часть: `Common/src/main/cpp/` — `CMakeLists.txt` (основная `add_library(g SHARED …)`, `libjuice` как submodule, `Android.mk` генерируется), подпапки `libre3/`, `dexcom/`, `sibionics/`, `aidex/`, `meter/`, `accu/`, `air/`.
- JNI: Java-сторона `Natives.java` (`System.loadLibrary("g")`, ~200 `native`-методов), C++-сторона — `<driver>/java.cpp`, `g.cpp`, `jnisub.cpp`, `jniclass.hpp`.
- `.so` лежат в `Common/src/main/jniLibs/arm64-v8a/` и `armeabi-v7a/` — **gitignored, не коммитить**. `libalgorithm-jni.so` (SHA `1303a448…`) — шипнутый CT3-blob, не подменять RE-базой `be2409b8…`.

## Тесты и сборка

- Тесты: `Common/src/test/java/` (общие, 662 файла, mostly `*Tests.kt`), `Common/src/testMobile/java/` (телефон: Room, Compose), `Common/src/testWear/java/` (7 файлов). `androidTest` нет.
- Hard gate CI: `Common/src/test/java/tk/glucodata/arch/ArchitectureGateTests.kt`; фикстуры в `Common/src/test/resources/{arch,ican,native,sibionics}/`. Room-схемы в `Common/schemas/` — контракт, CI падает при изменении KSP.
- Юнит-тесты CI: `./gradlew :Common:testMobileDebugUnitTest :Common:testWearDebugUnitTest --stacktrace`
- Сборка CI: `./gradlew :Common:assembleMobileDebug :Common:assembleWearDebug :Common:assembleMobileRelease :Common:assembleWearRelease -PjugglucoAbi=arm64-v8a --stacktrace`
- Точечный тест: `./gradlew :Common:testMobileDebugUnitTest --tests "tk.glucodata.drivers.anytime.*" [--rerun-tasks]`
- Хелперы: `tools/run-unit-tests.sh [--tests 'pattern']` (логирует в `/tmp/juggluco-test-run.log`), `scripts/debug.sh`, `scripts/makeapk.sh`, `scripts/build-dist.sh {phone|phone-all|wear|wear-all|all}`.
- **Важно:** `testDebugUnitTest` неоднозначен (mobile/wear) — всегда использовать task с вкусом.

## Инструменты декомпиляции и анализа (установлены)

- `jadx 1.5.5` (`jadx`, `jadx-gui`) — dex/APK → Java; `apktool 2.12.1` — smali/ресурсы.
- Ghidra: `ghidraRun`, headless `/opt/homebrew/opt/ghidra/libexec/support/analyzeHeadless`; JDK 21 в `/opt/homebrew/opt/openjdk@21` (по умолчанию в PATH JDK 17). Адрес Ghidra = vaddr файла + `0x100000`.
- `radare2 6.1.4`, `objdump`, `nm` — нативные бинарники; `frida 17.16.4` — рантайм-хуки.
- MCP `rea` (≈200 инструментов реверса, подключён к Ghidra + JDK 21) — основной вход для анализа бинарников через агента.
- `adb`, `tshark` (`/Applications/Wireshark.app/Contents/MacOS/tshark`), `python3`, `jq`, `git`, `gh`.

## Артефакты и приватные материалы

- APK: `Common/build/outputs/apk/<flavour>/<variant>/`; отчёты — `Common/build/{test-results,reports/tests}/`; кэши — `Common/.cxx/`, `Common/build/{intermediates,kotlin,kspCaches}/`, root `.gradle/`.
- Референсные APK в `apks/`, прошивки в `fw/`, логи/записи в `tools/ican-capture/`, `tools/fixtures/`.
- RE-артефакты CT3/CT4 и Ghidra-проект — **вне репозитория**: `~/Projects/Dia/anytime-native/` (включая `emu_ct3.py`, декомпиляцию). В репозиторий не класть.
- Auto-memory: путь выше. `docs/MK4_FINAL_SUMMARY.md` — приближение CT4, не точная спецификация. `docs/architecture/direction.md` и `direction.ru.md` править всегда вместе.

## Проверка ботами после PR — делать автоматически

После любого пуша в ветку PR **всегда** выполнять один и тот же цикл, не дожидаясь отдельной просьбы и не переспрашивая формулировку («тегни», «дерни», «перепроверь», «проверь комментарии» — всё это один цикл):

1. Зафиксировать head SHA (`gh pr view <N> --repo ctqvva/JugglucoNG --json headRefOid --jq .headRefOid`).
2. Одной командой дернуть оба бота: `gh pr comment <N> --repo ctqvva/JugglucoNG --body "@cubic-dev-ai review @greptile-apps review"`. Старый вариант `@greptileai review` тоже встречался, но канонический — парный тег.
3. Ждать проверки **ограниченными** интервалами (не `sleep 600` в цикле): один ожидающий вызов с таймаутом, затем проверить `gh pr checks`.
4. Вычитать комментарии заново и дедуплицировать: по `head SHA` ревью + `path/line` + смыслу находки. Бот может заново прикрепить уже закрытые замечания к новому head — не разбирать их заново.
5. Каждую находку сначала проверить по коду/компиляции, потом править. Повторяющийся false positive: «Kotlin expression body не может содержать `return`» — такой код компилируется; отвечать отказом с доказательством (compile/CI), а не править код.
6. После исправлений — inline-ответы с доказательством, пуш и возврат к шагу 1. Стоп: свежее ревью на текущем SHA без новых открытых находок + зелёные чеки + все треды разрешены. Если бот повторяет уже признанную им же ошибочную находку — сообщить пользователю и остановиться, не входить в бесконечный цикл.

В отчёте указывать SHA, число находок/ответов и Pending/Failed чеки. `.greptile/rules.md` и `cubic.yaml` — источник критериев находок; читать их, а не догадываться.
