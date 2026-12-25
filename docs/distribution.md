# Distribution builds and releases

`scripts/build-dist.sh` is the production distribution entry point, locally and in
Actions. Ordinary PR CI uses Gradle directly and needs no signing credentials.

```sh
scripts/restore-build-inputs.sh       # once per clean checkout
scripts/build-dist.sh phone          # primary phone
scripts/build-dist.sh phone-all      # phone + dub
scripts/build-dist.sh wear           # primary wear
scripts/build-dist.sh wear-all       # wear + wear-dub
scripts/build-dist.sh all            # canonical four-APK release set
```

Set `ANDROID_HOME` and use JDK 21+. Install the versions in `Common/build.gradle`
(or run `scripts/dist/install-sdk.sh` on a configured SDK). Initialise the
`libjuice` submodule (`git submodule update --init --recursive`). Local signing
continues to use the existing `thekeyfile`, `thepassword`, `thekeyalias`,
`thekeypassword` Gradle properties; no new local keystore is needed. Use an
absolute `thekeyfile` path. Never paste signing values into commands or logs.

Canonical builds also require `JUGGLUCO_TURN_SERVERS`, a JSON array of relay-only
credentials described below. This restores the bundled TURN fallback removed
from production builds in 1.2.3. Missing/empty credentials stop the build before
Gradle; every configured host, username and password must also be present in
each requested APK's `libg.so`, for every selected ABI, before staging succeeds.

For Libre 3 and 3 Plus, the wrapper retrieves the [pinned app identity](libre3-managed-handoff.md)
from Turbo Gateway or Arweave at build time. Set `LIBRE3_IDENTITY_FILE` to an
existing copy of the same JSON or XZ file to build without contacting those
mirrors. The wrapper checks the decompressed SHA-256 before Gradle runs and
checks the asset in each APK before staging. A missing or mismatched input
stops the build. Keep the payload out of Git and logs. Anyone with the APK can
extract this shared app key. Sensor PINs and pairing keys stay out of the build.

Direct Gradle builds omit the asset by default and retain the runtime download.
To test offline setup, prepare a fresh private directory and pass its absolute
path to Gradle for either flavor.

```sh
python3 scripts/dist/dist.py libre3-assets --dir "$PWD/build/private/libre3-assets"
./gradlew :Common:assembleMobileDebug -Plibre3IdentityAssets="$PWD/build/private/libre3-assets"
```

Verified outputs are in `build/dist/<target>/`. Only the requested variants are
staged/reported. A failed build clears the previous distribution for that target.
Raw `Common/build/outputs/apk` can still contain older variants; do not upload
that whole directory. Each staged APK must have the pinned production certificate,
correct package/version, non-debuggable manifest, selected ARM ABIs and exact
inventoried JNI payload. Missing production signing properties fail before build;
the fallback key is also rejected by APK certificate verification.

For a local single-ABI dev build, set
`ORG_GRADLE_PROJECT_jugglucoAbi=arm64-v8a` (or `armeabi-v7a`). A release requires
both ABIs. Additional Gradle options can follow the target, e.g. `--offline
--no-daemon`. Actions does not cache signing Gradle configuration or private keys.

## One-time protected GitHub setup

The environments are configured in the repository:

- `production-signing`: **main branch only**, four signing secrets, TURN input, licensing flag.
- `production-pr-review`: **main controller only**, approval by `ctqvva`, admin
  bypass disabled, **no secrets**. Approval covers one immutable PR source snapshot.
- `nightly-publication`: **main branch only**, no reviewer and no secrets;
  automatically publishes experimental nightlies without granting signing access.
- `release-publication`: **main branch only**, approval by `ctqvva`, admin bypass
  disabled. Self approval is allowed so the sole owner can request and approve.

