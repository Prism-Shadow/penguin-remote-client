# Desktop Releases

Standard release versions target `https://go.penguin.ooo`. Explicit versions in
the form `0.1.3-staging.1` target `https://107-173-122-149.sslip.io` for end-to-end
testing. The version selects the same service for all platform packages, signing
reports and the release manifest. The app has no end-user environment switch.
Developer-only local builds may override `PENGUIN_REMOTE_GO_URL`, but a mismatched
signed build cannot pass release-channel verification.

Staging releases are test-only prereleases and are never marked Latest. Configure
staging Penguin Go downloads with the explicit `releases/download/<tag>/<asset>`
URLs, not `releases/latest/download`. Existing releases remain unchanged. A later
production release needs a new version, full platform build and explicit approval;
never relabel a staging binary as a production build.

## Procedure

1. Set `desktop/package.json` to the intended version. Review any dependency
   changes and update the third-party inventory if needed.
2. Commit and push the reviewed source to `main`.
3. Push a matching `desktop-v<version>` tag pointing to that commit.
4. The workflow tests the source, including Linux Go race checks, and builds
   Windows x64, macOS x64/arm64 and Linux x64 on matching runners.
5. Each build verifies the embedded service address, native binary and notices.
   Windows releases require EVSign Authenticode signatures. Both macOS architectures
   require Developer ID signing, App notarization and stapling, and DMG notarization
   and stapling. Missing credentials or failed verification stop the release.
6. Only a complete matrix prepares a draft prerelease, uploads all seven required
   installer/archive assets plus signing verification reports, download probes, checksums and source
   manifest, then verifies the uploaded files before publication. Stable versions
   become full releases marked Latest; versions with a prerelease suffix remain
   prereleases and do not become Latest. Reports bind verified artifacts to their final
   SHA-256 digests and the source commit before the release manifest claims signing.

Pull requests and main pushes run checks, not releases. Manual workflow runs
build downloadable Actions artifacts but do not publish a GitHub Release.
Release-write permission is limited to the final publishing job. Manual runs expose
`require_windows_signing` and `require_macos_signing` inputs, both false by default;
enable them to rehearse signing without publishing. Matching `desktop-v*` tag builds
always require both. Pull request and main-branch checks do not use signing secrets.
Manual runs may set `windows_only` to test a Windows signing change without
rebuilding macOS and Linux. This option never reduces the formal tag release matrix.

## Alibaba Cloud OSS Asset Mirror

After the tag release job successfully publishes the GitHub Release, its independent
`mirror-oss` job calls `oss-mirror.yml`. It downloads the published assets from GitHub
and mirrors the same bytes; it never rebuilds, signs, notarizes or modifies the Release.
It does not rely on a `release` event: GitHub does not start another workflow from a
Release created with `GITHUB_TOKEN`. PRs, ordinary main pushes and the original manual
desktop build/signing rehearsals cannot invoke the OSS publisher. A mirror failure
leaves the already published GitHub Release available and can be retried separately.
Desktop update source selection uses the published GitHub and OSS assets as described below.

### Desktop Update Source Selection

The desktop shell discovers the stable target from GitHub Releases and the dedicated
Client OSS `latest.json` in parallel. A valid GitHub result takes precedence even when
the mirror points to a different version. When GitHub discovery is unavailable, a
validated OSS pointer may supply the stable target. If neither discovery succeeds,
the updater retains its standard GitHub provider. Preview builds, unsupported forms,
package-manager Linux installations and downgrades remain excluded.

Only a mirror pointer matching the selected tag enables OSS as a candidate. Both
feeds are pinned to that immutable `desktop-v<version>` directory. The shell reads
the existing three-row download manifest and verifies the 64 KiB probes on both
sources. If both succeed, it measures the GitHub 1 MiB probe first. GitHub wins at
256 KiB/s or above; below that speed, OSS wins only when more than 1.5 times faster.
A single reachable source wins directly. Unavailable probes keep GitHub first;
the confirmed same-version OSS feed remains a backup, including for historical
releases without probes. Probe success requires the exact size and SHA-256 and no
non-identity content encoding. Discovery and probes share a 26-second budget,
including response bodies, and use Electron's proxy-aware `net.fetch`.

