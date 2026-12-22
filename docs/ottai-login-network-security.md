# Ottai global and Syai login transport

The supplied `juggluco-trace-20261028-021541.log` shows Ottai web login and
profile lookup succeeding, followed by mobile `/user/accountLogin` returning
`AppDevice_Upgrade_Version`. Syai's web token and login routes return
`NET_SECURITY_PLAINTEXT_ROUTE_FORBIDDEN`, even over HTTPS. These failures precede
sensor access and are independent of BLE pairing.

## Current source and protocol

Syai's public website was inspected on 2026-10-28. The relevant primary sources are:

- [Common client and encrypted transport](https://www.syai.com/_next/static/chunks/pages/_app-caea8a916a3ced2e.js),
  SHA-256 `ca22176c35bf6569623aadc5e3001d08ccce9c881c46b369c81395ebca55a9f6`.
- [Account API routes](https://www.syai.com/_next/static/chunks/156-ea971e674dd5341a.js),
  SHA-256 `fc1b4e885031a67939412eb14b89846b068b464726f15de4c35f5848870cd540`.
- [Sign-in flow and token parsing](https://www.syai.com/_next/static/chunks/9535-e78d0998de788588.js),
  SHA-256 `b58bf9a7e663be65b981f716ec3899df16fe659669a4bbf4c52452b3738122d6`.

The website declares `versionCode=10000000` and uses `webDeviceId` as the cipher
owner, separately from the common account `deviceId`. This compatibility version
is necessary: anonymous probes with the older mobile version can complete key
exchange while their encrypted business parameters remain undecoded. Raising the
version on the old plaintext route alone still returns `AppDevice_Upgrade_Version`.
The secure version and route must change together.

`OttaiRegionalTransport` selects exactly these destinations:

| Caller | Business prefix | Exchange URL |
| --- | --- | --- |
| Syai website | `https://www.syai.com/api/cgm/security/web` | `https://www.syai.com/api/cgm/security/official/server/security/exchangeKey` |
| Syai mobile | `https://api.syai.com/cgm/security/app/server` | Business prefix + `/security/exchangeKey` |
| Ottai global mobile | `https://seas.ottai.com/cgm/security/app/server` | Business prefix + `/security/exchangeKey` |

Every regional mobile request uses this dispatcher, including API-token issuance,
login, profile lookup, account devices, validation, binding and unbinding. Account
identity, authorization and signed common timestamp remain the same. No CN
forwarded-IP headers are added. Ottai website and CN requests retain their existing
transport. There is no retry through a plaintext route.

The codec reuses the authenticated P-256/SHA-256 exchange, HKDF-SHA256 key
derivation, AES-256-GCM query/body encryption, and HMAC-SHA256 request signatures
recovered for the CN 1.63 client in the separate OTA work. The current Syai source
independently confirms the same derivation: salt is `secretId`, HKDF info is
`cipherOwner#expireTime#secretId`, and GCM AAD is `cipherOwner|secretId`.
The website uses a fresh UUID cipher owner and a random 16-byte Base64 request
nonce ID. Mobile requests retain the complete existing install identity and a
numeric nonce ID. Cipher owners and keys are scoped to one HTTP operation and
cleared on completion. Successful responses must authenticate before parsing;
failed responses cannot supply login credentials or sensor materials.

Syai email sign-in follows the SyaiKit mobile flow. The Android client uses its
stable `Syai Tag` device identity for both the anonymous `GET /user/apiToken`
and `POST /user/mail/login`. This profile sends the Syai Tag app version and
identifies the device with `cipherUserId` on encrypted requests. The mobile
login response contains `data.jwtToken.accessToken` and `data.glucoseSecretKey`;
`data.accessToken` can be null. The client stores both credentials and the
issuing profile for subsequent requests. Previously issued watch sessions keep
their original profile.

Syai Global requests use Syai Tag 1.39.0 (264831). Binding logs omit sensor
addresses. Setup keeps the longest `preheatPeriodTime` (ms) reported for the
same sensor. The final bind must also match the account. The ten-minute
reading delay and BLE activation sequence stay the same.

Reference: SyaiKit `a802ddc66277c8eb76c5cccd5ca4fdecbb53289c`. Tests used
simulated responses only.

Syai web registration completes `verifyMail` and `signUp` on the encrypted web
route and then signs into the new account using the same `Syai Tag` mobile email
login flow (`GET /user/apiToken` + `POST /user/mail/login`). An on-device
registration trace on 2026-12-14 showed `verifyMail` and `signUp` succeeding
while upgrading the registration web JWT via `/user/getUser` returned
`http=401 biz=AuthFailed_TokenInvalid`; signing into the freshly registered
account via the mobile email login flow succeeded immediately.

## Syai glucose upload

Reference implementation: xdripswift `abbfcc2b3b94e7a545742b4fa9845120d4ce4a35`,
`xDrip/BluetoothTransmitter/CGM/Ottai/Core/OttaiCloudUploader.swift` and
`OttaiSyaiClient.swift`. The phone setup switch opts in one sensor and Syai
mobile account. Only readings accepted for local persistence enter the queue.
The upload worker applies the app’s user calibration to the formula value
for that sensor and sample time before the first send. It saves the result
for retries. Older pending rows contain stock values rounded to 0.1 mmol/L.
The payload includes the original 12 bytes, resolved glucose in mmol/L, sample
and reception times in milliseconds, and an additional type 2 checkpoint
without origin at each nonzero multiple of five.

The phone exchanges keys on the app server and posts the encrypted batch to
`/cgm/security/data/collect/collect/glucose/v2`. Android activation owns
binding. Each batch requires a matching current binding with a positive ID.
A missing or different binding leaves the queue pending. A legacy watch login
needs a fresh Syai mobile sign-in. Disabling pauses pending uploads.

The private outbox retains one pending sample per 16-bit record number for
each account and sensor until acknowledged. It sends batches of up to 200
with retries from one to fifteen minutes. Non-finite calibration results and
values that round to zero or below stay pending while valid samples upload.
If none are ready, the worker checks again after fifteen minutes or when
new samples arrive. Storage runs asynchronously so a process kill before
the write can lose a queued upload.
A lost acknowledgement can cause a repeat POST. Tests use synthetic records
and a simulated encrypted gateway. Live server acceptance and follower
visibility remain unverified.

## Syai account tools on Android

The phone setup screen uses the existing Syai mobile session. Each request
checks the account before dispatch and again before returning the result.
The protocol references are these xdripswift revisions.

- `9965efb547d85a1f7e7ce1bd1b237439daf7888f` covers Syai Link and Doctor
  invitations. Only pending and confirmed invitations have management actions.
  Updating Link permissions requires all six original Boolean fields.
- `6295901291b4bb6e75bd33016e921fc6e6e5520d` covers report pages and
  signed PDF links. The phone tries the direct HTTPS link, then a token URL.
  Files are limited to 16 MiB and redirects are disabled. Sharing uses a
  temporary read grant through the existing export provider.
- `abbfcc2b3b94e7a545742b4fa9845120d4ce4a35` covers sensor history. The
  account screen uses the confirmed current binding. The coefficient view
  reads local values first and can request missing values via signed
  `device/authInfo`. It never writes coefficients or changes calibration.

The account tools have synthetic tests. Invitation delivery, report files
and history responses still need verification against a live account.

## Verification

Independent synthetic server tests exercise the production HTTP dispatcher and
decrypt its actual requests. They cover both mobile hosts and Syai web, GET/POST/PUT,
query escaping, unchanged signed timestamps and account identities, nested tokens,
profile lookup count, password rejection, token recovery, business errors, empty
responses and authentication failures. The fixed crypto fixture is generated by
`scripts/ottai/net_security_vectors.py` using public synthetic inputs.

`scripts/ottai/RegionalLoginProbe.kt` exercises the production router and codec
against all three anonymous API-token endpoints. Compile it with `kotlinc`, an
`org.json` JAR, and `OttaiNetSecurity.kt`, `OttaiRegionalTransport.kt`,
`OttaiConstants.kt`, `OttaiBleAuth.kt`, and `OttaiCrypto.kt`; run
`tk.glucodata.drivers.ottai.RegionalLoginProbeKt` from the repository root.
It prints only pass messages and never prints or stores issued tokens or keys.
All three live production-code checks passed on 2026-10-28.

Separate anonymous negative probes with generated nonexistent usernames reached
ordinary `User_InvalidParams` credential validation on both encrypted mobile
hosts and Syai's encrypted email-login endpoint, replacing the trace's route/version
failures. The final retained watch version name was included in these mobile checks.
The focused mobile Ottai/setup suite passed 284 tests with no failures, errors or
skips; Java 21 mobile compilation and Wear Kotlin compilation also passed.
No real account login,
registration, sensor operation or account mutation was performed. Successful
sign-in with the user's account still requires a phone test.

## Typed box serials

The setup text field previously guarded all automatic requests with `looksLikeMac`.
`B4893117F817` passes that 12-hex check, whereas the typed serial `X01269290MMR`
does not. The effect returned immediately, leaving no request or failure message.

Setup now accepts a 12-character alphanumeric box serial as lookup input. While
signed in, typing it starts the vendor's read-only serial-to-MAC request. Only the
resolved, validated hexadecimal MAC enters the existing material/bootstrap flow;
the serial is never treated as a BLE address or persisted sensor identity. A failed
lookup exposes its backend error and can be retried with Search. Cancelling the
effect or changing selection prevents a late lookup from replacing the new input.
The field label includes serial numbers in all 16 supported locales.

The CN 1.63 APK's request builder at `0x8fa9dc` constructs
`/device/getDeviceMacOrSnInfo` with `{mac, colorBoxTailSn}`. Its caller at
`0x12a37a4` uses the POST wrapper at `0x121807c` and reads `data.mac` from the
successful response. When resolving a serial, the optional `mac` is null. The
global 1.33 APK names the corresponding route `/device/getDeviceMacOrSnInfo2`;
regional lookup tries that route, falling back to the current route only on HTTP
404. Authentication, business errors and malformed results do not trigger a
different lookup or provide a usable sensor ID.

Both regional gateways require an account token for these routes: anonymous
checks returned `AuthFailed_TokenNull`. The actual mapping for the supplied serial
has therefore not been verified against a signed-in account. The test mapping to
`B4893117F817` is synthetic. Tests cover direct typed input, existing hex IDs,
encrypted POST dispatch, response validation, route retirement and backend errors.

## Ottai Global manual cloud unbind

A December 2026 Global account trace and error screenshot showed HTTP 200
with business code `Error` and `解绑类型输入不合法` (invalid unbind type) for
the legacy numeric `unbindType=0`. The binding persisted after signing in again.

The static reference is the local APKPure distribution of `com.ottai.seas`
1.33.0, `Ottai_1.33.0_APKPure.xapk` (SHA-256
`bb9e353dea1f0004541cbd1b030357ecb924afee4c2643d3a350e8a98b631955`).
In `config.armeabi_v7a.apk`, `lib/armeabi-v7a/libapp.so` (SHA-256
`d23baa40af63d6d4dd225a5ec77007029b9506542d2f0f6b2cce44400c1cbf78`):

- The snapshot at file offset `0x308fb4` pairs enum index 12 with
  `mine_monitor_end_wear_discard_sync`. This is the closest match for a
  confirmed permanent account release without a final BLE sync.
- The no-sync dispatch at `0x1172824` selects case 12 at `0x11728cc`,
  loading the string `20` from pool offset `0x47e1f`. The manager stores
  that value at `0x1172a00` and calls `0x1151f54`.
- Follow `0x1151fc8` and `0x11523f0` to the request builder at `0x1152810`.
  Pool offsets `0x47ea3`, `0x47ea7` and `0x47eab` identify the endpoint,
  `cgm` and `unbindType`. The builder parses the type as an integer at
  `0x11528d8` before storing it in the request.

Use numeric 20 only for explicit Global releases. Temporary material cleanup
and other regions retain their previous behavior. Never probe additional types
on rejection. The synthetic encrypted PUT test checks serialization. Current
server acceptance still needs confirmation on an intended account release.

## Ottai Global 1.53.5 transport, `cipherIdentity`, and coordinate decoding

A December 2026 Global trace (`juggluco-trace-20261221-171432.log`) showed
`/user/apiToken`, `/user/login/thirdLoginByPassword`, `/deviceBind/list`, and
`/deviceBind/getBindDevice` succeeding while `/device/validateDeviceByMacV2` and
`/device/validateDeviceByMacV3` both returned HTTP 200 business errors on every
attempt, alongside an intermittent `ota_exchange_crypto` failure during key
exchange.

Static reference: `Ottai_1.53.5.apks` (`com.ottai.seas` 1.53.5, `versionCode`
264626), `split_config.arm64_v8a.apk` -> `lib/arm64-v8a/libapp.so` (SHA-256
`40dc156760fd379b73972a084af12015cbd916bd6f5af418d86ba687ffaf6e92`, Dart 3.10.9
snapshot `1ce86630892e2dca9a8543fdb8ed8e22`):

- **Common phone headers** (`0xadc200`, prod config `0xad883c`): sends
  `packageName=com.ottai.seas`, `versionName=1.53.5`, `versionCode=264626`,
  `ua=Android`, `deviceModel`, `country`/`region` (fallback `GB`), `unit=mmol_L`,
  and `cipherUserId` (not `webDeviceId`) as the cipher owner header.
  `/device/validateDeviceByMacV3` (`0xb4df74`/`0xb4e074`, caller `0x1c2275c`)
  keeps the same `{mac, signature}` POST body and MD5 formula and adds
  `productModel=M8` in the request headers (`0x1c2287c`). The official APK also
  uses `appName=ottai-seas` (`0xad8848` -> `0xadc3a0`); JugglucoNG currently
  retains `appName=ottai` on `GLOBAL_PHONE` so existing signed-in tokens remain
  valid without forcing re-login, and now logs sanitized bounded business codes
  (`biz=...`) on cloud failures to confirm whether signed-in `validateDeviceByMacV3`
  also requires migrating `appName`.
- **`cipherIdentity` header** (`EncryptInterceptor` at `0x1c02dc8` -> builder
  `0x1c03a40`, header list at snapshot offset `0x66fb7a`): every encrypted
  request carries `cipherIdentity` formatted as
  `Base64(nonce).Base64(ciphertext).Base64(tag)`. The plaintext is the UTF-8
  JSON array `["1", deviceId, webDeviceId, fingerId, devicefingerprinting,
  versionName, ua, deviceModel, packageName]` (case-insensitive header lookup,
  missing values serialized as `""`). The 32-byte key is derived with
  `HKDF-SHA256(ikm = sessionAesKey, salt = UTF8(secretId), info = UTF8("identity:v1"))`,
  and AES-256-GCM uses a fresh 12-byte nonce with AAD `UTF8(secretId)`.
- **Unpadded server ECDH coordinates** (`0x1bff91c`–`0x1bff97c`): the official
  client decodes `serverPubKeyX`/`serverPubKeyY` as unsigned big-endian integers
  (`BigInt.parse(bytesToHex(base64Decode(...)), radix: 16)`) without requiring
  32-byte left padding. `OttaiNetSecurity` previously required `size == 32`,
  failing with `ota_exchange_crypto` whenever the server omitted a leading
  `0x00` byte. Coordinate decoding now accepts 1..33 unsigned big-endian bytes
  (with a 33-byte input requiring a leading `0x00` sign byte) while keeping full
  signature, curve-point, and exchange GCM verification.

Anonymous probes against `seas.ottai.com` confirmed key exchange, `apiToken`,
and negative `thirdLoginByPassword` reach ordinary `User_InvalidParams` with the
1.53.5 headers and `cipherIdentity`. Signed-in `validateDeviceByMacV3` and
sensor setup remain to be confirmed on-device.