In [production-signing settings](https://github.com/ctqvva/JugglucoNG/settings/environments),
enter these environment secrets (never repository secrets):

| Name | Value |
| --- | --- |
| `ANDROID_KEYSTORE_BASE64` | Base64 of the existing production keystore, one line |
| `ANDROID_STORE_PASSWORD` | Existing `thepassword` |
| `ANDROID_KEY_ALIAS` | Existing `thekeyalias` |
| `ANDROID_KEY_PASSWORD` | Existing `thekeypassword` |
| `CLONE_TURN_SERVERS_JSON` | JSON array of credentialed UDP TURN relays, as below |

Base64 is encoding, not encryption. Enter it through GitHub's secret UI or pipe
it directly into `gh secret set --env production-signing`; do not save it in the
checkout or terminal output. The build decodes into a temporary file with private
permissions, removes it on exit, and passes the existing Gradle properties via
step-local environment variables. No signing material reaches the publication
job or artifacts.

### Bundled Clone TURN fallback

`CLONE_TURN_SERVERS_JSON` remains the required legacy fallback input in the
protected `production-signing` environment. Existing two-entry secrets keep
working. To deploy a larger pool, set the optional `CLONE_TURN_POOL_JSON` secret;
new builds prefer it, while older build controllers keep using the legacy input.
The pool accepts 1–16 entries and tries two per ICE agent. For example:

```json
[
  {"host":"relay-a.example.org","port":3478,"username":"relay-user","password":"relay-password","transport":"udp","provider":"provider-a","region":"global"},
  {"host":"relay-b.example.org","port":443,"username":"relay-user","password":"relay-password","transport":"tls","provider":"provider-b","region":"europe"}
]
```

`transport` is `udp` (the default), `tcp`, or `tls`. `provider` and `region` are
optional short identifiers used to diversify the two active choices. Global
provider endpoints can route to their nearest region; explicit regional hosts
must actually accept the supplied account's credentials. A list of hostnames
alone is not usable TURN redundancy. Avoid depending on a trial's quota as the
only provider.

The app keeps a custom TURN server in the pool alongside the bundled backups.
It prefers transport/provider diversity, retains the current pair through
rendezvous-only retries, and rotates through every entry after failed ICE
attempts. Successful connections retain their pair for the next reconnect.
The native library still uses at most two allocations per agent. TCP and TLS
use a generation-owned loopback adapter; libjuice retains TURN authentication,
permissions and allocation handling. TLS always validates the chain and hostname,
independently of the custom rendezvous certificate setting.
The stream adapter rejects TURN redirects that would change its transport;
another pool entry can recover without silently dropping TLS.

For local canonical builds, set `JUGGLUCO_TURN_SERVERS` or the preferred
`JUGGLUCO_TURN_POOL` from a private file without printing it. Both trusted-main
builds and approved PR builds receive the protected secrets. Ordinary CI uses
synthetic credentials. `build-dist.sh` generates private headers under ignored
`build/private`, removes them on exit, and checks the APK libraries before staging.
Generated headers, native intermediate objects and configuration must not be
uploaded as artifacts. Relay credentials are intentionally present in APKs.

Optional Twilio support uses `CLONE_TWILIO_ACCOUNT_JSON` in the same protected
environment, passed locally as `JUGGLUCO_TWILIO_ACCOUNT`:

```json
{"sid":"AC<32 hexadecimal digits>","auth_token":"replace-with-account-token"}
```

This optional input generates a separate private header. It keeps the account
values out of Git, **but embeds the account authentication in the APK**; GitHub
Secrets do not prevent extraction from an installed app. Enable it only for an
account whose owner authorizes that distribution. No credential-issuing server
operated by the app maintainer is required. The app fetches short-lived TURN
credentials over verified HTTPS in the background, refreshes before expiry,
backs off on failures, and never offers expired credentials. A failed token API
or revoked account leaves the independent static relay pool available. On a cold
start the static relays work immediately; Twilio joins a subsequent ICE attempt
once its token is ready, without interrupting a held rendezvous request.
Twilio adds global UDP/TCP/TLS endpoints and TLS backups pinned to Frankfurt,
Dublin, Ashburn, Umatilla, Singapore, Tokyo, Mumbai, Sydney and São Paulo, using
the [documented NTS region names and TLS ports](https://www.twilio.com/docs/stun-turn/regions).
The [global endpoint selects a low-latency region](https://www.twilio.com/docs/stun-turn/api#global-low-latency-gll-and-region-pinning).

`python3 tools/test-clone-turn.py --streams` tests authenticated allocation and
bidirectional delivery over UDP, TCP and TLS with direct peer UDP blocked, one
rejected relay, and an all-rejected negative control. It also exercises provider
rotation, stale generations, token expiry and nonblocking refresh.
The TLS case delays its handshake to exercise queued request retransmissions,
and a separate TLS case blocks external UDP on both peers.
Run `python3 tools/test-turn-stream.py` for fragmented/coalesced frames, TLS trust /
hostname rejection, and cancellation during a held TLS handshake.
`python3 tools/test-context-https.py` checks complete HTTP replies across TLS
records, length/chunked/close framing, and bounded cancellation/truncation.
HTTPS signaling/token replies allow up to 32 KiB of headers/trailers and 1 MiB
of body; incomplete replies fail without exposing partial data as success.

For a bounded live provider test, supply a private `JUGGLUCO_TURN_LIVE_JSON` array
using the same relay-entry schema, then run `python3 tools/test-clone-turn.py --live`.
The diagnostic passes credentials through standard input, not command arguments,
and requires selected relay routes plus bidirectional delivery. It does not replace
a real two-phone test across different networks or a long-running Android sleep /
network-switch test.

All callers of `signed-build.yml` must retain `secrets: inherit`: GitHub currently
resolves the reusable job's environment secrets as empty without explicit secret
forwarding. Keep signing values in `production-signing`; its main-only policy and
the reusable job's trusted-main guard still apply. Publication remains a separate
job without the signing environment.

Set `DISTRIBUTION_LICENSE_APPROVED=true` in that environment only after confirming
redistribution rights for the JNI inputs below (the owner has enabled it).
This blocks new binary uploads, including Actions artifacts. No new binary archive
or keystore was uploaded while setting up the pipeline.

## Request a signed dev build

Use **Actions → Signed dev build → Run workflow**, branch **main**, choose
one of the five targets and optionally enter a PR number. Empty PR number builds
main. For example:

```sh
gh workflow run dev-build.yml --ref main -f target=phone
gh workflow run dev-build.yml --ref main -f target=phone -f pr_number=547
```

JetFoxy has repository read access and does not need write access. The owner and
JetFoxy can post an exact `/build-dist phone` (or another target) comment on any
issue or PR. The allowlist uses immutable GitHub user IDs in
`scripts/dist/request.py`. Other comments are ignored. Comments are parsed as
JSON data; they never become shell code or supply a source ref. A comment on a
PR requests **that PR's exact head**, including fork PRs; a comment on an ordinary
issue requests main. Closed PRs, non-main targets and merge conflicts are rejected.

For a PR build, open the run, inspect the source SHA linked in the request summary
and approval job, then choose **Review deployments → production-pr-review →
Approve and deploy**. Only the owner can approve. Review the **entire snapshot**,
including Gradle, shell/native build code, submodules and dependencies: approving
it explicitly trusts that code with the production signing key. Approval of
ordinary PR CI is separate and grants no production signing access. The workflow
definition/controller always comes from main, not the PR.

The PR must remain open at the captured head/repository; changes while waiting
or building reject the run. Request again for each revision: an old approval never
selects a newer head. The APK tests the PR tip, **not** a synthetic merge with
newer main; rebase first when integration with current main matters. The signing
job uses the existing four environment secrets and canonical `build-dist.sh`/
Gradle signing. A trusted-main verifier independently checks the production pin,
package/version, both ARM ABIs and inventoried JNI bytes before artifact upload.

Artifacts are named `distribution-pr547-phone-<full-head-SHA>` for PRs and
`distribution-main-phone-<full-source-SHA>` for main. The actual APK files are
`Glucy-test-pr547-<12-character-head-SHA>-phone.apk` or
`Glucy-test-main-<12-character-source-SHA>-phone.apk`; other variants end in
`phone-dub`, `wear`, or `wear-dub`. Each archive includes `build-info.json` with
the full source commit, named APKs and their checksums; PR metadata also records
the trusted controller commit and signing certificate. Renaming copies preserves
the signed APK bytes and canonical local/release build outputs. These
APKs **update the matching existing installation**, retaining its data; a
normal-phone APK cannot update a dub installation. Android can reject a downgrade
if the tester already has a higher versionCode; update the PR's version normally
if needed. A production-signed PR test build is installable but still needs the
relevant device/sensor testing. It is not published as a release or updater entry.

For Wear OS setup, a PR phone build includes the matching Wear APK from that
same build, even for `/build-dist phone`. Local debug phone builds also carry
their debug companion. This increases the phone APK size and builds the Wear
variant during packaging. On Android 12 or later, open **Wear OS → Set up a
watch** and use **Pair new device** on the watch. Published releases and
nightlies still download the matching companion from their release.

Download the ZIP from the run's **Artifacts** section (7-day retention), or use
`gh run download <run-id>`. Agents acting through the owner's GitHub credentials
can use the CLI command. Workflow dispatch requires repository write access,
which is why the comment command exists for JetFoxy. No PAT or GitHub App is needed.

After a successful comment-requested build, GitHub Actions automatically replies
on the requesting PR/issue with a direct artifact ZIP link, its expiry, the exact
source commit and a test-build warning. Download requires GitHub sign-in. A rerun
updates the same bot reply; failed/rejected builds never post a ready link.
Workflow dispatch continues to use the run's Artifacts section. The reply job runs
only trusted main code, has `issues: write` and `pull-requests: write` for issue/PR
replies plus `actions: read`, and has no signing secrets or `contents: write`.
The Actions App token needs the PR scope even though timeline comments use the
`issues/.../comments` API. Signing jobs retain read-only repository permissions.

## Automated nightlies

**Nightly prerelease** runs daily at **00:23 UTC / 05:23 Asia/Yekaterinburg**.
GitHub's scheduler can run late. Only the captured official main SHA is eligible;
its push or manually dispatched CI must have passed. If that SHA matches the last successfully published
nightly, the expensive build and signing jobs are skipped. A queued older snapshot
is also skipped; divergent main history fails for inspection. All commits merged
to main count as changes, including build/documentation changes. A failed build
or unpublished draft never advances the successful baseline.

The workflow automatically builds `build-dist.sh all`, verifies the same four
production-signed APKs plus `update-manifest.json`, and posts a prerelease titled
**Nightly YYYY-MM-DD**. Dates are UTC; tags are
`nightly-YYYY-MM-DD-<12-character-main-SHA>` so different snapshots on one date
do not overwrite each other. Notes start with an experimental/testing warning,
identify the exact source and link changes since the previous nightly. APK files
are named `Glucy-nightly-YYYY-MM-DD-<12-character-main-SHA>-phone.apk`,
with `phone-dub`, `wear` and `wear-dub` for the other variants. The manifest's
file entries use these published names. Nightly selection and retention still
recognize complete sets of previously published JugglucoNG APKs. Staging preserves
APK bytes and signatures. Regular releases keep their version-based names. Internal
APK version names/codes remain canonical; successive nightlies can show the same
app version. They update the matching existing app, so back up settings/data
before testing. They do not become GitHub's latest release or enter the normal
in-app updater, which excludes prereleases.

Signing uses the existing main-only `production-signing` environment. The separate
`nightly-publication` job has `contents: write` and no signing material. Unlike a
regular release, publication has no approval gate: requesting unattended nightlies
authorizes publication of these trusted main snapshots. PR signing still requires
its separate owner gate. The same protected TURN input is used for nightly builds.

The **three most recent published nightlies** are retained. Cleanup deletes only
this automation's marked, dated prereleases and their tags; it preserves regular
releases, unrelated prereleases, drafts, and any pinned vendor baseline. Retention
also runs on skipped-build days so failed cleanup can recover. This keeps normal
releases visible in the existing updater's 15-release window. Regular release
preflight ignores only these identified nightlies, allowing the same committed
version/code to be promoted after testing; normal version-increase rules still
apply against regular releases.

To run the same change/CI checks now rather than wait for the schedule:

```sh
gh workflow run nightly.yml --ref main
```

There is no force/rebuild or arbitrary-ref input. If CI is pending, wait for it
and retry. Failed uploads leave a hidden draft/tag, as with regular releases:
inspect/remove that failed draft/tag before retrying the same snapshot on the
same UTC date; the next day's dated tag can retry without overwriting it. Vendor
bootstrap state blocks remote nightlies until the documented local release and
new-baseline procedure below is complete.

## glucy.org update mirror

Fresh sideloads enable automatic metadata checks against the official GitHub release feed.
Checks run at the selected interval (daily by default, or every 2, 3 or 7 days), including
before the first automatic check; **Check now** remains immediate. Downloads and installation
remain manual. Existing choices are preserved, and a custom update source requires explicitly
turning on **Check automatically**.

Once deployed, the independent mirror can be selected under **App updates → Update source**
by entering `https://glucy.org/updates/stable/update-manifest.json`. The app does not offer
an unverified preset. GitHub remains the default with its existing SourceForge fallback;
custom sources are unchanged. The website's `/releases.json` is a separate manual-download
feed, not an app manifest.

Suggested nginx mapping: serve `/updates/` from `/srv/glucy/updates/` with a
read-only nginx worker and a separate deploy user. Keep this tree outside the
website's Git checkout and expose neither staging directories nor credentials.

| Public path | Server path under `/srv/glucy/updates/` | Contents |
| --- | --- | --- |
| `/updates/stable/update-manifest.json` | `stable/update-manifest.json` | Schema-1 manifest for the latest non-prerelease |
| `/updates/releases/<tag>/<file>.apk` | `releases/<tag>/<file>.apk` | Exact signed bytes of each published phone APK |

Seed the mirror before shipping the app preset. Start from an already-published
regular GitHub release. Copy its phone APKs and schema-1 manifest, keeping the
application IDs, filenames, version code, sizes and SHA-256 values intact. Set
each manifest artifact's `url` to `../releases/<tag>/<file>.apk`; optionally
include the published release notes in the top-level `notes` field. Do not send
the updater back to GitHub for APK bytes if the mirror is meant to work when
GitHub is unreachable. Wear is distributed separately and is not in this manifest.

Publish immutable APKs first and verify size and SHA-256 against the GitHub
manifest, then atomically replace the stable manifest on the same filesystem.
Serve that manifest as JSON with revalidation (`Cache-Control: no-cache`);
versioned APKs can be cached. Keep older versioned files available for downloads
in progress. Verify the public HTTPS JSON and both phone downloads before
shipping the preset. Never point this feed at nightlies, signed PR builds or
other prereleases: a standalone manifest has no prerelease filter.

The first mirror can be seeded manually. Automate it separately after successful
regular release publication, using a deploy credential restricted to this static
tree, not the Android signing key. Cover manual prerelease promotion as well as
workflow publication (or reconcile the latest published regular release
periodically); serialize writes and reject a version-code rollback.

## Publish a release

1. Commit/merge the desired `appVersionName` and increased `appVersionCode` on main.
2. **Actions → Release → Run workflow**, branch **main**; enter the exact version
   as the tag and optionally select prerelease.
3. Approve the `release-publication` job when prompted.

The workflow snapshots the trusted main SHA; no user-supplied checkout ref is
accepted. It rejects an existing tag/release, version/tag mismatch and a
versionCode no greater than a previous release manifest. It builds all four
APKs through the shared build, verifies the downloaded set again, runs the
existing `make-update-manifest.sh`, and validates manifest contents against APKs.
The schema remains 1, with only the two phone entries; Wear stays out of the
phone updater. Versioned public files use `Glucy-<tag>*.apk`. Test and nightly APKs
also use the Glucy prefix. Internal Gradle outputs keep their original names.
The default release is latest even with an `-Alpha` name, matching 1.2.2; prerelease is explicit.
A committed `docs/releases/<tag>.md` supplies the regular release notes when present.
Otherwise generated release notes compare against GitHub's latest published non-prerelease,
including when the new version is marked prerelease. Nightlies and other
prereleases cannot become that changelog baseline. Nightly notes keep their
separate previous-nightly comparison.

After successful versioned publication, the workflow refreshes the README's
marked download links and version button. The primary download is the newest
published versioned release, **including prereleases** and excluding nightlies or
drafts; all four links use the existing versioned APK names from that release.
The download button shows that release's version. A secondary button links to
nightly builds. Promoting a prerelease keeps the same version and APK links,
so the README needs no change for promotion.

The existing updater filters out GitHub prereleases but scans **all** non-prereleases,
not just GitHub's "Latest" release. Keeping a version prerelease is the compatible
way to hold it back from installed clients while offering it for manual download.
`--latest=false` is not an updater holdback, and removing the manifest is insufficient
because older clients can fall back to APK filenames. README selection does not
change release flags or updater eligibility. Release-note comparison continues to
use the last non-prerelease, independently of manual download selection.

To promote an existing release, open GitHub Releases, edit it, clear **This is a
pre-release**, and choose **Update release**. This makes the same APK eligible for
the app updater without rebuilding or renaming it.

**Refresh README downloads** handles manual publication/promotion and independent
retries. Both update paths read the README and version button at the same main
commit, preserve unrelated edits, and publish both files in one commit. A
non-fast-forward ref update fails safely if main changes concurrently. They use
`contents: write` and `actions: write` to dispatch the existing read-only main CI
for a bot README commit; no new credentials or signing secrets are involved.
Nightlies still require passing CI at the exact main SHA. For a local documentation
edit, run `python3 scripts/dist/update-readme-downloads.py --local`.

The post-publication refresh and standalone refresh share the `readme-downloads`
job concurrency group. Each selects the latest release after acquiring that
lock, so a delayed older event cannot roll links back after a newer refresh.
The helper also captures main before reading releases. CI retry uses the newest
matching main push/dispatch run, as nightly selection does: a newer failed or
cancelled run requires a retry even when an older run succeeded.

Signing has `contents: read`. Only the separate approved publication job has
`contents: write`. That job creates a draft at the captured SHA, uploads the four
APKs plus `update-manifest.json`, then publishes. If an upload fails, the draft
remains hidden: inspect/remove the draft and its newly created tag before retrying.
It never overwrites existing release assets or silently retags an old version.

Protect main and require owner review for build/workflow changes; CODEOWNERS
identifies the trust-boundary files. An administrator who can edit main or the
protected environment is trusted with signing. Ordinary PR/fork CI has no signing
secrets. Signing workflow/controller runs must come from the main **branch**;
the explicit owner gate can additionally trust an exact PR snapshot. Requesting
an APK does not grant approval authority. No signing job has `contents: write`.

### Optional community release announcements

After the regular Release workflow verifies and publishes the complete asset set,
its separate `notify-telegram` job posts one formatted changelog to the official
[@glucyorg](https://t.me/glucyorg) channel. It reads the published release notes,
keeps complete bullets and headings within Telegram's 4096-character limit,
and links to the full GitHub release. When possible, changes from each section
are represented. Translated rename notices and verbose PR attribution stay on
GitHub. The post includes the [discussion group](https://t.me/glucy_chat).
Nightly/prerelease/draft builds are not announced. The existing 1.3.4 release is
already posted manually; no backfill or test post is necessary.

To enable the job, create a dedicated bot with [@BotFather](https://t.me/BotFather)
using `/newbot`. Add it as an administrator **only** in `@glucyorg`, enabling
**Post Messages** and no other administrative permissions. Do not grant the
bot access to the discussion group or signing environments. Save the new bot's
token directly through GitHub Actions' secret UI or the interactive, masked CLI:

```sh
gh secret set GLUCY_TELEGRAM_BOT_TOKEN --repo ctqvva/Glucy
```

Never paste the token into chat, commit it, or put it in a command argument. The
optional repository secret is injected only into the notification step, which
uses a read-only GitHub token. The publishing and signing steps do not consume
it. Removing the secret disables announcements. The bot token has no GitHub or
APK-signing authority.

An unconfigured bot, rejected Telegram request or unavailable Telegram service
never blocks release publication or README refresh. The notification sends once,
with no automatic retry: a timed-out request may have been delivered. Rerunning
jobs from a previous successful publication attempt does not resend. Inspect the
channel before manually posting after an ambiguous failure. Manual release
promotion outside the Release workflow is not automatically announced.

Discord uses an independent `notify-discord` job with the same publication
gate, changelog selection, no-retry behavior, and read-only GitHub token. In
your designated releases channel, open **Edit Channel → Integrations →
Webhooks**, create an incoming webhook for release announcements, and copy
its URL directly into the optional GitHub Actions secret:

```sh
gh secret set GLUCY_DISCORD_RELEASE_WEBHOOK_URL --repo ctqvva/Glucy
```

Use the official `https://discord.com/api/webhooks/…` URL; do not share the
URL in chat or commit it. The webhook needs no server-wide bot privileges.
One formatted embed links back to the full release, and notifications never
ping individual users, roles, or everyone. Removing the secret disables
Discord only. Existing releases are not backfilled.

## Private JNI inputs: inventory and provenance boundary

The initial `scripts/dist/build-inputs.json` inventories **32 files / 43,099,388 bytes**:
17 `armeabi-v7a` and 15 `arm64-v8a` libraries under `Common/src/main/jniLibs`.
That original set included legacy libraries without active callers. The current
inventory retains **8 files / 10,882,258 bytes**, four inputs per ARM ABI.
See the [per-library retirement audit](obsolete-native-libraries.md) for the
26 removed paths. These include the Libre 1/2 and CareSens Air vendor libraries
replaced by managed drivers.

Those initial files matched byte-for-byte the corresponding entries in **all four**
1.2.2-Alpha APKs. The current baseline is the published **1.2.3-Alpha** primary phone
APK, which supplied `libCALCULATION.so` for both ARM ABIs and contained the former
**34 files / 44,216,417 bytes** input set. Its pin remains unchanged after retirement.
Restoration downloads that APK and checks its whole-file SHA-256 from the inventory,
then extracts only explicitly named library entries and checks size/hash again.
No dynamic library from dependency AARs or locally compiled `libg.so`
is extracted. `--apk <downloaded-source.apk>` supports offline restoration.
An existing different local file is never overwritten.

No private assets repo, download token, secret archive or standalone binary upload
is needed. Keep the pinned release asset available: a missing or changed
source fails closed. Use the lifecycle commands below when legitimate input versions change; do not
edit hashes by hand or silently follow the latest release. File hashes
are public metadata, not binary contents or credentials.

The ARM inventory contains `libinit`, `liblibre3extension`, `libcrl_dp`,
and `libc++_shared`.
`removedFiles` prevents restoration from bringing retired inputs back into a
clean checkout; stale inputs fail distribution preflight. Gradle excludes retired
names from all JNI sources, and APK verification rejects those names in any ABI,
including libraries arriving from transitive AARs. An exact ABI/path explicitly
re-added to the active inventory is exempt from retirement exclusions and must
still match its inventoried hash; copies in other ABIs stay blocked. Neither x86 ABI is
part of the distribution. The redundant `src/libre3/jniLibs` source is inactive;
`src/wearSi/jniLibs` points to an empty old mobileSi directory locally. The Gradle
Sibionics vendor exclusion patterns contribute no files in the active inventory.
Public native source/submodule and Maven dependencies supply all other inputs.

The owner has enabled the redistribution approval flag and, on 2026-10-07,
explicitly confirmed redistribution rights for the two `libCALCULATION.so` copies
supplied from Juggluco 11.3.0-log. This records the owner's authorization; existing
public APKs and checksums alone do not establish licensing rights. Review rights
and provenance again when adding or replacing vendor inputs.

Two other ignored local inputs exist: `net/ICE/turnservers.local.hpp` and
`twilio.local.hpp`. They are optional credential overrides, **not required build
inputs**, and are intentionally never restored. Canonical distributions define
`JUGGLUCO_DISTRIBUTION` so native code ignores these local headers even on the
owner's checkout; they instead require the explicit relay-only TURN input above.
Users can configure their TURN server in app settings. Ordinary
local Gradle development builds retain the optional overrides. No contents or
credential hashes from these headers are recorded.


## Update vendor library → test → release → new baseline

Keep maintaining the actual binaries in the ignored
`Common/src/main/jniLibs/{arm64-v8a,armeabi-v7a}/` directories. Restore the full
current set before editing it; a clean/partial checkout is not an inventory source.
Review redistribution rights and provenance for every added/replaced library.

1. Add/replace/delete the desired `.so` files, then run:
   ```sh
   scripts/update-build-inputs.sh
   scripts/build-dist.sh all --no-daemon --no-configuration-cache
   ```
   The updater scans both ARM directories and computes all names, sizes and hashes.
   It checks the pinned old APK and writes **only public metadata**. For offline
   regeneration use `--apk <the-existing-pinned-source.apk>`. No binary is copied
   into Git. Inventoried libraries are automatically exempted from Gradle stripping,
   so a new filename retains its exact bytes. Run the relevant sensor/runtime tests
   as well: APK/hash checks do not prove that a changed vendor algorithm works.
2. Commit the generated inventory and any necessary code/version changes in a PR;
   bump the app version/code for the upcoming release. Keep the `.so` files ignored.
   Review the metadata diff, including removals. Deletions get automatic
   `removedFiles` entries; builds reject APKs that still contain those retired files.
3. If the pinned APK supplies every remaining file (including ordinary removals),
   Actions still works: merge and use the normal Release workflow. If a new hash
   is unavailable, the updater records `bootstrapRequired: true`. Ordinary CI audits
   that state against the real pinned APK, but signed Actions builds fail clearly;
   they never accept missing files, unpinned replacements, or fallback signing.
4. For that first changed-input release only, after the PR is merged, use a clean
   checkout at the current remote **main SHA**, with the updated ignored libraries
   still present and the existing local production signing configuration:
   ```sh
   scripts/release-local.sh                # version/tag read from Common/build.gradle
   # optional: scripts/release-local.sh --prerelease
   ```
   This owner-only command checks GitHub identity, the protected licensing flag,
   clean source/main SHA and unused/increasing version first. It runs the canonical
   `build-dist.sh all`, checks the inputs/source again, and uses the same verified
   manifest/draft/upload/publish helper as Actions. It creates no vendor archive and
   uploads only the normal five release assets. The explicit owner invocation is
   the approval for this exceptional local publication; GitHub's environment
   approval remains in place for normal Actions releases. Failed uploads leave a
   hidden draft/tag to resolve before retrying, exactly like the normal workflow.
5. After the release is published (normal Actions or local bootstrap), run:
   ```sh
   scripts/update-build-inputs.sh --baseline <published-version>
   ```
   It downloads the published primary phone APK, verifies the production certificate,
   version, both ABIs, every desired library hash and absence of removed libraries,
   then computes/pins the whole APK checksum and clears bootstrap state. It will
   not pin a draft, unpublished local APK, wrong certificate or mismatched library
   set. Commit this metadata-only change in an owner-reviewed PR. Once merged,
   clean runners restore from that checksum-pinned release again; no private repo,
   private download token, temporary binary secret or manual JSON editing is needed.

Restoration never deletes or overwrites different local binaries. For a checkout
left at an older library set, deliberately apply the vendor edit there or use a
fresh checkout before restoring. Keep removal entries until the file is explicitly
re-added by the updater; they prevent stale packaging even after rebasing.

### Historical example from PR #542

The CareSens Air inputs in this example are now retired in both ABIs. The
pinned APK still supplies the active inputs. The earlier workflow below
documents how the baseline was established. [CareSens Air managed collector](caresens-air-experimental.md)

The vendor-only bootstrap below is now complete: the owner-authorized copies are
inside the published 1.2.3-Alpha prerelease and pinned in the inventory. Fresh
checkouts can run `scripts/restore-build-inputs.sh` normally. Rebase the driver PR
onto this baseline, request `/build-dist phone` on that PR and approve its exact
head to test it before merging the driver. The baseline release itself contains
the libraries but does **not** include the Air driver. The following describes
the procedure used to establish it, and applies to the next new library/hash.

Rebase the driver PR onto current main first so it contains the current canonical
build scripts. In that checkout, restore the existing inputs **before** adding
the new library:

```sh
scripts/restore-build-inputs.sh
# Obtain approved/provenance-checked copies for both ABIs and place them at:
# Common/src/main/jniLibs/arm64-v8a/libCALCULATION.so
# Common/src/main/jniLibs/armeabi-v7a/libCALCULATION.so
scripts/update-build-inputs.sh
git diff -- scripts/dist/build-inputs.json
git add scripts/dist/build-inputs.json
git commit -m 'Inventory CareSens Air vendor algorithms'
scripts/build-dist.sh phone --no-daemon --no-configuration-cache
```

The script records both files' exact sizes/hashes automatically. Since 1.2.2's
pinned APK does not supply them, it also records `bootstrapRequired: true`.
This is expected. Local builds work with these exact ignored files; share only
the verified `build/dist/phone/*.apk` with the tester once redistribution of the
new algorithm **inside that APK** is authorized. Do not upload the standalone
libraries or use `git add -f`. This PR requires both ARM binaries; a missing Air
algorithm can still compile and pair but cannot produce glucose. Verify the
vendor ABI/exported algorithm against the driver and perform real-sensor tests.

**`/build-dist phone` cannot fetch new bytes from your laptop.** For this bootstrap
state, it fails at restoration rather than shipping an APK without the algorithm.
An Actions artifact is not a vendor baseline, and requesting a signed build is
not a grant of redistribution rights. The existing licensing flag does not
establish rights for this newly added library.

After testing, merge the inventory/driver/version changes. At clean current remote
main with the ignored libraries still present, run `scripts/release-local.sh` as
above. Use `--prerelease` if the first published baseline should remain a testing
release. Then run `scripts/update-build-inputs.sh --baseline <published-version>`
and commit/merge that metadata PR. Actions can now reproduce the same libraries
from the pinned published phone APK, including subsequent approved PR test builds.
A bootstrap prerelease already reserves its version tag; promote that existing
release in GitHub when ready, or bump the version for a later normal release.

If you need **Actions testing before merging the Air driver**, put just the
generated inventory and version bump in a separate owner-reviewed PR to main.
Publish its local bootstrap prerelease with the new ignored libraries, then merge
the new-baseline metadata PR. This makes the library available reproducibly
without activating the driver. Rebase #542 onto that main and request
`/build-dist phone` there; the usual exact-head owner approval then builds the
unmerged driver with the new library. No temporary binary upload mechanism is
needed. Local testing above is the shorter path when cloud testing is unnecessary.

For a **replacement**, overwrite the ignored file(s) and run the same inventory,
local-test and bootstrap/rebaseline sequence. For a **removal**, delete the file(s),
update the driver as needed and run the updater: it records `removedFiles` and
rejects stale APKs that still contain them. Removal alone normally keeps Actions
working against the old baseline, because all remaining bytes are still present
there. Never regenerate from a partially restored checkout: absent libraries
would look like intentional removals.