One check/download cycle may switch sources once after a transport failure, missing
feed/asset or retryable HTTP error. Download fallback rechecks the exact offered
version and updater eligibility before downloading. Integrity, signature and version
mismatches stop the attempt and require a fresh check. Ordinary download failures
can be retried by the user. SHA-512 validation and Windows signature checks on new
downloads, cached installers and installation remain active. Downloads and restarts
still require separate user actions; switching does not install automatically.

Logs record the selected tag/source and any fallback. No bucket changes or release
rewrites are needed. Previously installed clients acquire this behavior only after
updating to a desktop build containing it through their existing update path.

### Environment Variables and Trust

Create this repository's `oss-production` and `oss-staging` GitHub Environments.
Both must define these **Environment variables**, independently of signing secrets:

| Variable | Value or purpose |
| --- | --- |
| `ALIYUN_OIDC_PROVIDER_ARN` | RAM GitHub OIDC provider ARN |
| `ALIYUN_ROLE_ARN` | Environment-specific production or staging RAM role ARN |
| `OSS_BUCKET` | Dedicated Client bucket; suggested name `penguin-remote-client-releases` |
| `OSS_REGION` | `cn-beijing` |
| `OSS_ENDPOINT` | `oss-cn-beijing.aliyuncs.com`; alternatively `oss-accelerate.aliyuncs.com` after acceleration is enabled |
| `OSS_PUBLIC_BASE_URL` | Bucket's Beijing public HTTPS origin, for example `https://penguin-remote-client-releases.oss-cn-beijing.aliyuncs.com` |

No bucket, upload endpoint or download origin is hardcoded in the publishing scripts.
An endpoint is a hostname without a scheme; the public base URL is an HTTPS origin.
Changing the upload endpoint does not require changing the public download origin.
Use the Client bucket rather than sharing the Harness release namespace.

Configure Alibaba Cloud OIDC with issuer `https://token.actions.githubusercontent.com`
and audience/client ID `github-actions`. Restrict the roles' trust to this repository
and the matching Environment subject:
`repo:Prism-Shadow@236323912/penguin-remote-client@1418319018:environment:oss-production` or
`repo:Prism-Shadow@236323912/penguin-remote-client@1418319018:environment:oss-staging`.
Environment deployment rules should allow the intended `desktop-v*` tags and the
reviewed branch used for manual mirroring. Use Environment protection rules to
control which source may request these roles. Each OSS job alone receives
`id-token: write` and `contents: read`; the mirror has no Release-write permission.
The Aliyun authentication action is pinned to commit
`1e5248c8d5d93a8781ac344a68e19a43341e79e6` and exchanges OIDC for temporary credentials.
`install-ossutil.sh` pins ossutil 2.3.0 and verifies its archive's SHA-256 before use.
Long-lived Alibaba Cloud keys are unnecessary.

The roles need only these object permissions in the Client bucket:

| Role | Actions | Object keys |
| --- | --- | --- |
| Production | `oss:GetObject`, `oss:PutObject` | `releases/*`, `latest.json` |
| Staging | `oss:GetObject`, `oss:PutObject` | `staging/*` |

Use RAM object resource ARNs `acs:oss:*:*:<bucket>/releases/*` and
`acs:oss:*:*:<bucket>/latest.json` for production, and
`acs:oss:*:*:<bucket>/staging/*` for staging. Neither workflow needs ListObjects,
DeleteObject or bucket-management permissions. Avoid additional policies that grant
the staging role production writes. Anonymous HTTPS GetObject on `releases/*` and
`latest.json` must be configured separately for public downloads; authenticated
round-trip success alone does not prove anonymous access. The bucket may remain
private with a narrowly scoped public-read policy. Do not expose `staging/*` publicly.

### Mirror Contract, Immutability and Latest

Every asset goes under `releases/<complete desktop-v... tag>/`, including installers,
archives, signing reports, `SHA256SUMS.txt`, `release-manifest.json`, published
`latest*.yml` feeds, blockmaps and the three download-source resources described below. Before any OSS write, the downloaded file set, sizes
and SHA-256 digests must agree with GitHub's asset metadata. Both metadata files
themselves are checked against GitHub too. The manifest must agree with the requested
tag/version and GitHub's full `target_commitish` source SHA. Its complete asset list
and `SHA256SUMS.txt` must agree with the downloaded contents. Required signing reports
and update feeds are determined by the trusted tag/source contract, then verified.

Historical exceptions are an explicit allowlist pinned to the source commits of the
audited tags, rather than inferred from manifest flags or missing files:

| Tags | Required signing | Required update feeds | Required probes and TSV |
| --- | --- | --- | --- |
| `desktop-v0.1.0`, `desktop-v0.1.1`, `desktop-v0.1.2` | Unsigned historical contract | None | None |
| `desktop-v0.1.3-staging.1`, `desktop-v0.1.3`, `desktop-v0.1.4`, `desktop-v0.1.5` | Signed and notarized reports | None | None |
| `desktop-v0.1.6` | Signed and notarized reports | All three feeds | None |
| All other tags from the updated release pipeline | Signed and notarized reports | All three feeds | All three files |

Only `desktop-v0.1.0` accepts the original `linux-x64` installer names. Historical
tag/source mismatches fail; new prerelease names do not inherit older exceptions.
Mirrors still use the original manifest and checksums and never regenerate metadata
from the current `desktop/package.json`. Removing all feeds or changing signing
flags cannot downgrade a modern release's requirements, even if all GitHub digests
and manifest/checksum entries have been updated to match. Unsupported/inconsistent contracts or
missing GitHub SHA-256 metadata fail closed. This separate public-Release validator
does not relax `verify-uploaded-release.mjs`: publication still requires an unpublished
draft prerelease and all existing signing, notarization, feed merge and upload gates.

Version objects use `Cache-Control: public,max-age=31536000,immutable`. An exact-key
GetObject checks any existing object: equal SHA-256 means skip; different content
means failure. New PutObject requests use `--forbid-overwrite` and every newly
uploaded object is downloaded and SHA-256 checked. If another attempt wins a create
race, the resulting object must still match. Authorization and network failures on
GetObject are not treated as missing objects. Partial mirrors can be retried; there
is no rollback by deletion or overwrite. Changed assets require a new release tag.

After all files pass, a stable, non-prerelease version that is still GitHub's current
Latest may update root `latest.json`. Prereleases, staging versions and historical
non-Latest mirrors never update it. The job checks GitHub Latest before transfer and
again immediately before writing. Automatic and manual entry points share the same
`penguin-remote-client-oss-production` job concurrency group across all tags; retries
cannot race another mirror writer. GitHub concurrency is a lock, not a FIFO queue;
check each requested run's result and retry a run superseded while pending. Do not
add another pointer writer outside this group.
The pointer uses `Cache-Control: no-cache` and is read back and verified too:

```json
{
  "schemaVersion": 1,
  "tag": "desktop-v0.1.6",
  "version": "0.1.6",
  "releaseBaseUrl": "https://penguin-remote-client-releases.oss-cn-beijing.aliyuncs.com/releases/desktop-v0.1.6"
}
```

### Download-Source Probe Resources

The release job runs `scripts/generate-release-download-manifest.mjs <tag> <output-dir>`
after merging final update feeds and before preparing checksums and the JSON manifest.
It generates these three files in the same release directory as the installers:

| File | Size or format |
| --- | --- |
| `probe-64k.bin` | Exactly 65536 bytes |
| `probe-1m.bin` | Exactly 1048576 bytes |
| `release-download-manifest.tsv` | UTF-8 without BOM, real tabs, final LF |

Probe bytes use PenguinHarness's deterministic SHA-256 block algorithm and the same
`penguin-harness release probe v1` seed (followed by NUL, decimal size, NUL and decimal
block counter). They are pseudorandom rather than zero-filled or copied from an installer.
The TSV contains exactly the following three rows; separators shown as `<TAB>` here
are real tab characters in the generated file, and hashes are computed from the files:

```text
penguin-release-download-manifest<TAB>1<TAB><full desktop-v tag>
probe<TAB>small<TAB>probe-64k.bin<TAB>65536<TAB><actual lowercase SHA-256>
probe<TAB>large<TAB>probe-1m.bin<TAB>1048576<TAB><actual lowercase SHA-256>
```

Preparation and draft-upload verification reject missing, malformed or modified
resources. All three appear in `release-manifest.json`, `SHA256SUMS.txt` and the
GitHub upload set. The OSS validator retains an explicit asset allowlist, checks the
TSV against the requested tag and actual canonical probe bytes, and mirrors GitHub's
original files without generating replacements. Only after every installer, metadata
file and probe passes OSS readback may the current stable Latest update `latest.json`.
Probe objects use `application/octet-stream` and add `no-transform` to the immutable
cache policy; no `Content-Encoding` is set by the publisher. The TSV uses
`text/tab-separated-values; charset=utf-8`.

The audited `desktop-v0.1.6` source remains pinned to its original contract, including
update feeds but no probes. Never append resources to that published Release, edit
its manifests/checksums or overwrite its immutable OSS objects. Enable this feature
with a new version containing this pipeline, such as `desktop-v0.1.7`; the package
version must be advanced as part of separately authorized release preparation.
Older audited releases keep their existing signing and feed requirements, and new
releases cannot downgrade the probe requirement by removing manifest entries.

After a new release and its mirror are explicitly authorized, verify and record:

1. The actual tag and all six URLs: GitHub `releases/download/<tag>/<file>` and OSS
   `releases/<tag>/<file>` for each of the three files above. Compare both probes'
   exact sizes and SHA-256 across sources, and verify the TSV hash against its release
   manifest. Confirm anonymous GET and HEAD for every file on both sources.
2. From browser pages at `https://go.penguin.ooo` and `https://token.penguin.ooo`, fetch
   and parse the OSS TSV for the same tag. Configure Bucket CORS separately to allow
   these two origins with GET/HEAD; metadata including `latest.json` and
   `release-manifest.json` also needs browser-readable responses. Anonymous HTTP success
   alone does not prove browser CORS access. This code does not change Bucket CORS.
3. Request bins with browser-like `Accept-Encoding` and confirm that no compression
   changes the transferred body size. Keep CDN/OSS transformations disabled for probe
   objects and verify the `no-transform` header. Pseudorandom content limits compression,
   but actual HTTP encoding and browser behavior still require live acceptance.

This resource support does not change Penguin Go pages or the client's updater source
selection. Local tests do not publish a new tag or establish real browser acceptance.

### Manual Mirror and Staging Validation

To fill or retry an existing mirror, run **Mirror existing desktop Release to OSS**
(`oss-mirror.yml`) with the full `tag`, selecting a reviewed branch containing the
mirror scripts. This dispatch only reads and downloads the existing public Release.
A missing Release, draft, invalid tag or incomplete/inconsistent asset set fails
before OIDC credentials are requested. It never invokes packaging, signing or
`gh release edit/upload/create`. A failed automatic mirror does not require rerunning
the original release build. Mirror scripts recheck GitHub metadata before OSS writes.

Run **Test desktop OSS staging permissions** (`oss-staging.yml`) to exchange the
staging role, PutObject/GetObject a unique `staging/<run>/oidc-probe.txt`, compare
contents and require AccessDenied for a unique production `releases/` key. A mistaken
policy can leave that production deny-probe object behind; fix the policy and remove
it manually using a separately authorized operator. The workflow never deletes objects.

For the exact `latest.json` denial check, staging first fetches the existing pointer
over anonymous HTTPS and submits those same bytes with `--forbid-overwrite`.
AccessDenied passes; FileAlreadyExists/409 fails because it indicates write permission
was granted. Other failures also fail rather than passing a denial check. On a new
bucket, HTTP 404 explicitly reports **PENDING / NOT EXECUTED** for this check, while
the staging round trip and `releases/` denial can pass. No fake production pointer is
created. Repeat staging validation after a real stable mirror has created `latest.json`.

Local offline coverage runs with `pnpm --dir desktop test`. Test fixtures mock GitHub,
OSS and public HTTP responses, use no real credentials and do not contact OSS.

### Real Integration Checklist — Not Yet Executed

Local tests do not verify the following. Perform these only after cloud configuration
is complete, the reviewed workflows are available on GitHub, and an operator has
explicitly authorized integration runs:

1. Check both Environments' six variables, deployment protections, bucket public-read
   scope, two roles' object policies, issuer/audience and repository/Environment OIDC
   trust. Confirm there are no broad inherited production grants on the staging role.
2. Dispatch `oss-staging.yml`. Confirm real OIDC exchange, staging byte equality and
   `releases/` AccessDenied. If the bucket has no real pointer yet, record the exact
   `latest.json` check as pending rather than fully passing permission acceptance.
3. Dispatch `oss-mirror.yml` for an existing public historical or prerelease tag.
   Compare every mirrored object's bytes/SHA-256 with the GitHub Release and confirm
   that the root pointer is not created or changed for a non-Latest/prerelease tag.
4. Mirror the real current stable Latest. Verify all version objects, anonymous
   downloads, immutable cache headers, pointer schema, `no-cache`, and matching tag.
   Rerun the same tag to verify safe idempotence. Repeat the staging pointer-denial
   check after the real `latest.json` exists.
5. During a separately approved future normal release, verify the complete signing,
   notarization, Release publication and dependent mirror chain. Exercise queued
   historical retry/new-version runs and verify GitHub Latest still controls the
   pointer. No tag push or release is needed merely to prepare this implementation.
6. If acceleration is later enabled, authorize a separate staging/mirror run with
   the accelerated upload endpoint and verify the unchanged Beijing download URLs.

Real OIDC, OSS transfers, production permission denials, cache headers, anonymous
downloads, workflow execution and concurrency behavior are **not yet executed** by
the local implementation or its offline tests.

## Signing Credentials

Use the same credential names and values as PenguinHarness, configured separately
in this repository's GitHub Environments:

| Environment | Secrets |
| --- | --- |
| `desktop-build` | `EVSIGN_KEY` |
| `apple-signing` | `CSC_LINK`, `CSC_KEY_PASSWORD`, `APPLE_API_KEY`, `APPLE_API_KEY_ID`, `APPLE_API_ISSUER`, `APPLE_TEAM_ID` |

`CSC_LINK` holds the Developer ID Application certificate in electron-builder's
supported format, normally a single-line Base64-encoded `.p12`. `APPLE_API_KEY`
holds the single-line Base64-encoded App Store Connect `.p8` key; CI decodes it into
a private temporary file and removes it even after failure. `APPLE_TEAM_ID` is
optional, matching Harness, and is verified against signatures when supplied.
The macOS job imports the certificate through electron-builder rather than using
a manually maintained keychain. Environment names alone do not share secrets
between repositories. Ensure environment policies permit `desktop-v*` tags and
the branches used for manual signing runs.

Signed macOS jobs on both architectures temporarily block outgoing UDP port 443
on their ephemeral runner so Apple's ticket service uses HTTPS over TCP. This follows the
[runner maintainers' workaround](https://github.com/actions/runner-images/issues/14924)
for HTTP/3 connection drops during stapling. Signing, notarization and stapling
verification remain required. Remove the workaround when the runner issue is resolved.
The same jobs install a temporary `xcrun` wrapper before packaging, covering both
electron-builder's application stapling and the final application/DMG validation.
Only ticket transport failures and timeouts retry, up to four attempts with 5, 15
and 30 second delays. Other `xcrun` commands pass directly to the system executable;
signature failures, rejected notarization and exhausted retries still block release.

### Windows signing tool and installer certificates

Windows downloads the [latest Windows CLI](https://mc.evsign.cn/evsign-client-cli-windows-latest)
from EVSign. Preparation and each signing hook require a `Valid` Authenticode
signature and a signer certificate. The SHA-256 and signer subject are logged
for diagnostics. Publisher rotation is allowed. Preparation receives only a
key presence flag. Only the signed Windows packaging step receives `EVSIGN_KEY`.

The CLI signer identifies the tool receiving the key. Check the installer signer
separately in the Windows signature verification logs. For a publisher rotation,
verify the final installer's SHA-512 against the update feed and its Authenticode
signature, then test an upgrade from an installed older build.

The native Go executable is signed once before packaging; electron-builder signs
the desktop executable, elevation helper, NSIS uninstaller and installer. Each
signing hook checks the resulting signature, including the temporary uninstaller.
As in Harness, missing timestamps are warnings. On macOS, Gatekeeper assessment
is reported as a warning, while signature, notarization and ticket validation
failures stop the signed build. Stale DMG blockmaps are removed after stapling.

The native copy is compared to its build source before bundle signing. A local
integrity receipt tracks final bytes after signing, so packaging verification
retains source and artifact integrity checks when macOS changes the Mach-O bytes.

An existing published version is never overwritten. A failed draft upload may
be retried only for the same source commit. All tag/version and asset-completeness
gates run before publication; failed platform builds leave no published release.

## Client Updates

Stable packaged clients check GitHub Releases after startup and every six hours.
Preferences shows the running version, check result and download progress. Download
and restart/install are separate user actions; ordinary quit does not install a
downloaded update. Installing restarts the desktop app and interrupts active remote
connections. Tunnel intent, authorization, cancellation and recovery logic are not
changed by the updater. Releases without an updater require one manual upgrade.

The Preferences badge marks an unviewed version. Opening Preferences dismisses it
for that version, regardless of download or installation. The receipt is stored
alongside the UI preferences and survives restarts; a newer version can raise a
new badge.

Windows x64 NSIS, macOS x64/arm64 and Linux x64 AppImage installations can update.
Development runs, preview/staging builds, unsupported architectures and Linux deb
installations use manual downloads. Stable clients never select prereleases or
automatically downgrade. Keep the `desktop-v<version>` tag convention and use a new
version for releases containing the updater; do not replace existing release assets.

Packaging declares the GitHub publish provider while retaining `--publish never`.
Each matrix job stages architecture-specific update metadata after signature and
notarization checks. The release job merges these snapshots into `latest.yml`,
`latest-mac.yml` (both ZIP architectures) and `latest-linux.yml`. DMGs remain manual
downloads and are excluded from the macOS update feed. SHA-512 and file sizes bind
the feeds to final package bytes; the release manifest and upload verification also
cover the feeds and available blockmaps. Missing or inconsistent feeds block release.

Windows uses the same Authenticode validity verification as PenguinHarness,
without pinning signing-service publisher names. Fresh and cached downloads are
verified before readiness and checked again before installation; invalid cached
installers are removed so a new check and download can recover. macOS retains
Developer ID signing and notarization requirements. Update
checks and downloads use Electron networking and its system proxy configuration.

Validate an installed older updater-enabled build against a newer signed build on
Windows, both macOS architectures and AppImage. Verify restart, installed version,
configuration retention, download retry and failure handling. Unit tests and package
verification alone do not establish actual installation acceptance.

## Acceptance Boundaries

Stable releases become Latest only after the full signing and upload checks pass.
Historical unsigned versions are immutable;
publish signed builds under a new version instead of replacing their assets.
Unsigned manual builds may carry ad-hoc macOS signatures; they are not Developer ID
signed or notarized and cannot pass the signed release gates. Signing does not
guarantee Windows SmartScreen reputation or complete platform installation acceptance.

Successful packaging and the native help smoke test are not full installation,
desktop UI, network or production-service acceptance. Complete platform install
testing and paired Penguin Go/frps/Gateway deployment verification before making
the feature generally available. Existing unbound desktop credentials require
a fresh sign-in. The client does not deploy any server service.

## Mobile update checks

Both clients check at launch and when returning to the foreground, at most
once per day after success or every 30 minutes after failure. On the connection options or
connection error page, tap the info icon at the top right to see the installed
version and check for updates manually.

For iOS, use the same incremental version for both Xcode marketing version
settings and the App Store Connect release, starting with 1.0.1. Continue to
increment the separate build number on upload. The app compares numeric version
components with the default US lookup for app 6843965446 and opens a region-free
App Store link. Availability in other regions can lag. TestFlight builds use
TestFlight for updates. Debug builds allow manual lookup.

For Android, increase both versionName and versionCode. The updater reads the
schema 2 Android pointer from OSS with GitHub fallback and checks the size,
SHA-256, package ID, version and current signing certificates before requesting
installation. The user grants installation access and confirms the update in
the system installer. Use the same release signing key for every production
APK and generate release metadata from the final signed bytes.

## Android signed releases

Create the GitHub Actions environment `android-signing` and restrict deployments
to the `main` branch. Set these four environment secrets from the signing backup.

| Secret | Value |
| --- | --- |
| `ANDROID_KEYSTORE_BASE64` | Single-line Base64 of the binary `android-release.keystore.p12` inside the ZIP |
| `ANDROID_STORE_PASSWORD` | `storePassword` from `keystore.properties` |
| `ANDROID_KEY_ALIAS` | `keyAlias` from the same file |
| `ANDROID_KEY_PASSWORD` | `keyPassword` from the same file |

Keep a secure offline backup of the key and passwords. Keep them out of source
control, logs and artifacts. The public certificate SHA-256 is pinned in
`scripts/android-signing.mjs`. Plan and test migration before the certificate
expires on 2036-12-27. Replacing the key alone breaks in-place updates.

Manually dispatch **Android release build** (`android-build.yml`). By default,
it runs tests and builds the unsigned APK and AAB without signing secrets or a public
download. For a new release select `main`, set `publish_android_release=true`
and leave `mirror_android_tag` empty. Only the signing job uses `android-signing`.
It checks the build checksum and APK alignment, signs with `apksigner` and
verifies the signer, package ID, release version and non-debuggable flag.
Only the signed APK is distributed. Use the versioned GitHub Release asset
for long-lived downloads.

Change `versionName` (stable X.Y.Z) and increase the positive integer `versionCode`
in `mobile/android/app/build.gradle.kts` for a new version. Both values come from
Gradle's original `output-metadata.json`. The publisher checks the signed APK's
SHA-256, signature and package metadata, creates a lightweight `android-v<versionName>`
tag at the workflow SHA, uploads a draft, checks asset sizes and GitHub SHA-256
digests, then publishes with `--latest=false`. It checks that `/releases/latest`
identifies a desktop release before and after publication. Only `desktop-v*` tags
trigger desktop publication.

GitHub assets include `penguin-remote-android-<versionName>.apk`,
`release-manifest.json` and `SHA256SUMS.txt`. The release manifest is also the
source of both latest pointers. It records `schemaVersion`,
`tag`, `versionName`, `versionCode`, `sourceCommit`, `apkFile`, `apkUrl`, `size`
(bytes) and `sha256`. New Android manifests use schema 2. The primary URL is
`https://download.qying.site/releases/android/<tag>/<apkFile>`. The backup
`githubApkUrl` is the exact GitHub Release asset's `browser_download_url`.
Both locations serve the same APK. The publisher checks the repository, exact
tag and APK filename before using the URL in queries and the workflow summary.
The OSS job verifies the downloaded APK again before writing any objects.
Unsigned versions 0.1.0 through 0.1.2 can only be restored as archives with
their original SHA-256 digests. Restoration verifies existing latest pointers
on GitHub and OSS and never creates or replaces either pointer.
The original `android-v0.1.0` asset retains its
`-unsigned.apk` suffix so that its published URL and checksum file remain valid.
The immutable schema 1 manifests for 0.1.0 and 0.1.1 keep their original GitHub
`apkUrl` on lookup and recovery. Mirroring an old tag never rewrites its links.

The tag, source SHA and existing bytes must match on retry. An interrupted draft
can accept missing assets. After a failed upload, the publisher rechecks the
draft ID, tag and source SHA. It removes only an empty, digest-free `starter`
placeholder for an expected file, by asset ID, after checking the other files.
Conflicts require investigation before proceeding.

### Find and download the latest Android APK

Read the public `latest.json` from the `android-latest` branch. The file is
created during the first successful Android publication. This lookup does not
need a GitHub login or a walk through Releases.

```powershell
$release = Invoke-RestMethod -ErrorAction Stop "https://raw.githubusercontent.com/Prism-Shadow/penguin-remote-client/android-latest/latest.json"
$release | Select-Object versionName, versionCode, sourceCommit, apkUrl, githubApkUrl, size, sha256
```

From the repository root, `node scripts/android-release.mjs latest` reads and
validates the same file in one GitHub Contents API request. It requires Node 24
and an authenticated GitHub CLI. A missing or malformed pointer fails the query.

```powershell
$json = node scripts/android-release.mjs latest
if ($LASTEXITCODE -ne 0) { throw "GitHub Android discovery failed" }
$release = $json | ConvertFrom-Json
$release | Select-Object versionName, versionCode, sourceCommit, apkUrl, githubApkUrl, size, sha256
```

To query the most recently verified mirror independently of the GitHub API,
read the Android pointer anonymously via the custom domain. OSS may be ahead of
GitHub until the final branch update completes.

```powershell
$release = Invoke-RestMethod "https://download.qying.site/releases/android/latest.json" -Headers @{ 'Cache-Control' = 'no-cache' }
$release | Select-Object versionName, versionCode, sourceCommit, apkUrl, githubApkUrl, size, sha256
```

After either query, download the APK and verify its size and digest in PowerShell.

```powershell
Invoke-WebRequest -Uri $release.apkUrl -OutFile $release.apkFile -ErrorAction Stop
if ((Get-Item -LiteralPath $release.apkFile).Length -ne $release.size -or
    (Get-FileHash -LiteralPath $release.apkFile -Algorithm SHA256).Hash -ne $release.sha256) {
  throw "APK integrity check failed"
}
```

### Android production configuration and recovery

- Bind `download.qying.site` to the Client bucket and maintain a valid HTTPS
  certificate. Allow anonymous GET for `releases/android/latest.json` and Android
  APKs, without redirects or transformations. Honor the pointer's revalidation
  policy. If the primary download fails, clients can retry `githubApkUrl` with
  the same size and SHA-256 checks. Keep desktop `OSS_PUBLIC_BASE_URL`, desktop
  feeds and root `latest.json` on the original origin.
- Reuse `OSS_BUCKET`, `OSS_REGION`, `OSS_ENDPOINT`, `ALIYUN_OIDC_PROVIDER_ARN`
  and `ALIYUN_ROLE_ARN` from the production environment above. Allow reviewed
  main deployments and the existing GitHub OIDC subject. Only the mirror job
  requests `id-token: write`. The publish and index jobs request `contents: write`.
  Allow the publisher to manage Android tags and Releases and the index job to
  create and fast-forward the `android-latest` branch.
  Configuration validation runs before tag creation.
- The documented production GetObject/PutObject grant on `releases/*` covers
  both archives and the Android pointer, including replacing that pointer.
  If the deployed policy only allows creates, permit replacement specifically
  for `acs:oss:*:*:<bucket>/releases/android/latest.json` and narrow any
  conflicting deny. If it covers only desktop prefixes, grant GetObject and
  PutObject on `acs:oss:*:*:<bucket>/releases/android/*`. Keep the existing
  desktop root `latest.json` policy. No additional listing or deletion is needed.

During publication the script checks all Android Releases for duplicate version
codes and requires a higher code for a new release. It streams Android records
from `gh api --paginate` and checks tag targets via GraphQL in batches of up to
50. Each scan rechecks the refs. A partial response, missing tag or mismatched
commit stops publication. After the OSS mirror verifies and updates its pointer,
the index job fetches the public JSON and checks it byte for byte against the
highest verified Release manifest before writing the same bytes to `latest.json`
on the `android-latest` branch. The first publication creates a root commit
containing the file. Later runs update the branch without force and read back
the result. Same-version retries with identical bytes do not add a commit.
The desktop workflows are scoped to main and desktop tags for push events.

The mirror downloads the published GitHub assets, verifies their checksums and
creates immutable objects below `releases/android/<tag>/` for the APK and
`release-manifest.json`. The job reads back the archived objects with temporary OIDC
credentials through ossutil and compares byte counts and SHA-256. Anonymous GETs
verify the APK via the custom HTTPS domain and GitHub. Only GitHub downloads may
redirect. A TLS, size or hash error on either download blocks both latest updates.
The mirror reads back the OSS pointer through ossutil and anonymous HTTPS before
the GitHub index job can run. A failed pointer readback or GitHub index operation
may leave OSS ahead. Retry the current tag to complete synchronization.

Use separate concurrency groups for GitHub Releases, Android OSS and the Android
GitHub branch. A historical mirror can fill its archive but skips pointer writes
when a higher release exists.
Before reporting a successful skip, the mirror reads both GitHub and OSS pointers.
It checks each distinct retained version against its Release by tag, including
the source SHA, manifest and APK metadata. The OSS pointer must match the
verified manifest byte for byte, including whitespace. A delayed listing, a valid
lagging OSS version or a missing first OSS
pointer is allowed. A withdrawn release or conflicting metadata fails the job
and leaves the pointers in place for investigation.

If the Release succeeds but a latest pointer or the OSS mirror fails, dispatch the same workflow on main with
`publish_android_release=true` and `mirror_android_tag=android-v0.1.3` (substitute
the original tag). This skips Gradle, signing and Release writes. The publish job verifies
the existing Release. The mirror verifies the requested tag and the index job
repairs the GitHub pointer only after OSS verifies the latest release. For a
historical backfill, retry the current tag separately to repair latest pointers.
Recovery works after the Actions artifact expires. Matching objects are reused,
missing objects are created, and a different existing archive or conflicting
equal-code pointer blocks the retry.
Use this path for historical backfill and superseded pending jobs too. Supplying
a mirror tag on another ref or without enabling publication fails the workflow
with an input error.

Run `pnpm --dir desktop test test/android-release.test.mjs test/android-signing.test.mjs` for offline fixtures.
Before rollout, verify the public raw GitHub pointer, anonymous APK downloads,
OSS JSON caching, tag and branch rules, RAM access and both desktop latest pointers
with an authorized production run.
