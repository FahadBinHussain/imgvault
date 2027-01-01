# ImgVault Android app

The Kotlin/Compose client for the ImgVault vault. Lives in `android/` inside
the same public repo as the Chrome extension and the web app — one repo, one
release train, three front ends.

## Build: CI ONLY, never on the Windows dev box

A local Gradle run drags the whole machine down (the Gradle daemon + AGP
+ Kotlin compile + AAPT2 on a 16 GB Windows box is what the plan calls a
"hang the PC" session). Every build happens in GitHub Actions
(`.github/workflows/android.yml`):

* `./gradlew :app:testDebugUnitTest` — the JVM unit tests
* `./gradlew :app:assembleRelease` — the signed APK
* the APK is published as a GitHub release asset (`android-v<versionCode>`)
* the update manifest (`web/src/data/android-release.json`) is rewritten and
  committed back, so `GET /api/app-release` always names the newest build

## The signing key is a secret, not a file

The release keystore is a PKCS#12 blob in the GitHub secret
`IMGVAULT_KEYSTORE_BASE64` (+ `IMGVAULT_KEY_ALIAS`, `IMGVAULT_KEY_PASSWORD`,
`IMGVAULT_STORE_PASSWORD`). It is NOT in this repo and never will be — the
CI job fails loudly when the secret is missing instead of shipping a
debug-signed APK that no phone could ever update.

The only readable copy lives in the vault (item
`github.com/FahadBinHussain/imgvault / android/imgvault-android.p12`:
keystore base64 + alias + store/key passwords). The old local folder
`Downloads\imgvault-secrets\` was deleted 2026-12-12 — secrets live in
the vault only; the GitHub secret is write-only, not a recovery copy.

## The update rules (do not "simplify" these away)

* the manifest's `minSupportedVersionCode` is **carried over** from the
  previous manifest — it is NEVER derived from the build being published. The
  floor is raised by an explicit edit of `web/src/data/android-release.json`,
  and only by hand.
* the APK is verified against the manifest's SHA-256 **before** it reaches
  the system installer; a mismatch deletes the file and aborts.
* the install goes through `PackageInstaller` with the **user action
  required** — a sideloaded app can never be installed silently. The prompt
  is the mechanism, not an obstacle.
* the app needs the `REQUEST_INSTALL_PACKAGES` permission, and the user has
  to allow "install unknown apps" for whatever app opens the APK.
* the app ships with **zero secrets**: the Neon connection string, the host
  API keys and the Telegram token are entered by the user in Settings and
  live in an EncryptedSharedPreferences file whose key is held by the Android
  Keystore.

### A publish needs a NEW versionCode

An APK is not byte reproducible, so rebuilding the same version and
re-uploading it replaces the published bytes under the same tag with a
different SHA-256 — and the manifest has to follow, which churns the branch
and leaves a phone that installed the first build with a hash the publisher
no longer serves.

The workflow therefore compares the `versionCode` with the published one
before it does anything: the unit tests always run, but the build, the
release and the manifest only happen when the `versionCode` is really newer.
**To publish a change, bump `versionCode` in `android/app/build.gradle.kts`.**

## The Neon wire shape

The gallery does NOT talk to the web app — it talks to Neon directly over
SQL-over-HTTP, exactly like the extension:

```
POST https://<host-with-first-dns-label-replaced-by-"api.">/sql
headers: Neon-Connection-String, Neon-Raw-Text-Output: true, Neon-Array-Mode: true
body:    { "query": "...", "params": [...] }
```

With those headers the answer is `{"fields":[...],"rows":[[...]]}` and EVERY
value is TEXT — numbers included. `core/neon/NeonClient.kt` owns that
conversion.

### A cell that holds JSON arrives as the JSON TEXT

`Neon-Raw-Text-Output` hands over EVERY value as a string, so a `jsonb`
column (`extra_metadata`) and a text array column (`tags`) arrive as the JSON
text itself — `"{\"isVaulted\": true}"`, `"[]"`. Reading such a cell with
`.jsonArray` throws, because the cell is a `JsonLiteral`:

```
Element class kotlinx.serialization.json.JsonLiteral
(Kotlin reflection is not available) is not a JsonArray
```

That is the crash the phone showed on 1.0.0. Read those cells with
`asJsonObjectOrEmpty()` / `asJsonListOrEmpty()` / `asJsonValue()`
(`core/neon/NeonClient.kt`) — they parse the text and never throw; a cell that
is not JSON reads as empty. `NeonTextTest.kt` pins the behaviour.

### Postgres writes a boolean as t/f

`is_video` and `is_link` come over as the letter `t` or `f`, not `true` or
`false`. A boolean cell that only knows `true` reads every video as an
image: the tile shows a broken picture icon and tapping it opens the image
viewer instead of the player. `asBooleanOrFalse()` reads `t`, `true`, `1` and
`yes` — keep it that way.

### The gallery and the vault split the rows

The gallery shows only the rows a normal user would see:

```sql
where deleted_at is null
  and left(id, 9) <> '__imgvault_'
  and coalesce(extra_metadata->>'systemType', '') <> 'secretVaultConfig'
  and coalesce(lower(extra_metadata->>'isVaulted'), 'false') not in ('true', '1', 'yes')
```

The same filters the web gallery runs (`web/src/app/api/images/route.js`). A
vaulted row keeps its plaintext columns BLANK, so it shows up in the gallery
as an empty tile with an id as its title — that is what "the gallery shows
192 vaulted items" looks like.

The vault configuration is NOT in the phone: it lives in the
`__imgvault_vault_config__` row (`extra_metadata->'secretVaultConfig'`), the
same place the web vault reads it from, so the passcode alone unlocks the
vault on the phone.

The endpoint rule was measured against the user's own database on
2026-11-26: `https://api.<region>.aws.neon.tech/sql` answers 200, and so does
the bare host; the api-prefixed form is what the JS client uses, so it is
what the Kotlin client uses too.

## ONE grid for every feed

`ui/grid/` holds the Google Photos grid, and it is the only place that knows
how a feed is drawn:

- `JustifiedLayout.kt` — the geometry (rows of tiles that share one height).
  It works on ANY item: the caller says how wide an item is (`ratioOf`) and
  which day it belongs to (`dayKeyOf`).
- `JustifiedGrid.kt` — the drawing: the date headers that stick to the top,
  the rows, the pinch that changes the density.
- `GridChrome.kt` — what a tile looks like without a picture, the video badge
  and the video placeholder.

The gallery (`ui/gallery`) and the vault (`ui/vault`) both draw THAT grid, so
they look and behave the same and one set of unit tests pins both
(`ui/grid/JustifiedLayoutTest.kt`). Do not copy the grid into a screen — a
second copy is a second thing to keep right.

Where the picture comes from is the caller's business: the gallery loads it
from a host url, the vault DECRYPTS it. The grid does not care.

### The vault's pictures are encrypted previews

The extension encrypts a small JPEG of every vaulted item and stores it in
`public.media_item_previews` (`item_id`, `preview_encrypted`). It is the same
single-shot AES-GCM container as the metadata — `iv || ciphertext || tag`,
base64 — but the plaintext is PICTURE BYTES, so it must not go through
`decryptMetadata` (that one decodes to text). `VaultCrypto.decryptPreviewBytes`
is the byte-level twin.

The grid asks for the tiles it draws, so the asks are collected into ONE query
per batch (`where item_id = any($1)`) — a scroll reads a page of pictures
instead of one request per tile.

A vaulted row keeps its plaintext columns blank, so the shape of the tile and
the day it belongs under come from the DECRYPTED metadata (width, height,
creationDate), with the day it was vaulted as the fallback.

## The vault crypto is a PORT, and it is pinned

`core/crypto/VaultCrypto.kt` is a Kotlin port of
`packages/shared/vaultCrypto.js` — that JS file stays the source of truth
(the repo's `check-shared-twins` rule). The port is pinned by
`app/src/test/java/com/imgvault/app/core/crypto/VaultCryptoTest.kt`, which
uses **golden vectors generated by running the real JS module** (fixed
passcode, fixed PBKDF2 salt, fixed master key). If the two ever drift, the
JS side wins and the test fails.

Never "improve" the crypto in the Kotlin file: the format is shared with the
extension and the web app.

## The vault key belongs to a vault configuration

The master key on the phone is stored in `SecureStore` together with its
BINDING — the `passHash` of the configuration it was unwrapped from
(`core/crypto/VaultKeyBinding.kt`). Without that binding a key from another
database, another account or an older passcode is indistinguishable from a
right key with dead data: every item fails with `BAD_DECRYPT`
(`error:1e000065`), which names the symptom and not the cause.

The check runs on every load: a binding that does not match the account's
current configuration drops the key, locks the vault and asks for the
passcode again. A key stored by an app that predates the binding counts as
stale on purpose — the safe move is to ask, not to guess.

The wrapped key is a CIPHERTEXT: compare its DECODED bytes (SHA-256 over the
decoded blob), never the base64 text. Re-wrapping the same master key with a
fresh IV gives different base64 and the same key.

### One unreadable item does not take the vault down

`loadVaultItems()` returns `VaultLoadResult(items, failed, total)`: an item
whose metadata cannot be decrypted keeps its place in the list and says what
is wrong with it, and the header counts them ("12 of 192 vault items could
not be decrypted with this vault key"). Throwing on the first bad row hid
the other 191 and turned a data problem into a broken screen — and the count
is the measurement that tells the two apart (0 failures = the key is wrong,
all of them = the data was written under another key).

## The Morph progress ring is a PORT too

`ui/update/BoloWavyProgress.kt` + `ui/update/BoloWavyRingMath.kt` come from
the bolo-keyboard app (the Material 3 Expressive wavy progress ring, the
numbers from M3 1.5.0-rc01). Only the package changed; the maths is pinned
by `BoloWavyRingMathTest.kt`. It needs `androidx.graphics:graphics-shapes`
(1.1.0 — that is the version that ships `Morph`).

### The vault detail screen had no video player

A vault video opened on its preview still and stayed there: the detail
screen only rendered the decrypted preview JPEG, with no `isVideo` branch,
no player and no call to `loadVaultBytes` anywhere in the UI. The preview
is a still — a video needs its decrypted blob.

The fix (1.0.8): the vault detail loads the video as a FILE and plays it
with ExoPlayer, the same player the gallery detail uses. The blob streams
from its host (Telegram via the Bot API `getFile` URL, or a direct TeraBox
link) through the IVG1 chunk decrypt straight into a cache file
(`loadVaultVideoFile`, `decryptVaultStreamToFile`) — it is never held in
memory whole, so a hundred-megabyte video does not need a hundred-megabyte
heap. The file is written to a `.tmp` sibling and renamed only when the
whole blob decrypted, so a cached file is always complete and a second open
reuses it. While the blob downloads the preview still is the poster with a
spinner and a "Loading the video…" label; a failure says why instead of
leaving the poster up. `VaultCrypto.kt` itself is untouched — the stream
decrypt reuses its chunk primitives (`parseVaultBlobHeader`,
`getVaultChunkLayout`, `decryptEncryptedChunk`) and is pinned by
`VaultRepositoryTest.kt` (single chunk, multi-chunk, legacy single-shot,
truncated blob fails loudly).

**1.0.9 follow-up (same day, found by testing on the phone):** the 19s
vault video still did not play — it failed loudly with "no bot token is
configured". The app ships with zero secrets, so the Telegram token is
empty until the user adds it in Settings, but the item ALSO has a TeraBox
copy and the code never tried it: Telegram was chosen first and its missing
token threw before TeraBox was reached. Now the video tries every host the
item lists — Telegram first when its token is configured, otherwise the
TeraBox copy — and when every host fails the error names them all
(`vaultVideoHosts`, pinned by `VaultRepositoryTest.kt`).

## 1.0.42 — duplicate check before upload, same rules as the extension (2026-12-02)

**Problem:** Android rows were uploaded with NULL hashes and no source URLs, so the extension's duplicate checks never saw them — the same file could be uploaded twice with no warning. **Fix:** `data/upload/DuplicateChecker.kt` (port of `nextgen-extension/src/utils/duplicate-detector.js` + `findVideoDuplicateInItems`) + `data/upload/FileHashes.kt` (streaming SHA-256; perceptual hashes via BitmapFactory, long edge ≤64px; pHash = 32×32 average-threshold — the extension's "legacy pHash" is NOT a DCT pHash). Rules: context phase on normalized source+page URL; exact SHA-256; visual pHash ≤100/1024, aHash ≤15/64, dHash ≤20/64, blocking at ≥2 matches — 3/3 "strong", 2/3 with pHash "likely", 2/3 without pHash "review"; single hash = possible; aspect-ratio gate 0.25; video rule = canonicalized URL OR filename+size OR SHA-256; trash rows count, system/vaulted/pending skipped. `UploadWorker` checks before upload unless `ignoreDuplicate`; a dup → FAILED + `duplicateBlocked`, never WorkManager-retried; QueueScreen shows "Upload anyway" → `uploadAnyway`. `insertUploadedItem` now stores the hashes/dimensions/source ($10–$17) so future dup checks see Android rows too.

**Deviation, deliberate and loud:** an undecodable image returns null and skips the visual hashes (logged) — the extension THROWS. Do not "fix" this to match the extension without asking.

**Test trap:** 2/3 hashes without pHash is "review", not "likely"; an aspect-incompatible match is "possible", not ignored — the first CI run failed on MY wrong expectations, not on code. `DuplicateCheckerTest.kt` (14 cases) pins both.

**Verified live 2026-12-02:** second share of an already-gallery image blocked as duplicate (the message bug there → 1.0.43).

## 1.0.43 — merged duplicate matches keep the visual numbers (2026-12-02)

**Bug:** sharing the exact same file twice produced a merged exact+visual match whose message read "0% similar (0/3 hashes: unknown)" — the merge kept the exact call's empty defaults. **Fix:** in `DuplicateChecker.kt`, merging a second match type also takes the new call's similarity/matchCount/visualStrength/matchedHashes (mirrors the extension's `addMatch` overwrite). Pinned by "exact plus visual merge keeps the visual numbers" in `DuplicateCheckerTest.kt`. **Verified live 2026-12-02:** re-share of `img_1_1759412896130.jpg` → FAILED with "Duplicate image detected! (1 unique items found) • img_1_1759412896130.jpg — exact file, visually identical (100.0% similar (3/3 hashes: pHash, aHash, dHash))" + "Upload anyway".

**Manifest lag (not a failed publish):** right after the release, `GET /api/app-release` still showed 1.0.42 — the manifest commit lands after the release; re-check before declaring a publish broken.

## 1.0.44 — trash on Android: soft delete, restore, permanent delete with host cleanup (2026-12-02)

**Problem:** Android had no delete at all — the audit P0 #1. **Fix:** port of extension `storage.js` `moveToTrashNeon` / `restoreFromTrashNeon` / `permanentlyDeleteNeon` / `deleteVaultItemNeon` + `background.js` `deleteVaultBlobFiles` / `deleteTelegramPosts` / `permanentlyDeleteItem`. New `data/trash/TrashLogic.kt` (pure logic, 15 unit cases) + `data/trash/HostDeleter.kt` + `ui/trash/TrashViewModel.kt` / `TrashScreen.kt`; gallery top bar gains a trash icon, DetailScreen and VaultDetailScreen gain Delete buttons. Soft delete sets `deleted_at`, collection count −1 (clamped with `greatest(0, …)` like the web, not the extension's unclamped increment); restore clears it and re-vaults when vault provenance exists; permanent delete runs the host cleanup FIRST (a throw keeps the row in trash), then deletes the row, then the vault preview row for vault items. Empty trash iterates and aborts on the first throw, like the extension.

**Host cleanup — Android goes further than the extension on purpose:** the extension's trash flow never deletes the TeraBox gallery copy (audit P0 #3) — Android's `HostDeleter` DOES delete it, plus vault blobs (TeraBox via fs_id → strict root listing → path → delete; Telegram via encryptedBlobMessageId), Telegram gallery posts, ImgBB (fail-closed: confirmed only on an empty/non-JSON/no-error body), Pixvid (best-effort). Filemoon/uDrop gallery copies and a TeraBox copy with no stored path/fsId/dlink-fid are loud manual warnings returned to the UI; the row delete still proceeds.

**Traps:** TeraBox delete is ONE path per filemanager call — a batch containing an already-gone path fails everything (errno 12, measured live); errno 0 = deleted, −9 = already gone, anything else throws. Delete moves to the recycle bin; never clear the bin. A listing failure THROWS, never reads as "already gone". `teraboxFsId` is a MERGED getter (stored `extra["teraboxFsId"]` first, then the pre-existing URL-derivation fallback) — a duplicate getter caused a CI "Conflicting declarations" failure. A stray extra `{` in the TopAppBar edits failed CI first. The gallery reloads on ON_RESUME except the first resume — see 1.0.45 for why that was still broken.

**Verified live 2026-12-02:** test upload `trash-test-img.png` → delete → Trash → Restore → gallery back to 525 → delete again → Delete forever → "Item deleted forever" with the TeraBox plan line shown in the dialog; Neon test rows 0, `/trash-test-img.png` GONE from the TeraBox root listing, gallery back to 524, queue cleared. The Trash screen also lists the user's older extension-trashed items — never touch rows that aren't yours.

## 1.0.45 — gallery reloads on every return, not only on relaunch (2026-12-02)

**Bug found live testing 1.0.44:** after an upload, returning from the queue to the gallery still showed 524 — the new item only appeared after a force-stop + relaunch, even though Neon already had the row (gallery-visible count 525) and the 1.0.44 ON_RESUME reload was in place. **Root cause:** Navigation Compose disposes the gallery from composition when another destination is on top, so the `remember { mutableStateOf(true) }` first-resume flag was re-created `true` on every return and the reload was skipped forever. **Fix:** the "resumed once" flag lives in `GalleryViewModel` now (`hasResumed` + `onResumed()`), which survives the back stack; the screen just calls `viewModel.onResumed()` on every ON_RESUME. Never track cross-destination state in a screen-local `remember` — the ViewModel is the thing that survives.

**Verified live 2026-12-02:** after the fix, delete → gallery 524, restore → gallery 525, delete forever → gallery 524 — all without a relaunch.

## 1.0.46 — shared links wait for the modal, and photo posts extract images (2026-12-02)

**Problem, in his words:** sharing a reel link downloads the video and uploads it DIRECTLY to TeraBox — he never picked anything. And sharing a Facebook photo post (`facebook.com/share/p/…`) failed with "No video found" — the app only looked for video, and the post is a photo.

**Fix, video links:** the 1.0.41 direct upload is gone. `MainActivity.extractAndUpload` is now `extractLinkShare`: extract → `ReelExtractor.completeLinkExtraction` puts the file on the row and the row back to QUEUED → the modal asks where it goes (host + vault toggle) → upload only after his pick. File shares are unchanged.

**Fix, images:** when a page has no video but has images, the extractor takes the images instead of failing. `og:image:secure_url` > `og:image` > `twitter:image` (`extractImageUrlsFromHtml`, capped at 5, deduped, UI assets skipped — `static.xx.fbcdn.net`, `rsrc.php`, `.svg`). No `<img>` fallback on purpose: a page's img tags are mostly avatars and icons, and uploading the wrong picture is worse than failing loudly. Video is tried through BOTH methods (HTTP, then WebView) before any image is taken — a reel page's og:image is only its poster, and the raw HTML usually has no video URL (the 1.0.41 trap), so taking the poster would lose the video. One link can queue several images: the first fills the link row, the rest become their own rows (`UploadQueue.addDownloadedFile`, file MOVED into its own dir). Images default to ImgBB; videos still default to TeraBox. The no-media error now says "No video or image found".

**New uploader — ImgBB:** a port of the extension's `ImgbbUploader.upload` (`data/upload/ImgbbUploader.kt`): POST `https://api.imgbb.com/1/upload?key=…`, form field `image` = base64, answer `url` / `delete_url` / `display_url` / `thumb.url`. The key is already in Settings (SecureStore, "ImgBB API key") — the app ships with zero secrets, so a missing key fails loudly naming the field. 32 MB cap enforced before posting. `UploadWorker.uploadToImgbb` stores the links under `extra_metadata.imageHosts.imgbb` (same nesting as TeraBox — a top-level `imgbbUrl` alone is invisible to the grid) and `insertUploadedItem` takes `imgbbUrl` / `imgbbDeleteUrl` / `imgbbThumbUrl` / `imgbbDisplayUrl`. Progress is coarse (0 → 100): one multipart call, like the extension. **Not built: Pixvid** — the key field exists in Settings, but the uploader was not ported; images offer ImgBB / TeraBox / Telegram. **Not built: Filemoon / uDrop uploaders on Android** (the known P1 gap) — videos still offer TeraBox / Telegram only.

**The modal is kind-aware now:** image rows show ImgBB (disabled with "No ImgBB API key in Settings" when the key is blank) + TeraBox + Telegram; video rows show TeraBox + Telegram as before. The vault toggle is unchanged (disabled + "Unlock the vault in the Vault tab first" while locked; when ON the host radios disable). The vault save itself (`VaultUploadRunner`): encrypt to an IVG1 blob → upload the opaque `.bin` to TeraBox always + Telegram only when a bot token + channel are set AND the blob is ≤ 20 MB (the Bot API `getFile` read-back cap — a bigger Telegram copy could upload but never read back) → save the row with blank plaintext columns + a 480 px JPEG-75 preview snapshot. Vault uploads skip the duplicate check (extension parity — the blob is opaque). The worker fails loudly "Secret Vault is locked" when the key is not in memory (a worker in a fresh process cannot save a vault row).

**Trash keeps up:** `HostDeleter.deleteVaultBlobs` now deletes EVERY copy in `encryptedBlobHosts` (a two-leg vault item used to orphan the second copy); rows written before the list existed fall back to the single primary-host path. Pinned by two `TrashLogicTest` cases (2 copies carried; legacy row → empty list + single-host fields).

**Traps:** `ReelExtractorTest` used `assertFalse` with no import — it would have failed CI on the compile, not on a test. `HostPlan` has no `vaultBlobUrl` field (only `vaultBlobHost` / `vaultBlobFsId` / `vaultBlobMessageId`) and `VaultBlobCopy` stores `encryptedBlobFileId` / `encryptedBlobMessageId`, not `fileId` / `messageId` — the test JSON must use the stored shape (`buildVaultBlobCopy`), not the short names. A YouTube link now queues its og:image thumbnail instead of failing — the modal still gates the upload, so delete the row if that is not what was wanted.

**Verified live 2026-12-02:** never — 1.0.46 was superseded before install. The yt-dlp direction change (23:26) landed before the phone check, so 1.0.46's per-site extraction was replaced by 1.0.47 without ever running on the phone. Its modal / ImgBB / vault-upload code is the base 1.0.47 builds on; only the extractor changed.

## 1.0.49 — cookie sync: the extension's browser cookies reach yt-dlp (2026-12-04)

**Problem:** the app downloads shared links with yt-dlp but has no
logged-in sessions, so restricted Instagram / Facebook reels fail with a
login wall (`summarizeYtDlpFailure` restricted case). The phone's WebView
cookies only cover sites logged in on the phone — the user's real sessions
live in the desktop browser.

**Fix:** the desktop extension encrypts its real browser session cookies
into ONE opaque blob and writes it to a single mailbox row in the user's
own Neon database; the app reads + decrypts it and feeds the cookies to
yt-dlp. New `data/upload/CookieSync.kt` + Settings UI; the extension side
is built against exactly this shape, so do not redesign it.

**Blob format (exact, shared with the extension):** stored blob string =
base64( UTF-8 JSON `{"v":1,"nonce": base64(nonce), "ciphertext":
base64(ciphertext)}` ). Plaintext = UTF-8 JSON `{"v":1,"pushedAt":
"<ISO-8601>","cookies":[{"name","value","domain","path","secure",
"hostOnly","expirationDate"}]}`. AES-GCM 256-bit, 12-byte nonce,
ciphertext = ciphertext || 16-byte tag (WebCrypto layout, which Java's
`AES/GCM/NoPadding` expects as-is). Decrypt: base64-decode outer → parse
JSON → base64-decode nonce + ciphertext → `Cipher.getInstance(
"AES/GCM/NoPadding")`, `GCMParameterSpec(128, nonce)`,
`SecretKeySpec(keyBytes, "AES")` → `doFinal` → UTF-8 JSON. Version
other than 1 — outer or inner — is rejected loudly. Pinned by the FIXED
test vector in `CookieSyncTest.kt` (fixed key + nonce + blob → the exact
plaintext); the constants there are copied character-for-character from
the spec and must not be edited.

**Mailbox table:** `imgvault_cookie_sync`, single row id `'default'`,
columns `(id text PK, blob text NOT NULL, updated_at timestamptz)`. Read:
`select blob, updated_at from imgvault_cookie_sync where id = 'default'`,
via the existing `NeonClient` (same pattern as `GalleryRepository` —
`settings.neonUrl` → `NeonClient(connectionString, http)`; Neon returns
every value as text).

**Sync key:** 32 random bytes, base64url with no padding, shown by the
extension. Stored on the phone ONLY in `SecureStore`
(`KEY_COOKIE_SYNC_KEY`, EncryptedSharedPreferences + MasterKey) — never
printed or logged, never the key, never a cookie value, never the Neon
connection string. Setup flow in Settings ("Cookie sync" section, next to
the TeraBox fields): paste the key (validated — exactly 32 bytes after
base64url decode, anything else rejected with a clear error at save
time, never saved bad) or "Scan QR" with the Google code scanner
(`com.google.android.gms:play-services-code-scanner:16.1.0` — runs in Play
services, no camera permission; the module downloads on first use, and a
failed download surfaces as a scan error, not a silent nothing). The
status line shows key set / not set plus the last sync's `pushedAt` from
the mailbox when readable ("Check sync" forces a fresh read).

**Extractor behaviour (`LinkMediaExtractor.kt`):** after `collectCookies`,
if the WebView has NO cookies for the target domain, the synced cookies
filtered to that domain (`syncedCookiesForUrl` — dot-domain covers
subdomains, host-only needs the exact host, first cookie per name wins)
are used for the Netscape file instead. On a restricted failure
(`isRestrictedFailure` — the login-wall branches of
`summarizeYtDlpFailure`), the mailbox is re-read with `forceRefresh` and
the download retries ONCE with the fresh synced cookies, but only when
they differ from the ones already tried. The decrypted set is cached in
memory for 5 minutes; `forceRefresh` always re-reads Neon. An empty
cookies file is never passed to yt-dlp — no cookies at all still means
`cookiesFile` null, as before.

**Quiet nulls vs loud throws:** `fetchSyncedCookies` returns null (the
caller falls back to WebView cookies) when no key is set, no row exists,
or Neon is unconfigured. It THROWS `CookieSyncException` when a blob
EXISTS but cannot be decrypted (wrong key / corrupt blob / wrong
version) — a wrong key must never read as "no sync". The save-time key
validation exists so a bad key fails in Settings with its reason, not
later as a cryptic decrypt error.

**Stale:** a sync older than 48h is still usable but warned about loudly —
log line AND the note appended to the failure message the user sees
(`CookieSync.STALE_NOTE`: "Synced cookies are over 48h old — push a fresh
sync from the extension."). Exactly 48h is still fresh; 47h59m fresh,
48h01m stale — pinned by `CookieSyncTest`.

**Threat model:** the blob is opaque ciphertext in the user's own
database — anyone who can read the Neon row sees WHEN a sync was pushed
(`updated_at`) and the blob's size, but no cookie names, values, or
domains without the key. The key lives only in the extension (where it is
generated/shown) and in the phone's Keystore-backed store; it is never
sent to Neon, never logged, never shown back in Settings. Whoever holds
BOTH the mailbox row AND the key holds the user's live browser sessions
for those sites — treat the key like a password: anyone with it can act
as the user on Instagram / Facebook until those cookies expire. The
mailbox row is single-row by design (`id = 'default'`): a second writer
overwrites the first, so only one extension install should push.

**Tests:** `CookieSyncTest` (26 cases) — the fixed test vector (decrypt →
exact plaintext, parsed cookie + push time, blob fields are the spec's
nonce + ciphertext), wrong key / corrupt ciphertext / outer v=2 /
plaintext v=2 / non-base64 blob all throw, key parsing (valid, short,
bad base64url, standard-base64 `+`, empty), stale at the 48h boundary,
fetch nulls (no key, blank key, no row) vs throws (wrong key), the
5-minute cache + force refresh, the decrypted cookie's Netscape line
(domain / hostOnly / path / secure / expiry preserved), domain filtering
+ first-per-name, and the restricted-failure classifier. yt-dlp execution
itself cannot run in JVM tests — the phone covers it.

**Verified live 2026-12-04:** _partial — CI run 47267486660 GREEN on head `05f504c` (the 1.0.49 build fix), release `android-v50` published, APK 71,975,554 bytes, installed on his phone 10:40 Dhaka (`adb install -r` Success, dumpsys versionCode=50 / versionName=1.0.49). The 1.0.48 gallery-cache + thumbnail fixes ride along in this build (1.0.48 was never installed separately). Still his to check: generate the sync key in extension Settings → push once → paste/scan the key in app Settings → status shows the push time; share a restricted reel with no phone login → downloads; push a fresh sync from the extension → restricted retry recovers; stale sync → the 48h note in the failure message._

## 1.0.48 — the gallery lives on the phone now: Room cache + delta sync, video thumbnails on disk (2026-12-03)

**Problem, in his words:** the gallery reloaded ALL items on EVERY entry — fresh open, recents/app switch, Settings → gallery, any view → gallery. Google Photos keeps the old items on screen and only adds new ones. Separate issue #3 in the same report: video thumbnails lower in the gallery load slowly or stay blank.

**Root cause (two):** (1) `GalleryScreen` calls `viewModel.onResumed()` on every ON_RESUME, and `GalleryViewModel.refresh()` did a full `galleryRepository.loadGallery()` network fetch — an app switch fires ON_RESUME exactly like an in-app navigation return, so the 1.0.45 resume-reload blanked the grid on every switch. There was no local copy of the feed at all: every entry was a network fetch. (2) A video tile with no stored thumbnail URL decoded a frame over the network with Coil's VideoFrameDecoder from a TeraBox dlink (8h expiry, usually stale) — slow per tile, blank on failure, re-done on every entry because nothing was ever kept.

**Fix 1 — Room cache is the grid's source of truth (`data/cache/`):** `GalleryCacheEntity` stores the whole `MediaItem` as one JSON blob (`@Serializable` was added to the model for this — a field added to the model is cached automatically, no mapper column to forget) plus a `contentHash` (SHA-256 of the row JSON). `GalleryCache.observeAll()` is the Flow the ViewModel collects; `GalleryRepository.syncGallery(cache)` fetches from Neon and `GalleryCache.applyFresh` applies only the delta via the pure `diffGallery` (new ids in, changed hashes updated, cached ids the fetch no longer lists deleted — the fetch already filters `deleted_at is null`, so a delete / trash / vault elsewhere drops the row). The sync runs on first composition + every resume, but the UI never waits for it: cached rows show instantly, the delta lands underneath. First launch with an EMPTY cache still shows the spinner until the first sync returns, and a first-sync failure still shows the error screen with Retry; a background sync failure keeps the cached rows and only logs. The ViewModel keeps search/sort in memory exactly as before (`recompute()` over the loaded list) and `onResumed()` still triggers the sync — it is the sync that makes a delete / restore / upload (phone, extension, or web) show up without a relaunch. Room 2.6.1 + KSP 2.0.21-1.0.25 (AGP 8.7.3, Kotlin 2.0.21 — fits cleanly); DB `imgvault-gallery.db`, v1, no migration.

**Fix 2 — video thumbnails on disk (`VideoThumbStore`, `filesDir/thumbs/<id>.jpg`):** a video tile fetches its frame ONCE, in the background, and stores it — stored thumbnail URL first (plain download), then a fresh TeraBox thumbnail (`resolveThumbnail`), then a fresh dlink + `MediaMetadataRetriever` frame grab (1s, fallback 0s, scaled to 480px, JPEG 80), then a frame from the stored video URL. Later opens load the file — instant, no blank tiles. Bytes are magic-checked as an image before storing (a corrupt download can never blank a tile forever) and written via temp file + rename. The old fresh-dlink / frame-decoder fallbacks in `PhotoTile` stay as the last resort, not the first path. Image tiles are unchanged — Coil's own disk cache already covers them.

**Tests:** `GallerySyncTest` (5 diff cases + a full-row mapper round-trip — the diff is pure, so it is pinned without a database) and `VideoThumbStoreTest` (file round-trip, non-image refusal, id sanitising, magic check). No ViewModel unit test — the ViewModel reads from `ServiceLocator` (not injectable in JVM tests); the behaviour is verified live on the phone.

**Verified live 2026-12-03:** _partial — its code shipped inside 1.0.49 (release `android-v50`), installed on his phone 2026-12-04 10:40 Dhaka (versionCode=50). Live checks still owed: app switch / Settings return with items staying put, a new item appearing in place, video thumbnails instant on scroll._

## 1.0.47 — yt-dlp is the extractor: one generic path for every site (2026-12-02)

**Problem, in his words (23:26, firm):** adding one scraper per site (Instagram, Facebook, TikTok…) will never end. The extension does it with yt-dlp via the native host — Android must use yt-dlp the same way. **Fix:** `ReelExtractor.kt` is deleted; `data/upload/LinkMediaExtractor.kt` runs yt-dlp inside the app and the 1.0.46 queue → modal flow is unchanged (extract → QUEUED → modal → upload after his pick). The per-site plain-HTTP video parse and the WebView video-DOM read are gone as extractors.

**Choice — youtubedl-android 0.18.1** (`io.github.junkfood02.youtubedl-android:library:0.18.1` + `:ffmpeg:0.18.1`, Maven Central, both 2025-11-16): the standard in-app approach (Seal, YTDLnis) — CPython 3.11 + yt-dlp + ffmpeg as native `.so`, runtime yt-dlp self-update, no root / server / desktop host, arm64 / Android 14. **Rejected: the standalone yt-dlp binary as an APK asset** — no official Android binary exists (official builds are glibc Linux and do not run on bionic); community Android builds are not a maintained artifact. The app is arm64-v8a only (`ndk { abiFilters += "arm64-v8a" }` — a universal APK would carry all 4 ABIs, ~4× the native payload, for one arm64 phone) and the library needs `android:extractNativeLibs="true"` in the manifest (it was absent before). **APK size: 1.0.46 was 16,446,305 bytes (~15.7 MB); 1.0.47 is 71,285,462 bytes (~68 MB) — +54.8 MB**, more than the +35–40 MB estimate (the Python + yt-dlp + ffmpeg payload is bigger than estimated). The exact delta comes from CI.

**GPL-3.0 flag (his call, do not block on it):** youtubedl-android and its FFmpeg build are GPL-3.0; the repo's `LICENSE` is MIT. Linking a GPL-3.0 library into the MIT app and distributing the APK (GitHub releases) makes the distributed APK a GPL work. The extension's native host runs yt-dlp as a separate process — a different linkage story.

**The extension's yt-dlp setup, ported (not re-derived) — which of the five:**
1. **Cookies = logged-in sessions — ported.** `collectCookies` reads the WebView `CookieManager` for the target host + parent domains (`cookieDomainsForUrl`, background.js 7028 — YouTube also gets `.google.com`) and writes them as a temp Netscape file (`writeNetscapeCookiesFile`, `main.rs` `write_temp_cookies_file` — header, TRUE/FALSE flags, expiry clamped to 0), deleted in `finally`. Adaptation, loud in the code: the jar only hands back name=value pairs, so domain/path/expiry/secure are not recoverable — each row is written for the exact host it was read for (host_only) with a session expiry (0), exactly like the extension writes a session cookie.
2. **Mirror rewrite — ported as-is** (`rewriteMirrorUrl`, `main.rs` 712): ukdevilz.com/watch/{owner}_{id} → https://vk.com/video{owner}_{id}.
3. **Retry-with-best — ported** (background.js 3649): a 403 on the video CDN (or an ffmpeg failure) retries once with single-stream `best` instead of bestvideo+bestaudio, automatically (the extension's UI button becomes an automatic retry on Android), labelled `[RETRY_WITH_BEST_FORMAT]` in the log. The extraction retry (`main.rs` `should_retry_extraction` — rehydration / 403, up to 3 runs) is ported too.
4. **2nd-method fallbacks — ported, each announced loudly, never silent:** TeraBox "Unsupported URL" → terabox-resolve (the link's path / fs_id / dlink fid resolves to a currently-valid dlink via `TeraBoxClient.fileLinks` / `resolveDlink`, then a plain download); browser challenge (403 on the page fetch) → browser-resolve (the direct media URL out of the rendered page — video/source tags first, highest resolution-tagged mp4 wins, then any mp4, then HLS/m3u8, then other — `pickDirectMediaCandidate`, background.js 6011 — via the app's existing invisible WebView, up to 4 reads, then the direct URL goes back to yt-dlp once). **Suno-resolve was SKIPPED here; ported in 1.0.77 (parity #9, see that section).**
5. **Image fallback — ported** (background.js 469-527): og:image:secure_url > og:image:url > og:image > twitter:image:src > twitter:image > itemprop=image > link rel=image_src, both attribute orders, then the first meaningful `<img>` (data: and sprite/icon/logo/avatar/emoji skipped). Deliberate change from 1.0.46: the extension has NO host filter on meta images, so 1.0.46's `static.xx.fbcdn.net` / `rsrc.php` / `.svg` skip is gone — the meta tags are the image, taken as-is.

**Android adaptations of the core invocation (`main.rs` `download_video`):** `--impersonate chrome` is NOT passed — it needs a curl-cffi yt-dlp build and no free Android packaging has one (the Pro ffmpegkit-maintained build sells it); `--user-agent` with the desktop Chrome UA is the closest equivalent. Merging needs ffmpeg — the `:ffmpeg` artifact is bundled and initialised; when it cannot start (a 16 KB page-size device refusing its 4 KB-aligned libwebp — the DBase evidence), the download retries with single-stream `best`, which needs no merge. The bundled yt-dlp (2025.11.12) is too old for current YouTube (HTTP 403 on SABR streams), so the extractor self-updates once per process (`updateYoutubeDL(STABLE)`, 60 s timeout, best-effort — a failed update logs loudly and the bundled script is used). The download runs with a 180 s timeout (`destroyProcessById` on expiry); the file is found from the `--print after_move:filepath` line, falling back to the queue-dir listing.

**Tests:** `ReelExtractorTest` is now `LinkMediaExtractorTest` (47 cases) — the video-HTML parser tests are deleted with the parser; kept are the image/mime/completion tests (updated names) plus new pure tests for the mirror rewrite, cookie domains, the Netscape writer (byte-identical to the Rust shape, pinned), the direct-media pick, all three classifiers + the error summary, the TeraBox link parse, and the image-URL extraction (extension pattern order + `<img>` fallback). yt-dlp execution itself cannot run in a JVM unit test — the phone covers it.

**Trap:** `ndk { abiFilters }` belongs inside `defaultConfig`, not at the `android { }` top level — the top-level placement fails CI with "Unresolved reference: ndk" at script-compile time, before any test runs.

**Verified live 2026-12-02:** BLOCKED — the laptop is asleep (SSH "Connection closed by UNKNOWN port 65535", confirmed twice ~23:50), and adb to the phone only runs from the laptop. Install + phone check wait until the laptop is on again: Instagram reel + Facebook photo post + public Facebook reel → queue items → modal → upload → gallery rows; file share still shows the modal; vault toggle path.

## 1.0.10 — six fixes in one release

**The signing certificate changed every release (the update could never
install).** 1.0.7, 1.0.8 and 1.0.9 were each signed with a DIFFERENT
certificate (v2 SHA-256: 1.0.7 `42828de9…`, 1.0.8 `f2681c8a…`, 1.0.9
`02874b1c…`), so 1.0.9 could not install over the 1.0.8 on the user's phone
at all — `INSTALL_FAILED_UPDATE_INCOMPATIBLE`, and the in-app screen only
said "the system installer did not install the update". **One-time
consequence: 1.0.8 must be UNINSTALLED once, then 1.0.10 installs clean.**
The 02874b1c keystore that signed 1.0.9 is LOST — it only ever lived in the
GitHub secret, which rotated again after 1.0.9 (the CI build then signed
with a fourth cert, `c22109fc…`), and the local `.p12` turned out to be a
FIFTH cert (`bda52264…`, CN=ImgVault Android, alias `imgvault`) that had
never signed any release. So 02874b1c cannot be restored from anywhere.
**The stable keystore is that `.p12`** (cert `bda52264…`, then at
`Downloads\imgvault-secrets\imgvault-android.p12`): on 2026-11-27
the GitHub secrets were set from that file (`IMGVAULT_KEYSTORE_BASE64` +
`IMGVAULT_KEY_ALIAS=imgvault` + both passwords), and
`android/signing-cert-sha256.txt`
now pins `bda52264…`. The CI step "Pin the signing certificate" reads the
built APK's signing certificate with **apksigner** (`verify --print-certs`,
the same tool Android uses) and FAILS the build when it differs. The
earlier hand-rolled v2-block parser (python3 + struct/hashlib) was WRONG:
it kept reporting a stale `c22109fc…` certificate while apksigner proved
the same APK is signed with the pinned `bda52264…` — the build had been
signing correctly all along and the pin's parser was the bug, not the
keystore, the secret, or any cache (config cache, build cache and stale
APK were all ruled out the hard way). Never bring back a hand-rolled
signing-block parser for the pin; apksigner is the authority. **The vault
copy is the canonical copy — never regenerate it, never replace it; the
GitHub secret is set FROM it, never the other way round. (The local
`imgvault-secrets` folder was deleted 2026-12-12; the vault item holds
keystore + alias + both passwords.)** If the secret ever drifts again the
pin fails the build instead of
shipping an update no phone can install.

1. **Install button.** Two gaps: the app declares `REQUEST_INSTALL_PACKAGES`
but the user still has to turn on "Install unknown apps" for ImgVault, and
the button gave no hint — `UpdateViewModel.install()` now checks
`canRequestPackageInstalls()` first, fails loudly naming the setting, and
opens that exact settings page (`ACTION_MANAGE_UNKNOWN_APP_SOURCES`). The
install-result failure now carries the status NAME plus the installer's
message (7 is `STATUS_FAILURE_INCOMPATIBLE`, a signature mismatch; -1 is
`STATUS_PENDING_USER_ACTION`, the confirmation prompt — see the 1.0.60
section), so the next failure is diagnosable instead of a bare "it did
not install".
2. **Launcher icon.** The hand-drawn white frame+mountains vector on solid
`#3D5AFE` is gone. The icon is now the project's real shield
(`nextgen-extension/public/icon128.png`, teal/blue gradient, cloud + padlock
over a picture): a 432×432 adaptive foreground (shield in the centre 288
safe zone), legacy mipmap PNGs (48/72/96/144/192, shield + round), and the
background is the shield body's deep blue `#1F57A8`. The adaptive XMLs
already referenced `@drawable/ic_launcher_foreground`, which now resolves
to the PNG — they needed no edit.
3. **Gallery video thumbnails.** Videos showed an empty placeholder: the
built-in video hosts carry no `thumbnailUrl`. A video tile with no thumbnail
URL now loads a real frame from the video's direct URL with Coil's
`VideoFrameDecoder` (`io.coil-kt:coil-video:2.7.0`), keeping the duration
badge + play icon; a failed frame falls back to the placeholder. The
image-tile path is unchanged.
4. **Vault lock.** The master key lived in the Keystore-backed store, so it
survived a restart and the vault opened itself — the LockedPane flashed
once and the vault was open. The key now lives ONLY in memory
(`inMemoryKey`): `unlock()` derives it and writes only the key binding,
`lock()` drops it and clears any key a 1.0.8/1.0.9 build stored, and a null
binding is NOT stale (`VaultKeyBinding.isStale` — null means "no key was
stored", so the vault is simply locked). On app start the vault shows
LockedPane and STAYS there until the passcode is entered.
5. **Vault video: source setting + true streaming.** Settings now offers
TeraBox as a default video host. The host order follows the user's source
(`vaultVideoHosts(item, defaultVideoSource, token)` — the source first when
the item has it, then the rest; Telegram is NOT a hardcoded constant, it is
first only when the user picked it). The video no longer downloads to a
cache file: `VaultBlobDataSource` (an ExoPlayer `DataSource`) reads the
16-byte IVG1 header with one Range request, then fetches exactly the
encrypted chunks each read spans with one Range request and decrypts them
with the existing `VaultCrypto` primitives — a 700 MB video starts in
seconds and is never held on disk. Legacy single-shot blobs fall back to
decrypting in memory. The same host order now applies to vault IMAGES
(`loadVaultBytes`), which used to throw "no bot token" before trying
TeraBox. The old file path (`loadVaultVideoFile`, `downloadAndDecryptVideo`,
`decryptVaultStreamToFile`, `readExactly`, `videoFileExtension`) is deleted;
the streaming decrypt is pinned by `VaultRepositoryTest.kt` (span math,
multi-chunk stream, seek, legacy) against an in-memory Range-serving
OkHttp interceptor.

Two compile gotchas this release, so the next person does not re-hit
them: in media3 `C.LENGTH_UNSET` is a Java `int`, not a `Long` — assigning
it to a `Long` or comparing it to one fails to compile, use
`C.LENGTH_UNSET.toLong()`. And Coil's video frame decoder is
`coil.decode.VideoFrameDecoder`, not `coil.video` — the `coil-video`
artifact puts it in the `coil.decode` package.

A third one, from the streaming tests: in a plain JVM unit test
`android.net.Uri.parse` is a stub that returns null, and media3's
`DataSpec` throws on a null Uri — so the streaming tests drive
`VaultBlobDataSource.openAt(position, length)` (internal, the same code
`open(DataSpec)` delegates to) instead of building a `DataSpec`. Do not
"fix" the tests back to `DataSpec` without Robolectric.

## 1.0.11 — the launcher icon is the new brand, not the old shield1.0.10 shipped the extension's old shield (`nextgen-extension/public/
icon128.png`, cloud + padlock) as the launcher icon. The user called it
foul — ImgVault's new brand is the purple lightning bolt, and the white
one is the one to use (`nextgen-extension/public/icons/1.png`, 512×512,
white bolt on deep purple `#370278`, transparent rounded corners; the
web app's BrandLogo already serves the same series via
`/api/brand/icon`). The cyan bolt (`icons/2.png`) is NOT the brand — do
not use it. The launcher icon is now the white bolt: a 432×432 adaptive
foreground (the 512 source scaled to 288 and centred in the safe zone),
legacy mipmaps 48/72/96/144/192 + round, and the adaptive background is
`#370278` (was `#1F57A8`). The old shield is gone from the Android app
entirely — it still lives in the extension (`nextgen-extension/public/
icon128.png`) and the extension was NOT re-branded here.

## TeraBox session storage — reversed 2026-11-30 (full notes in ~/workspace/terabox-rev/TERABOX_SESSION_REVERSE.md)

TeraBox 4.27.5 stores its session in `account.db` (SQLite table `info`):
`account_bduss` (NOT NULL) + `account_ptoken` + `account_stoken`; the
`ndus` cookie is DERIVED from bduss/stoken via the passport API
(`getNdus`/`getNduss`), not stored raw. MMKV (`mmkv.default`,
`mmkv.default2`) holds app state, not auth tokens. **Cross-app read is
impossible:** `allowBackup=false`, no root, and the `AccountProvider`
(`com.dubox.drive.account`) is `exported=false` (live SecurityException
confirmed). The exported `MMKVProvider` only answers `call()`, not
`query()`, and the tokens aren't in MMKV. The exported OAuth provider
only returns `is_login=1`. So the ImgVault app must obtain its OWN
session — it cannot extract TeraBox's. TeraBox's own WebView login
captures `ndus` with a JS bridge (`window.__tbFix`) that hooks
`/passport/ssologin` and posts the result to a `dubox://` deep link;
the durable method is a native Baidu Passport login (vault email +
password → bduss/stoken/ptoken → derive ndus → store like account.db).

## 1.0.22 — TeraBox session refreshes itself in a headless WebView (no more paste/login)

TeraBox's model, copied into the app: the session cookie is durable
(days) and the jsToken is perishable (~12h), and the token is refreshed
in a real browser — the extension with a hidden tab, the app with a
headless WebView. New `TeraBoxSessionRefresher` loads the TeraBox
homepage in a WebView that is never attached to a window, seeds the
stored cookie into CookieManager first (the Settings-pasted cookie never
reached the WebView's own jar), reads `window.jsToken` + the fresh
cookie, and stores both. The gallery triggers it once per open when the
stored token is older than 11h, then reloads so the tiles re-resolve with
the fresh token. `TeraBoxClient.jsToken()` now prefers the stored token
when its timestamp is newer than the in-memory cached one (else a
refresh would be ignored until the old cache expired by TTL). The paste
field stays as the manual fallback. Status 2026-11-30 ~11:1x: CI GREEN,
release android-v23 + manifest live — but the phone dropped off adb, so
install + live test of the auto-refresh is still owed.

## 1.0.23-1.0.31 — TeraBox session auto-refresh, LIVE-VERIFIED (2026-11-30)

The 1.0.22 refresher shipped untested. Forcing it live (1-min test threshold) exposed FIVE WebView traps, each fixed in its own build. Final: **1.0.31 (versionCode 32, commit `52bebcc`)** — auto-refresh VERIFIED live 2026-11-30 12:39 (`terabox session refresh: fresh jsToken captured` + `auto-refresh on gallery open: fresh token`), gallery thumbnails still fresh on 1.0.31 (12:46). The stored cookie (ndus, durable for days) + auto-refreshed jsToken (11h threshold) means NO repeated logins — the session renews itself on gallery open.

Traps, in the order they bit (each was found by testing through the wiring, never assumed):
1. **1.0.23 — raw cookie seeds a redirect loop.** Refresher seeded the raw Edge cookie string (duplicate names, g_state, escaped JSON) → `ERR_TOO_MANY_REDIRECTS`. Fix (1.0.24): seed the SANITIZED cookie — same dedupe + g_state drop as `TeraBoxClient.cookie()`.
2. **1.0.24 — sanitized cookie, but `setCookie` is async.** Page loaded before the jar had the cookies → logged-out page, `homepage had no jsToken`. Fix (1.0.25): wait for every `setCookie` callback before `loadUrl`, + read `window.jsToken` 2s after `onPageFinished` (page JS sets it late).
3. **1.0.25 — the setCookie callback never fires.** `suspendCancellableCoroutine` never resumed → `timed out after 30000ms` (+ StrictMode disk-read warning at the callback). Fix (1.0.26): fire-and-forget seeds + `flush()` + `postDelayed(500)` load.
4. **1.0.26 — `View.postDelayed` on a never-attached WebView never runs.** Load never started → timeout again. Root cause: a headless WebView never loads (`onPageFinished` never fires). Fix (1.0.27): call `loadUrl` directly — still timed out, proving the headless WebView itself is the problem, not the delay.
5. **1.0.27 — headless WebView never loads, period.** Fix (1.0.28): attach the WebView INVISIBLY (1x1, `View.INVISIBLE`) to the Activity decor view — attached WebViews load. Page loaded, but `homepage had no jsToken` again.
6. **1.0.28 — `loadUrl` ran BEFORE settings.** `javaScriptEnabled` + desktop UA + WebViewClient were set after `loadUrl`, so the page loaded with JS disabled → no `window.jsToken`. Fix (1.0.29): settings + client BEFORE `loadUrl` — but the redirect loop came BACK.
7. **1.0.29 — redirect loop returns with JS enabled.** Host-only cookie seeded for `www.terabox.com` is not sent to `dm.terabox.com`, where the homepage redirects — no cookie there → bounces back. Fix (1.0.30): seed the sanitized cookie for ALL THREE hosts (`www.terabox.com`, `dm.terabox.com`, `terabox.com`). **This one worked — fresh jsToken captured live.**
8. **1.0.31 — threshold restored to 11h** (the 1-min threshold was test-only). No refresh fires on a fresh token (correct — verified: 1.0.31 gallery open shows fresh thumbnails, no refresh lines).

Rules distilled: a WebView that loads a session page MUST be attached (even invisibly); settings + client go BEFORE `loadUrl`; `setCookie` callbacks are unreliable — fire-and-forget + `flush()`; seed cookies for every host the page may redirect to; read `window.jsToken` a couple seconds after page finish. The in-app WebView login is still slider-captcha-gated — the refresh does NOT remove that; it only renews the token once a session exists.

## 1.0.32-1.0.33 — TeraBox video plays IN-APP (2026-11-30)

**Problem:** opening a TeraBox video showed "This host serves a page, not the file — Open in browser". Root cause was TWO gaps, not one: (1) the stored dlink expires in 8h, and the detail screen never minted a fresh one — it just played the stale link, which TeraBox rejects with error 31360 "expire time out error" (seen live as raw JSON in the 1.0.32 WebView); (2) a dlink URL (`dm-d.terabox.com/file/<hash>?sign=...`) has NO `.mp4` ending, so `isDirectMediaUrl` called it a page even though it IS the file.
**Fix (1.0.32):** page-only hosts now play in an in-app WebView (`WebVideoPane` in DetailScreen) seeded with the sanitized TeraBox cookie for all hosts — no external browser. **Fix (1.0.33):** `VideoPane` mints a fresh dlink on open via `resolveDlink(fsId, title)` (proven working: `/api/filemetas` returns a live dlink from the VM with the Edge cookie + jsToken) and `isTeraBoxDlink` treats `dm-d.terabox.com` / `dm.terabox.com` as direct, so ExoPlayer plays it natively. **Verified live 2026-11-30 14:2x:** the 10s Anya video plays in ExoPlayer in-app (00:10/00:10, controls, seek bar; replay confirmed a new frame + 188 KB/s streaming). No "serves a page" message, no browser.

## 1.0.34 — vault video: fresh dlink fixes 403, but the picture stays black (2026-11-30)

**Vault unlock WORKS:** passcode opens it, 192 items, 1 item cannot be decrypted with this key (different key — open it in the extension). **Vault video does NOT play yet.** `resolveVaultVideoSource` used the STORED `encryptedBlobUrl` (a dlink, 8h expiry) → ExoPlayer got HTTP 403 on the Range read. 1.0.34 mints a fresh dlink from the blob file's fs_id (`TeraBoxClient.fsIdFromUrl(stored)` → `resolveDlink`) and falls back to the stored link. **Verified live 2026-11-30 14:3x:** the 403 is GONE — two vault videos (19s / 4.2 MB and 2:31 / 5.8 MB) now stream (pause icon, 500-777 KB/s, no error in logcat), but both show a BLACK frame and 00:00 / 00:00 duration after 60s. The fs_id is right (524681322399077 → `10874a4ea0afac2c6d0bfd545c4ec902.bin`, 4,372,422 B, matches the 4.2 MB video). The chunk math in `VaultBlobDataSource`/`VaultCrypto` checks out and AES-GCM would throw on a wrong key, so the decrypted bytes SHOULD be a valid MP4 — yet ExoPlayer never finds a duration or a frame. Prime suspect: the MP4 moov box is at the end and the extractor's seek-to-moov never completes through `VaultBlobDataSource`, or the decrypted stream is not what ExoPlayer expects. **Not tested:** Telegram host path (no bot token is set in the app, so it cannot be the fallback). Next step: add logging to `openAt`/`readInternal` (header parse result, first decrypted bytes) and see whether the player ever gets a valid ftyp/moov.

## 1.0.35-1.0.36 — vault video FIXED: the chunk cache (2026-11-30)

**Root cause (found by logging, 1.0.35):** the decryption was FINE — logcat showed `header=IVG1 total=4372378 chunk=8388608` and the first decrypted bytes `0000001c ftyp isom` (a valid MP4). The bug was in `VaultBlobDataSource.readInternal`: EVERY `read()` fetched the WHOLE encrypted chunk span (up to 8 MiB) and decrypted it again, because `ivg1EncryptedSpan` always spans the full chunk. A 4 MB video cost a full 4 MB download + decrypt per 8 KB read, so ExoPlayer never got far enough to find the moov box — black screen, 00:00, GC churning 29-33 MB. **Fix (1.0.36):** a single-chunk cache (`cachedChunkIndex` + `cachedChunkPlain`, <= 8 MiB) plus per-chunk fetch — only an uncached chunk is downloaded, and only once. **Verified live 2026-11-30 15:0x:** the 19s vault video plays (frames advance, data rate drops to ~5 KB/s once cached). The 1.0.35 logging stays in (header + first-plain-bytes, container magic only, no video content).

## 1.0.37-1.0.40 — share into the app, queue, pick a destination, upload in the background (2026-11-30)

**What it is:** share a photo/video from any app → it QUEUES in the app (no immediate upload) → open the app, tap the item, pick TeraBox / Telegram in a modal like the extension's → the upload runs in WorkManager as a foreground service, so it keeps going after the app is closed or Xiaomi kills it. **Verified live 2026-11-30 22:0x-23:0x:** three test shares queued, uploaded to TeraBox, and appeared in the gallery (525 items); the queue survives app updates; a force-stop mid-upload still completed.

Pieces (`data/upload/`, `ui/upload/QueueScreen.kt`):
- `UploadQueue` — DataStore JSON queue; each shared file is COPIED at intake into `filesDir/upload-queue/<id>/` (a content-URI permission dies with the share, so holding the URI alone leaves dead links). Link-only shares used to fail loudly (reel/page extraction was NOT built) — 1.0.41 builds it, see below.
- `QueueScreen` + `UploadModal` — title field, destination radio (Telegram disabled with "No bot token in Settings" when the token is blank), "Clear finished", FAILED items keep their error and can be retried. Gallery top bar gained the cloud-upload button → route `upload-queue`.
- `UploadWorker` — `CoroutineWorker`, unique work per queue id, foreground service (`FOREGROUND_SERVICE_TYPE_DATA_SYNC`, channel `imgvault_upload`). **Lint gate:** `SystemForegroundService` must be declared in the manifest with `android:foregroundServiceType="dataSync"` or `lintVitalRelease` fails (`SpecifyForegroundServiceType`).
- `TeraBoxUploader` — the PCS chunked protocol ported from the extension (`precreate` → `locateupload` → `superfile2` 4 MiB chunks → `create` → `filemetas`). `TelegramUploader` — Bot API `sendDocument`, 50 MB cap. `GalleryRepository.insertUploadedItem` — stable id `android-share-<queueId>`, `ON CONFLICT DO NOTHING`.

Three traps, each found live:
1. **1.0.37 CI compile failure (4 red runs).** The new uploader file failed with ~99 "unresolved reference" errors on its own companion constants + a syntax error at the `.header("Accept", ...)` line — while the file was balanced, clean UTF-8, and the same companion-at-end pattern compiles fine elsewhere. Root cause never isolated (a stale/incremental-compile interaction is suspected — the test step does not `clean`, the release step does). Fix that worked: rewrite the file with top-level `private const val`s (no companion), a top-level result data class, and block bodies — then the compile passed and the failure moved to the lint gate above. Lesson: when a new file fails to compile with cascading unresolved references that local checks cannot explain, restructure it to the simplest top-level form instead of a fourth blind fix.
2. **TeraBox write ops need bdstoken (1.0.38).** Precreate failed `errno 4000023 need verify` with a valid jsToken. The extension's own comment says it: read-only `/api/list` works with jsToken alone, but write ops (precreate/create) reject calls without **bdstoken** (errno -6 or 4000023). Fix: the WebView refresher now scrapes jsToken + bdstoken + dp-logid from the page (same regexes as the extension's `scrapeTeraBoxPageContextInTab`, via a Kotlin raw string so the `\s` regexes survive), stores them in SecureStore, the uploader sends them in `apiUrl`, and the upload modal refreshes the page context first (foreground — the worker cannot open a WebView) when `needsPageContext()` is true. Verified: `fresh jsToken captured + bdstoken` then `upload done`.
3. **A just-uploaded file is not in the root listing yet (1.0.40).** `finishUpload` resolved the dlink through `listRootFiles()`; the fresh file often is not there, so the dlink came back empty and the gallery tile showed the broken placeholder ("no image host link"). Fix: `TeraBoxClient.fileLinks(path)` calls `/api/filemetas` directly with the known path (dlink + best thumb in one call, no listing lookup); `finishUpload` uses the create response's `fs_id` + path, listing only as fallback. The gallery row nests the link under `extra_metadata.imageHosts.terabox` (1.0.39) because `MediaItem.displayImage`/`thumbnail` only read `imageHosts`/`videoHosts` — a top-level `teraboxDirectUrl` is invisible to the grid (videos find it via `videoHosts`' top-level fallback, images do not).

## 1.0.41 — share a reel/page link extracts the video and uploads it directly to TeraBox (2026-12-02)

**What it is:** share a link (Facebook reel, Instagram, any page) → the app extracts the video file → uploads it DIRECTLY to TeraBox, no modal wait. File shares are unchanged (queue → modal → pick destination). **Verified live 2026-12-02 08:12:** a public Facebook for Creators reel (`facebook.com/reel/948972954425834`, 2.0 MB) went share → extracted → uploaded in ~11 seconds; queue showed DONE, gallery went 525 → 526 with a real video frame under "Today".

Pieces (`data/upload/ReelExtractor.kt`, `ui/facebook/FacebookLoginScreen.kt`):
- `ReelExtractor` — Method 1 plain HTTP (desktop UA + Facebook/Instagram cookies from the WebView `CookieManager`) parsing `browser_native_hd_url` > `playable_url` > `og:video:secure_url` > `og:video:url` > `video_url` > `<video src>`; Method 2 invisible attached WebView reading the live DOM (same attach rules as `TeraBoxSessionRefresher`: 1x1 INVISIBLE on the decor view, settings + client BEFORE `loadUrl`, first read 4s after `onPageFinished`, one retry at +5s, 30s timeout). Both methods are labelled in the log — no silent fallback. Login wall → "log in to Facebook in Settings, then share again"; a page with no video (YouTube, TikTok, article) → fails loudly, "not built for that site, share the file itself".
- `FacebookLoginScreen` — visible WebView to facebook.com/login; logged in when `CookieManager` has `c_user=`; the app never reads or stores the password. Reached from Settings ("Log in to Facebook"). File shares still queue; link shares extract in the foreground (the Activity context is needed for the WebView) and `UploadQueue.startUpload` is the single start path for both flows. New `UploadStatus.EXTRACTING` shows an indeterminate bar on the queue row.
- Test cleanup (same session): all 4 test uploads were deleted after verification — 2 Neon rows + 4 TeraBox files + queue cleared, gallery back to 524. TeraBox delete is `/api/filemanager?opera=delete` with `filelist` (paths, max 10, moves to recycle bin — recoverable).

Four traps, each found live:
1. **Plain HTTP finds nothing on a real reel page.** The raw fetch of the public reel HTML contained no `playable_url`/`og:video` — Facebook only puts the video URL in the rendered DOM/JS. The WebView method found it in ~6s. The HTTP method stays first (cheap, and it works for pages that DO embed the URL), but the WebView fallback is the path that actually works for reels — it is not optional.
2. **TeraBox delete from outside the browser fails `errno 450016 need verify`.** A plain-HTTP `/main` scrape gets the verify wall (no `jsToken` in the HTML) even with a fresh cookie. Fix: scrape the page context from a real Edge tab via browser-use (`get-terabox-pagectx.py` → `C:\tmp\terabox-pagectx.txt` with jsToken + bdstoken + dp-logid), then the filemanager delete returns errno 0. Also: `/api/filemetas` is NOT a delete check — it still returns info for trashed files; verify with `/api/list` on root instead.
3. **The gallery caches its feed.** After the upload completed, going back to the gallery still showed 525 items with no new tile — the row WAS in Neon. A force-stop + relaunch showed 526 with the reel on top. A stale gallery after an upload is a cache, not a failed insert — check Neon or relaunch before declaring the upload broken.
4. **Deleting a queue row mid-extraction resurrects it.** `UploadQueue.update()` re-adds a missing item (`all.add(0, item)`), so the extractor finishing after a delete put the row back. `extractAndUpload` now checks `queue.get(item.id)` after extraction and in the catch block, and returns early (deleting the downloaded file) when the row is gone.

## 1.0.21 — Settings gains a TeraBox jsToken paste field (thumbnails WORK)

The plain-HTTP jsToken scrape is DEAD: TeraBox now gates the homepage
from BOTH the phone and the VM (redirect to /simple-verify, 8 KB stripped
page) even with a fresh valid cookie — its anti-bot checks the client, not
just the cookie. The WebView login is also blocked: after the desktop-UA
fix the login form appears, but submitting it brings a slider/jigsaw
captcha ("Drag to complete") that automation cannot solve. The WORKING
path: the Chrome extension already holds a valid jsToken (128 hex chars,
cached in chrome.storage.local `teraboxJsToken`); 1.0.21 adds a "TeraBox
jsToken" SecretField in Settings that stores it to SecureStore with a
fresh timestamp. Verified 2026-11-30: pasting the extension's token (4
days old, still valid server-side — /api/list returns errno 0) makes the
gallery resolve FRESH thumbnails ("terabox fresh thumbnail for <fs_id>")
and the tiles show real images. Note the token still expires server-side
eventually, so re-paste when thumbnails go grey again; the cookie field
stays as the session source. dlink refresh still fails ("decoding stored
url") — video playback falls back to the stored dlink, not yet verified.

## 1.0.20 — TeraBox WebView uses a desktop user-agent

The mobile TeraBox site has NO sign-in button (landing-page menu is only
Download/Pricing/Help/Blog), and /login just redirects to it. 1.0.20 sets
the WebView UA to desktop Chrome, so TeraBox serves the desktop site
with a real "Log in" button and sign-in form. Also sanitizes the cookie
before sending: drops g_state and dedupes by name (Edge's raw string has
duplicate g_state/csrfToken/ndut_fmt).

## 1.0.19 — TeraBox WebView opens the login page + cookie sanitized

WebView loads https://www.terabox.com/login directly instead of the
landing page (which had no sign-in entry). That URL redirects to the
landing page anyway on mobile, which is why 1.0.20's desktop UA was
needed.

## 1.0.18 — the jsToken homepage fetch sends the stored cookie

`TeraBoxClient.jsToken()` fetched `https://www.terabox.com/` with NO
Cookie header, so the phone's carrier IP always got the 8 KB logged-out
landing page (no jsToken). 1.0.18 sends the stored cookie with that fetch.
Verified by phone curl 2026-11-28: full 13-cookie set = 23,452-byte page
WITH `fn("<jsToken>")`; `ndus` alone = 8,051-byte stripped page, no token.
But the app's fetch STILL returns no jsToken even after a fresh cookie was
pasted and the app restarted — the stored cookie is probably mangled by
`adb shell input text` (the two `g_state` values are JSON with `\"`
escapes) or the raw-header send differs from curl's Netscape-file send.
Open test: full cookie set MINUS the two `g_state` entries — if that gets
the token, the app must sanitize the cookie (drop `g_state`) before
sending it. The WebView login is still captcha-gated (a text captcha
appears before any login form, and the mobile landing page's menu has no
sign-in entry), so the cookie paste remains the working session source.

## 1.0.17 — TeraBox WebView starts fresh (no seeded cookie)

1.0.16 seeded the WebView with the Edge cookie — that made TeraBox show a
text captcha ("A 5 U N") and, after solving it, loop on
dm.terabox.com/?clearCache=1 (ERR_TOO_MANY_REDIRECTS): the old cookie and
the new captcha session conflict. 1.0.17 removes the seeding entirely and
clears stale WebView cookies when no jsToken has been captured yet. The
user signs in once in the WebView; the WebView's own session is what gets
captured and kept fresh. The login itself still needs the user — his
TeraBox password is not available to any agent. The extension faces the
same captcha gate on the dm homepage and never solves it; it relies on
Edge's trusted session.

## 1.0.16 — seed the TeraBox WebView with the stored cookie (REVERTED in 1.0.17)

1.0.16 seeded the WebView with the stored Edge cookie before loading, so
it would open already signed in. That is what produced the captcha +
redirect loop — see 1.0.17.

## 1.0.15 — TeraBox login in an in-app WebView (the viable persistent login)

A pasted cookie is not durable: TeraBox rotates/expires it and the user
has to re-paste by hand. Settings now has a "Log in to TeraBox" button that
opens `TeraBoxLoginScreen` — a real WebView on https://www.terabox.com/.
The user signs in once; the WebView's CookieManager persists the session,
and on every page finish the screen pulls the fresh cookie + `window.jsToken`
out of the WebView and stores them (cookie → Settings, token → secure
store, with a capture timestamp). `TeraBoxClient.jsToken()` prefers the
stored WebView token; the plain-HTTP scrape is only the fallback.

Why the WebView was needed at all: a plain HTTP GET from the phone's
network returns the 8 KB logged-out landing page with NO jsToken in it,
even with the cookie attached — the VM's datacenter IP gets the full page,
the phone's carrier IP does not. A WebView sends a real browser's headers
and runs the page's JS, so `window.jsToken` is actually there. The
TeraBox app's own session (`com.dubox.drive`) cannot be reused: no root,
so its private data is unreadable, and its 260 MB APK was pulled only to
confirm that — no extractable token without root.

## 1.0.14 — the TeraBox client runs on Dispatchers.IO

1.0.13 shipped the client but every call failed with "terabox homepage
fetch failed: null" — the gallery tile calls it from the main thread and a
blocking OkHttp `execute()` there throws NetworkOnMainThreadException, whose
message IS null. The phone reaches terabox.com fine (ping + curl 200), so
it was never a network problem. `jsToken()` and `apiGet()` now run inside
`withContext(Dispatchers.IO)`. Lesson: any blocking call reached from a
composable's LaunchedEffect must be IO-dispatched — LaunchedEffect is Main.

## 1.0.13 — the app resolves fresh TeraBox links itself (no extension)

1.0.12 proved the fallback triggers but cannot help old TeraBox videos:
both the thumbnail and the video dlink are stale (8h expiry) and the app
had no way to mint a fresh one. Now it does — `core/terabox/
TeraBoxClient.kt`, entirely in-app: it fetches `window.jsToken` with a
plain GET of https://www.terabox.com/ (a native client sends no browser
Sec-Fetch headers, so it gets the real page, not /simple-verify — verified
by curl 2026-11-28), then calls /api/list (fresh `thumbs.url3`) and
/api/filemetas (fresh dlink, dlna mode) with the user's TeraBox cookie from
Settings. The root listing is cached 60s so a gallery of TeraBox videos
shares one call; the jsToken is cached 12h. The gallery tile mints a fresh
thumbnail when the stored one fails, and a fresh dlink when the frame
decoder needs one. Requires the TeraBox cookie in Settings (ndus= session)
— without it the client logs a warning and the tile falls back as before.
This is what makes the app independent of the extension for TeraBox media.

## 1.0.12 — a dead thumbnail URL falls back to a video frame

Phone test 2026-11-28: every gallery video tile was a placeholder, no
frame, while image thumbnails loaded fine. Logcat showed `image failed`
for the TeraBox thumbnail endpoint (`dm-data.terabox.com/thumbnail/...
&ft=video`) — those dlinks expire in 8h, so the `thumbnailUrl` stored in
the DB is stale within a day. The 1.0.10 frame-decoder fallback only ran
when the item had NO thumbnail URL at all; a URL that EXISTS but fails to
load showed the placeholder and never tried the frame. Now the tile
tracks the failure (`thumbFailed`, reset per item) and, on failure, loads
the video's direct URL through `VideoFrameDecoder` — the direct URL on
filemoon/udrop does not expire, so those videos get a real frame. A
TeraBox-only video whose direct dlink is ALSO stale still shows the
placeholder: the app cannot mint a fresh TeraBox dlink (that needs the
extension's hidden-tab jsToken scrape, which cannot run here — see
`web/src/lib/vaultBlobSource.js`). That is a data limit, not a code bug.

## 1.0.52 — collections: CRUD + assign + counts (2026-12-04)

**Scope:** the collections table only — list, create, rename, delete, and
assigning an item to a collection from its detail screen, with the stored
`image_count` kept by deltas. The collection FILTER (viewing one
collection in the gallery) is deliberately NOT built here — that belongs
to a later search/sort/filter batch.

**Port:** `packages/shared/collectionsLogic.js` (id shape, name validation,
count deltas) + the extension's `createCollectionNeon` /
`getCollectionsNeon` / `updateCollectionNeon` / `deleteCollectionNeon` /
`incrementCollectionCountNeon` (`nextgen-extension/src/utils/storage.js:3079-3175`)
+ the detail assign editor (`GalleryPage.jsx:4099-4164`, `5148-5186`).

**New code:**
- `data/collections/CollectionsLogic.kt` — pure rules: `createCollectionId`
  (`collection_<ms>`, the extension's `createCollectionId`), name
  validation (blank throws `Collection name is required`),
  `mergeCollectionUpdates` (the extension's `??` merge — a rename never
  blanks the description/colour), `collectionCountDeltas` (old −1, new
  +1, same collection = no change), `trashCountDelta` /
  `restoreCountDelta` (−1 / +1, vault items excluded on both sides),
  `toCollection` row mapping (Neon hands `image_count` over as text).
- `data/collections/CollectionsRepository.kt` — Neon reads/writes over the
  existing `NeonClient`. Create starts at 0 items; rename reads the row
  first and throws `Collection not found` when the id is gone; delete
  nulls `collection_id` on the members FIRST, then drops the row — the
  images stay in the gallery (the web `/api/collections` route's order:
  if the delete failed after the nulling, the members are merely
  unassigned, never orphaned behind a deleted id). `assignToCollection`
  is a no-op (returns false) when the item is already in that collection,
  throws when the item does not exist or is in trash — a trashed item's
  count already dropped on the soft delete, so assigning it there would
  double-count on restore. Counts move only through
  `greatest(0, image_count + …)` — never a direct `image_count` write
  from the UI.
- `ui/collections/CollectionsScreen.kt` + `CollectionsViewModel.kt` —
  the list (name + stored count, A–Z), create / rename dialogs, delete
  confirm that says how many items stay unassigned. A failed action keeps
  the list and puts the reason in the notice; only a failed load blanks
  the screen. Tapping a row does nothing on purpose — no filter yet.
- Gallery top bar gains a folder icon → `Routes.COLLECTIONS`
  (`MainActivity`); the detail screen gains a folder action + a
  "Collection: <name>" row with Add/Change, opening a radio dialog
  ("No collection" first, like the extension) that reloads the item on
  save.

**Restore +1 was already wired (1.0.44):** `GalleryRepository.restoreFromTrash`
already increments the collection count for non-vault items with a
`collection_id`, matching the extension's `restoreFromTrashNeon`
(storage.js:2641) line for line — this batch only pinned the rule in
`CollectionsLogicTest` (`restoreCountDelta`), it did not re-add it. The
trash side (−1, `moveToTrash`) is the same story. Do not "fix" either
one as if it were missing.

**Tests:** `CollectionsLogicTest` (26 cases) — id shape, name validation
(blank/empty/missing throw, trimming), rename merge, move deltas
(assign / remove / move / same / none / empty-as-null), trash/restore
deltas incl. the vault exclusion, the `greatest(0, …)` clamp in the
count SQL, delete-nulls-members (the SQL sets `collection_id = null`
and contains no `delete from public.media_items`), row mapping.

**Not verified here:** no JDK/Gradle on this VM, so no local test run —
CI (`:app:testDebugUnitTest`) is the verifier at merge. Not
phone-tested: create/rename/delete/assign against the live Neon rows,
and the counts after a trash/restore round-trip.

## No secrets in this repo

Not in the code, not in the resources, not in the CI logs. The app asks the
user for their own Neon URL and host keys, the same model as the extension's
Settings page.

## 1.0.50 — link-dup at intake + gallery metadata (duration / resolution / sources)

**Problem (audit, 2026-12-03):** (1) a re-shared LINK was only caught at
upload time, after the extractor had already re-downloaded the file — the
1.0.42 duplicate check runs in the worker, and a link share has no file
until extraction finishes; (2) gallery rows missed duration + video
resolution + `file_type_source` / `creation_date_source`, which the
extension stores and the vault path already had.

**Fix 1 — link-dup at intake:** `data/upload/LinkDuplicateChecker.kt`
(pure) + `GalleryRepository.hasSavedLinkByUrl` + the check in
`UploadQueue.enqueueShare` (`queueText`), BEFORE any extraction or
download. Two halves, same rule as the extension's `hasSavedLinkByUrl` /
`hasSavedLinkByUrlNeon` (`storage.js:1026` / `:2576`, `background.js:724`):
(a) queue rows with the same canonical URL that are still in flight
(QUEUED / EXTRACTING / UPLOADING); (b) Neon link rows (`is_link`) with
the same `link_url` / `source_page_url` / `link_url_canonical`.
Canonicalization is the extension's `canonicalizeLinkUrl` verbatim —
the Kotlin port already lived in `DuplicateChecker.kt` (drop fragment,
lowercase host, drop tracking params, normalise default ports, strip a
trailing slash) — no new canonicalization was invented. A dup throws
`LinkAlreadySavedException` ("Already saved — this link is already in
your gallery / upload queue"); `MainActivity` catches it at the one
place a share enters and shows it as a Toast — an uncaught throw there
would crash the share (`lifecycleScope`). No queue row, no download.

**Active rows only, both sides:** the Neon query filters `deleted_at is
null`, so a TRASHED link does NOT block a re-share; the queue half only
counts in-flight rows — a FAILED row is a retry, not a block, and a DONE
row's gallery row is Neon's job to catch. Vaulted link rows never count
(the extension skips them in both backends). Neon unreachable or
unconfigured is NOT a dup: the check logs loudly and lets the share
through — the upload itself still fails loudly when Neon is really
missing. Blocking every share without Neon would break the current flow
(queue now, fail at upload).

**Fix 2 — gallery metadata:** `UploadWorker.buildMetadata` now probes
videos with the shared `probeVideoMetadata` (`data/upload/VideoProbe.kt`
— the vault path's probe, moved out of `VaultUploadRunner` unchanged in
behaviour) and stores duration (seconds) + video width/height, plus
`file_type_source` and `creation_date` + `creation_date_source`, on
every gallery insert (`insertUploadedItem` gains `durationSec`,
`fileTypeSource`, `creationDate`, `creationDateSource`; the SQL + params
are built by the pure `buildInsertUploadedItemQuery` so the shape is
unit-pinned). `file_type_source` is "Share intent MIME type" for a
stream share (content-resolver type) and "File extension" for an
extracted/downloaded file — tracked on `QueuedUpload.mimeTypeSource`
(new field, default `""`, backward compatible). `creation_date` is the
file's `lastModified()` — the share/receive time for a downloaded link
file — with source "OS lastModified", exactly like the vault path; when
no file date exists the insert time is stored and the source says so
("Current timestamp (share/receive time)") — never faked. The vault
insert is untouched (its `file_type_source` stays "Encrypted vault
item").

**Verified (3a/3b), no behaviour change:** the video-dup check in
`UploadWorker` already covered link-extracted videos — `buildMetadata`
carries the shared URL as `sourcePageUrl`, and `findVideoDuplicate`
matches it against gallery video rows by canonical URL — pinned by
"link-extracted video blocked when its page url duplicates a gallery
video" (yt-dlp filename, different size/hash, still blocked on the URL
alone). The 48h Telegram retry-release already worked:
`TrashLogic.classifyTelegramDelete` maps "message to delete not found"
to AlreadyGone and `HostDeleter.deleteTelegramPost` lets it through, so
a >48h post the user deleted by hand releases the row on retry — pinned
by "manually deleted over-48h post releases the row on retry" plus the
wire-level `parseDeleteMessageResponse` tests in `TelegramUploaderTest`
(the Bot API JSON parse is the hop that was unpinned). Neither fix
touched the behaviour; both only pinned it.

**Tests:** `LinkDuplicateCheckerTest` (18: queue dup, canonical
variants, extracting/uploading rows, FAILED/DONE rows do not block,
plain text, file shares, Neon link/source/canonical matches, vaulted
row does not block, trashed rule via the SQL filter,
canonicalization), `GalleryRepositoryTest` (6: duration + dims,
sources, null probe, honest fallback labels, on-conflict guard),
`VideoProbeTest` (3: missing / empty / non-video file probe to null,
never throw), `DuplicateCheckerTest` +3 (link-extracted video),
`TrashLogicTest` +1 (48h release), `TelegramUploaderTest` (5: ok,
not-found, can't-delete, other error, non-JSON). No JDK/kotlinc on the
VM — CI is the verifier.

**Traps:** `probeVideoMetadata` must not call `android.util.Log` — Log
throws in JVM unit tests, and the probe is pinned there; callers log.
`QueuedUpload` gains a serialized field — old rows read fine
(`ignoreUnknownKeys` + default). The gallery insert's `creation_date`
is now its own `$20` param, not a reuse of the `internal_added_timestamp`
`$8` — the column/param order is pinned by `GalleryRepositoryTest`.

## Host uploaders: Pixvid, Filemoon, uDrop (feature/host-uploaders, unreleased — no version bump yet)

**Ports, not re-derivations:** `data/upload/PixvidUploader.kt`,
`FilemoonUploader.kt`, `UdropUploader.kt` mirror
`nextgen-extension/src/utils/uploaders.js` (`PixvidUploader.upload`,
`FilemoonUploader.upload`, `UDropUploader.upload`) and the ImgBB
Android pattern (`ImgbbUploader.kt`): constructor takes the OkHttp
client + the key(s), a blank key fails loudly naming the Settings
field, progress is coarse 0 → 100 (one multipart call).

- Pixvid (images): POST `https://pixvid.org/api/1/upload`, form
  `source` (file) + `key`; answer `status_code` 200 +
  `image.url` / `delete_url` / `display_url`.
- Filemoon (videos): GET `https://api.byse.sx/upload/server?key=…`
  for the server, then POST `file` + `key` to it; `files[0].filecode`
  builds `https://filemoon.sx/d/<code>` (watch) and
  `https://filemoon.sx/e/<code>` (direct). The duration rejection
  arrives AS the status (`'0:0:0:video is too long'`) and is kept
  verbatim in the error, like the extension.
- uDrop (videos, API v2): POST `/api/v2/authorize` (`key1` + `key2`)
  → POST `/api/v2/file/upload` (`upload_file` + `access_token` +
  `account_id`) → POST `/api/v2/file/download` for the signed direct
  URL, best-effort (a failed download step keeps the built
  `https://www.udrop.com/file/<code>/<filename>`, code from the
  short URL, else the watch URL, else the file id — ported from
  `buildDirectUrl`).

**No size cap on these three — deliberate, not an omission:** neither
the extension nor the shared catalog (`packages/shared/
providerCatalog.js`, `hostUploadLimits.js`) documents a cap for
Pixvid / Filemoon / uDrop — only ImgBB's 32 MB and Telegram's caps
are documented. Inventing a number would break real uploads, so none
is enforced; the server's rejection is surfaced loudly. If a cap is
ever published, add it before the post like `IMGBB_MAX_BYTES`.

**Settings:** Filemoon API key + uDrop key 1 / key 2 join the Hosts
section, same pattern as ImgBB/Pixvid (SecureStore keys
`filemoonApiKey`, `udropKey1`, `udropKey2` — the extension's exact
settings key names, pinned by `SettingsKeysTest`).

**Worker + gallery nesting:** `UploadDestination` gains PIXVID /
FILEMOON / UDROP; `UploadWorker` routes them and
`insertUploadedItem` writes the links under
`extra_metadata.imageHosts.pixvid` (images) and
`extra_metadata.videoHosts.filemoon` / `.udrop` (videos) — the same
nesting ImgBB/TeraBox use. A top-level-only URL is invisible to the
grid, and `MediaItem.fromRow` has NO extra fallback for filemoon /
udrop, so the nested entry is the only path the grid sees for them.

**Modal:** the host list is the pure `destinationsForKind` in
`ui/upload/UploadDestinations.kt` (images ImgBB / Pixvid / TeraBox /
Telegram; videos Filemoon / uDrop / TeraBox / Telegram — the
extension's catalog order; TeraBox for images is pre-existing Android
behaviour, kept). A blank key shows the row disabled with
"No <host> key in Settings", never hidden. The vault toggle and the
existing TeraBox / Telegram / ImgBB behaviour are unchanged.

**Tests (no MockWebServer in the test deps):** `FakeHttp.kt` is an
OkHttp interceptor that records requests and answers from canned
JSON, so request shapes (URL, method, form fields) are pinned
without a live key — `PixvidUploaderTest` (8), `FilemoonUploaderTest`
(9), `UdropUploaderTest` (13), `UploadDestinationsTest` (10),
`SettingsKeysTest` (5). No live Filemoon upload is ever attempted:
the account is DISABLED (restore appeal pending) — the code is the
port, the account is not exercised. No JDK/kotlinc on the VM, so CI
(`./gradlew :app:testDebugUnitTest`) is the verifier.

**Not verified yet:** CI green, and live on the phone (Pixvid image
upload → gallery tile; uDrop video upload → plays from the direct
URL; modal rows enable/disable with the keys set/blank). The
Filemoon live check waits on the account restore.

## Gallery search / sort / kind / collection filters (feature/search-sort-filter, unreleased — version assigned at merge)

**Problem:** the gallery searched only title/description/fileName/tags,
sorted only newest/oldest/title (changeable only in Settings, gallery
showed read-only text), had no kind filter, and parsed `collection_id`
without ever using it — while the extension has all four
(`GalleryPage.jsx`).

**Fix — one pure file owns the rules:** `ui/gallery/GalleryFilter.kt`
(no Android dependencies, so the JVM tests pin it without a database
or a ViewModel — the ViewModel reads from `ServiceLocator` and cannot
be built in a JVM test):
- search (`matchesQuery`): the extension's fields — pageTitle,
  description, tags, sourceImageUrl, sourcePageUrl, linkUrl
  (`GalleryPage.jsx:920-932`) — plus the row's own fileName (kept, so
  a query that matched before still matches) and linkUrlCanonical.
  Still in-memory over the loaded list; the Room cache stays the
  source of truth, never a second Neon query.
- sort (`sortMediaItems`): all 7 extension modes (`SORT_OPTIONS`,
  `GalleryPage.jsx:130-139`) with the same keys — date from
  `internalAddedTimestamp` falling back to `creationDate` (ISO text,
  plain string compare), title from pageTitle || fileName || linkUrl
  || sourcePageUrl || "Untitled", size from `fileSize` (null = 0),
  kind from image < video < audio < link < scene. Ties keep input
  order (the extension's `result || a.index - b.index`); unknown
  mode sorts as newest, the extension's default branch.
- kind (`mediaKind`): port of `getMediaItemKind`
  (`packages/shared/mediaFieldRegistry.js`) — audio BEFORE video (a
  song carries the video hosts' links), a 3D extension / `model/`
  mime / spzUrl is a scene, a linkUrl is a link. The Android row has
  no `isAudio` column and no `_decryptedMeta` (gallery rows are
  plaintext), so those branches read `fileType` / `encryptedMimeType`.
- collection: `applyFilters` scopes by `collectionId` first, then
  search, then kind, then sort. The kind counts (`kindCounts`) are
  taken over the searched set BEFORE the kind filter, exactly like
  the extension's `mediaFilterCounts` — every chip shows how many
  items it would show.
- `AppSettings` gains the 7 sort values (`title-asc`, `title-desc`,
  `size-desc`, `size-asc`, `kind`) + `SORT_LABELS` (the extension's
  labels, same words) + `normalizeSortOrder`. The single stored value
  from 1.0.52 and earlier, `"title"`, reads as title A–Z; nothing
  ever writes it again. Settings keeps working — its dropdown reads
  the same `SORT_ORDERS` list, now 7 long.
- `GalleryViewModel`: `mediaFilter` / `kindCounts` / `collectionId` /
  `collectionName` flows; `setSortOrder` / `setMediaFilter` reject an
  unknown value loudly (`require`, no silent fallback);
  `setCollectionFilter(id, name)` / `clearCollectionFilter()`.
- `GalleryScreen`: a sort dropdown in the top bar (same 7 labels,
  checkmark on the current one — picking one writes the same stored
  preference Settings reads), a horizontally scrolling kind-chip row
  with per-kind counts, and a "Viewing collection: X" banner with a
  "Show all" button when scoped. The status line now shows the sort
  label, not the raw stored value.
- `CollectionsScreen`: tapping a row opens the gallery scoped to
  that collection (`onOpenCollection`); rename/delete buttons
  unchanged. New route `gallery-collection/{collectionId}/
  {collectionName}` (`MainActivity`, name URI-encoded — a name may
  hold a space or a slash); the scope lives in the ViewModel, not a
  screen-local `remember` (1.0.45 lesson — Navigation Compose
  disposes the screen off the top). No collections CRUD rebuilt.

**Traps:** `GalleryFilter`'s `matchesQuery` / `mediaKind` are member
extensions of the object — outside it they need an explicit receiver
(`with(GalleryFilter) { … }` in the ViewModel, an import in the
test). `applyFilters` re-runs the collection+search pass the
ViewModel already ran for the counts — deliberate, the counts need
the pre-kind list and the pipeline needs one entry point.

**Tests:** `GalleryFilterTest` (38 cases) — search on every field
(title, description, tag, sourceImageUrl, sourcePageUrl, linkUrl,
linkUrlCanonical, fileName, case-insensitive, no-match, blank);
all 7 sorts incl. ties, the title fallback chain, null size = 0,
unknown mode → newest, legacy `"title"` → title A–Z; kind incl.
audio-before-video, video-with-image-mime → image, linkUrl-only →
link, spzUrl / `.glb` → scene; kind counts; collection scoping
(incl. null-collection items excluded); the composed pipeline;
unknown media filter throws.

**Not verified here:** no JDK/Gradle on this VM, so no local test run —
CI (`:app:testDebugUnitTest`) is the verifier at merge. Not
phone-tested: the gallery dropdown, chips, and collection open/banner
against the live feed.

## 1.0.53 — vault preview derivation (moov mid-frame) + move in/out of the vault

**Problem:** a vault video the extension never derived a preview for
showed no thumbnail at all — `VaultPreview.Missing` was the end of the
story. And the Android vault was read-only: the only vault writes were
the upload path and trash, no way to move a gallery item in or a vault
item out.

**Fix 1 — derivation on demand (`data/vault/`):** a port of the
extension's `vaultPreview.js` `runExtraction` + `mp4MinFrame.js`,
without the browser parts. `Mp4FrameLocator.kt` parses moov
(mvhd/mdhd/hdlr/stts/stsc/stco/stsz/stss) and locates the sync frame
nearest the middle (ratios 0.5, 0.25, 0.75 — never frame 0), and
rebuilds a tiny single-frame MP4 around it (original stsd copied
verbatim, stco patched by box scan). `VaultPlaintextReader.kt` reads
plaintext ranges out of an IVG1 blob through HTTP Range + the existing
`VaultCrypto` chunk primitives — the same span math as
`VaultBlobDataSource`, one chunk cached. `VaultPreviewDeriver.kt`
drives it: head window first (growing to 32 MiB), then tail; fragmented
MP4 (mvex) decodes the head window directly; Matroska decodes the
truncated head prefix; every candidate frame is scored for black/fade
(mean luma ≥ 18, sd ≥ 8) and the most detailed one wins. The JPEG is
stored the same way stored previews are stored
(`public.media_item_previews`, `preview_encrypted` — single-shot
AES-GCM via `VaultCrypto.encryptRaw`, the counterpart of
`decryptPreviewBytes`). Derive ON DEMAND only: `VaultViewModel`
derives a tile's missing video preview after the batch load (one at a
time, behind a Mutex — TeraBox throttles the whole account), and
`VaultDetailViewModel` derives on load. A failure is LOUD in the log
and the tile keeps `Missing` — never a blank tile that looks like a
bug, never a blocked vault list. Legacy single-shot video blobs are
refused loudly (a full video decrypt is what the extension
deliberately skips). Images are NOT derived here — they need the whole
plaintext, and vault images already get their snapshot at upload time.

**Fix 2 — move in/out (`data/vault/VaultMove.kt` pure +
`VaultMoveRunner.kt`):** a port of the extension's `moveItemToVault` /
`restoreFromVault` (`background.js`) + `storage.js` `moveToVault` /
`restoreFromVault`. Move-in (media): download the plaintext from its
host (fresh TeraBox dlink minted from the fs_id when the stored one is
stale), encrypt + upload the IVG1 blob through
`VaultUploadRunner.encryptAndUploadBlob` — extracted from `run()` so
there is ONE encrypt path, two callers, never a second chunk loop —
then update the row (blank plaintext host columns, vaulted) and
snapshot a preview best-effort. Move-in (link): encrypt the link
metadata only, blank the plaintext link fields, upload nothing. The
vault must be UNLOCKED for either direction — a locked vault fails
loudly naming the lock, never a silent no-op. Move-out (media):
stream-decrypt the blob to a temp file (one chunk at a time, never
whole in memory), re-upload the plaintext to TeraBox (+ ImgBB for
images when a key is configured), restore the plaintext columns from
the decrypted metadata, clear every vault key, drop the stored
preview. Move-out (link): decrypt the metadata envelope and write the
plaintext link fields back. At least one host must take the plaintext
or the row stays vaulted — an un-vaulted row with no playable URL is
the "item vanished" bug (2.12.77). Moving a vault item to trash
un-vaults it first — that path already existed
(`GalleryRepository.deleteVaultItem`, wired in
`VaultDetailViewModel.deleteItem`) and is unchanged here. UI:
DetailScreen gains a lock action ("Move to vault"), VaultDetailScreen
gains a lock-open action ("Restore from vault"), both behind confirm
dialogs that show the failure reason.

**Deviations, deliberate and loud:** move-out re-uploads to TeraBox
only (+ ImgBB for images) — Filemoon / uDrop have no Android
uploaders, and a Telegram restore would need a channel post, so those
copies are NOT recreated. The encrypted blob copies are NOT deleted on
move-out, exactly like the extension's restore (it only invalidates
its caches) — the .bin files stay on their hosts, unreferenced, and
the move logs that. Move-in writes the OPAQUE file name into
`file_name`, like Android's own vault inserts do — the extension's
move leaves the plaintext file name in the column; the vault UI reads
the name from the decrypted metadata either way.

**Tests:** `Mp4FrameLocatorTest` (12 cases — sync selection at 0.5 /
0.25 / 0.75, no-stss, no moov, fragmented, oversized sample, tail-window
scan, container detect, rebuild stco + stsd), `VaultPlaintextReaderTest`
(7 — exact slices, chunk-boundary span, out-of-range, legacy, 200
instead of 206 fails loudly, streaming copy incl. legacy),
`VaultPreviewDerivationTest` (9 — stored shape round-trips through
`decryptPreviewBytes`, no moov / legacy / locked / unsupported
container fail loudly with nothing stored, black candidates keep the
most detailed, usable frame stops the walk, `derive()` returns null,
fragmented head decode), `VaultMoveTest` (12 — locked-vault message,
source pick, move-in media/link column shapes, move-out restore +
vault-key strips, restored host nesting for video + image). The
deriver takes functional deps (key / resolve / save / decoder /
reader factory) so the tests run with an in-memory range source and a
stub decoder — no vault key, no host, no Neon.

**Not verified here:** no JDK/Gradle on this VM, so no local test run —
CI (`:app:testDebugUnitTest`) is the verifier at merge. Not
phone-tested: no live vault moves were attempted (the Telegram bot
token is not set in the app and the vault is usually locked) — a
move-in / move-out round-trip against the live Neon rows, a derived
preview appearing on a vault video tile, and the TeraBox re-upload
after a move-out are all still owed on the phone.

## Telegram sendVideo (mp4 hotlink) + the 20 MB getFile gate + per-host caps

**Problem:** Android sent EVERYTHING to Telegram as `sendDocument` under
a flat 50 MB cap — an mp4 never got the extension's public CDN hotlink,
and a 25 MB document uploaded fine and then could never be read back
(Bot API `getFile` stops at 20 MB). There was also no pre-flight cap
check anywhere: a host that could not take the file was only discovered
after the bytes went out.

**Fix — a port, not a re-derivation** (`packages/shared/telegramLimits.js`
+ `packages/shared/hostUploadLimits.js` + the catalog's
`videoMaxBytes` / `videoMp4MaxBytes`, which stay the source of truth):

* `data/upload/TelegramLimits.kt` (new, pure): `telegramUploadField` /
  `telegramUploadMethod` — mp4 (extension, or `video/mp4` mime) is
  `video`, everything else `document` (images always documents);
  `assertTelegramUploadSize` — sendVideo 50 MB, sendDocument 20 MB
  getFile gate, exactly at the cap passes; `formatBytesForError`
  (identical to the JS, `Locale.US` so a comma-decimal locale never
  prints "20,0 MB"); `describeHostUploadLimit` /
  `partitionHostsByUploadLimit` / `checkHostUploadLimit` — Telegram
  20 MB docs / 50 MB mp4, ImgBB 32 MB (the cap its own uploader
  already enforces); TeraBox, Pixvid, Filemoon, uDrop publish NO cap,
  so they are uncapped and their server rejection surfaces loudly —
  no invented numbers. Filemoon's published `videoOnly` is the one
  kind rule: a non-video file is refused up front naming the kind.
* `data/upload/TelegramUploader.kt`: new `upload()` dispatcher (mp4 →
  `uploadVideo`, else `uploadDocument`); `uploadVideo` posts the
  `video` field with `supports_streaming` + `disable_notification`,
  then scrapes `https://t.me/s/<channel>/<messageId>` (up to 4
  attempts, `data-post="<channel>/<id>"` marker,
  `https://cdn*.telesco.pe/…` urls — first `.mp4` is the hotlink,
  first non-mp4 the poster). No CDN url on a public channel → the
  just-posted message is deleted again and the upload FAILS, never a
  half-resolved link. A private (numeric) channel has no public page:
  the scrape is skipped and the post page (`t.me/c/<bare-id>/<id>`)
  is stored as the direct link. `uploadDocument` now enforces the
  20 MB getFile gate (the old flat 50 MB check is gone) and carries
  the extension's webp-as-sticker `file_id` fallback.
* `data/GalleryRepository.kt`: `insertUploadedItem` takes
  `telegramDirectUrl` / `telegramWatchUrl` / `telegramThumbUrl` and
  nests them under `extra_metadata.videoHosts.telegram`
  (`watchUrl`, `directUrl`, `fileId`, `messageId`, `thumbnailUrl` —
  the extension's `buildVideoProviderLinkFromResult` shape) for
  videos, because the grid reads `videoHosts` for the player and a
  top-level-only URL is invisible to it. Documents are unchanged
  (file_id + messageId only).
* `data/model/MediaItem.kt`: `displayVideo` skips t.me post pages in
  BOTH loops (direct + fallback), exactly like the extension's video
  link picker — a private-channel video with no other host returns
  null instead of mounting an HTML page in the player.
* `data/upload/UploadWorker.kt`: the partition runs BEFORE any byte
  is sent (after the file-exists check, before the duplicate check) —
  a host that cannot take the file fails HERE with the reason named.
  Vault uploads skip it (their legs are gated separately in
  `VaultUploadRunner`, 20 MB blob cap). `uploadToTelegram` uses the
  new `upload()` dispatcher and passes the hotlink through to the
  insert.
* `ui/upload/UploadDestinations.kt` + `QueueScreen.kt`: the modal
  takes the file's size/name/mime and disables over-cap hosts with
  the cap named (same pattern as a missing key); a missing key still
  wins over the cap reason. The new params default to "unknown", so
  the old call shape still compiles.

**Deliberate deviation:** a poster-only scrape (CDN poster found, no
mp4) deletes the posted message too — the extension throws there
WITHOUT deleting, leaving an orphan post. Android deletes it so a
retry stays clean.

**Tests:** `HostUploadLimitsTest` (21 cases) — method selection
(mp4 / mime / mov-webm-mkv / images-always-documents), both gate
boundaries (20 MB doc, 50 MB mp4, exactly-at passes), partition
splits + named reasons, uncapped hosts pass a 900 MB file through,
Filemoon kind rejection, byte formatting, post-page + numeric-channel
helpers. `TelegramUploaderTest` (+12) — dispatch, the `video` field +
`supports_streaming` multipart shape, CDN hotlink + post page +
poster stored, private channel stores the post page and never
scrapes, no-CDN deletes the message and fails, the 20 MB gate fires
before any HTTP call, the pure post-page parse. `UploadDestinationsTest`
(+5) — modal disables Telegram over 20 MB non-mp4 / ImgBB over
32 MB with the cap named, 25 MB mp4 keeps Telegram, uncapped hosts
stay enabled at 900 MB, missing key wins. `MediaItemTelegramTest`
(4 cases) — CDN hotlink plays, post page does not play, post page
falls through to TeraBox, message id carried for delete.

**Not verified here:** no JDK/Gradle on this VM, so no local test run
— CI (`:app:testDebugUnitTest`) is the verifier at merge. No live
Telegram upload was attempted — the bot token is NOT set in the app,
and this branch only builds the paths. Not phone-tested: an mp4 share
→ Telegram → gallery row plays from the CDN hotlink; a 25 MB .mov
share → FAILED with the getFile reason before uploading; the modal
disabling live.

## unreleased — settings keys + cloud sync + update check on launch + shared provider catalog

**Settings keys — VERIFIED, not duplicated (audit line 101, stale):** worker B
(1.0.51) already added the Filemoon API key + uDrop key 1 / key 2 fields
with SecureStore names `filemoonApiKey`, `udropKey1`, `udropKey2`, wired to
the uploaders — confirmed in `SecureStore.kt` + `SettingsRepository.kt` +
`SettingsViewModel.kt` + the 1.0.51 uploader tests, and pinned by
`SettingsKeysTest`. Nothing was re-added. Against the 13-field
`packages/shared/settingsSchema.js`, the one genuinely missing field was
`default3DSource` — now stored (`AppSettings.default3DSource`, DataStore,
default `udrop`, the catalog default) + shown in Settings + synced. It has
no consumer yet (no 3D viewer on Android) — it is stored and synced so an
extension-set value is never clobbered by an Android push. `downloadFolder`
is desktop-only (N/A); Firebase config is N/A by design. The Neon URL and
the TeraBox cookie are `table: null` in the schema and stay local-only.

**Cloud sync — the `public.settings` row, not a new store
(`core/settings/SettingsSync.kt`):** the shape is the one the extension
already uses (`saveUserSettingsNeon` / `getUserSettingsNeon`:
`public.settings` id `'config'`, the 10 table-backed fields +
`updated_at`) and the web's (`web/src/app/api/config/route.js` +
`web/src/db/schema.js`). The web's `/api/config` route was NOT used — it
needs a NextAuth session, which the app has no route to — and neither was
`user_configs.app_settings` (per-user NextAuth id). Direct Neon SQL over
the user's own connection string is the only shape the app can reach.
Sync is explicit: "Sync now" in Settings, with the last-synced time on
the status line. It never silently overwrites: only-cloud-changed pulls,
only-phone-changed pushes, both-changed is a CONFLICT that names the
fields and waits for "Keep mine" / "Use cloud" (wholesale pick). First
sync (no baseline) is a fill-empty merge, the extension's own rule — a
blank field takes the other side, both-set-different conflicts, and a
value equal to the schema default counts as UNSET (the code default is
not a choice, so a real choice on the other side wins instead of
false-conflicting). Change detection is per-field SHA-256 hashes stored
in DataStore — the baseline holds hashes only, never a secret (pinned:
the encoded baseline must not contain the secret value). A pull never
blanks a stored key (a blank cloud secret means "the cloud never had
it", not "delete yours"). A Neon failure throws loudly to the status
line; "Neon not configured" is the one quiet case.

**Update check on launch (audit line 103 — the false Settings text is
fixed):** `MainActivity.checkForUpdateOnLaunch` reads the stored
`updateCheckEnabled` and fetches the manifest ONLY when it is on; the
pure `decideUpdateOnLaunch` (`ui/update/LaunchUpdateCheck.kt`) opens the
Update screen for a newer build or a below-floor build, and does nothing
when up to date. A failed fetch logs loudly and carries on to the
gallery — the app never fails to start because the manifest was
unreachable. `UpdateScreen` now checks on entry (it used to wait for a
tap), so the launch navigation shows the result instead of an idle
screen. The Settings text now says what it does: on = check on launch
and open the Update screen for a newer or below-floor build; off =
Update screen only.

**Shared provider catalog (`data/upload/ProviderCatalog.kt`):** a port of
`packages/shared/providerCatalog.js` + `hostUploadLimits.js` (+ the
Telegram numbers from `telegramLimits.js`), the SINGLE source of truth
for hosts and caps on Android. The Settings host dropdowns, the upload
modal's host list + order + labels, the cap pre-flight
(`describeCatalogHostUploadLimit`), and the gallery model's host seeding
(`MediaItem.imageHosts` / `videoHosts`) all read from it. The cap
constants moved here from `TelegramLimits.kt` / `ImgbbUploader.kt` /
`VaultUpload.kt` (one definition each: ImgBB 32 MB, Telegram 20 MB
docs / 50 MB mp4, vault 20 MB, native 2 GB — the D-work numbers and the
B-work host list are the same numbers, one source). `TelegramLimits.kt`
keeps only the field/method selection and the destination-facing cap API,
which delegates to the catalog. Deliberate deviations, kept loud:
TeraBox is offered for images in the modal (catalog lists it video-only;
pre-existing Android behaviour); the catalog's `assertVaultBlobHostSizes`
is not ported (Android's vault legs select hosts instead of asserting a
set); `serviceForKey("telegram")` returns the video entry (Telegram is
in both lists — the video entry carries the caps). A host/cap change
needs exactly one edit, here, mirroring the JS catalog.

**Tests:** `ProviderCatalogTest` (22 cases — host lists, audio/3D/vault
derivations, defaults + options order, unknown-host nulls, configured
checks, all caps incl. the native-host lift, vault options +
normalize), `SettingsSyncTest` (18 — every plan branch: no-row push,
first-sync merge incl. the default-is-unset rule, both-sides conflicts
with exactly the both-touched fields, baseline round-trip + garbage
rejection + no-secret-in-baseline), `LaunchUpdateCheckTest` (7 —
toggle-off skip, below-floor blocked even with no newer build,
floor-equal not blocked, newer available, same version, unoffered
newer, floor wins over available). No JDK/kotlinc on the VM, so CI
(`:app:testDebugUnitTest`) is the verifier.

**Not verified here:** no JDK/Gradle on this VM, so no local test run —
CI is the verifier at merge. Not phone-tested: a real sync round-trip
(extension sets a key → Sync now pulls it; phone sets a key → Sync now
pushes it; both change the same key → conflict screen → Keep mine /
Use cloud); the launch check opening the Update screen on a newer
build and on a below-floor build; the 3D dropdown showing the synced
value. Cloud sync needs nothing enabled first on the web — the
extension only needs to have saved settings once (its Settings save
writes the same row); if the row does not exist yet, the first Android
sync pushes and creates it. A phone that never synced before and an
extension with different keys will hit the first-sync conflict screen
once — that is the design, not a bug.

## unreleased — detail-view source picker, download-to-device, link items

**Problem:** the detail view played exactly one host (Settings default) and
stranded the item on failure ("Open it from the extension"); there was no
Download button at all; and `kind='link'` rows were dead — the model carried
`link_url` / `canonical` / `favicon` but gallery/detail never rendered or
opened them, with no og fetch and no refresh.

**Fix 1 — per-host source picker (`ui/gallery/DetailScreen.kt`):**
`MediaItem.videoSources(preferred)` lists every host with a playable link,
preferred first — the same direct-first, watch-second order `displayVideo`
already played in (a t.me post page is skipped in both passes, exactly as
before); `displayVideo` is now `videoSources(...).firstOrNull()`, same
behaviour. `VideoPane` plays the preferred host first; an ExoPlayer error
(`Player.Listener.onPlayerError`, re-registered per source so the failure
names the host that actually failed) or a WebView main-frame error
(`onReceivedError` / `onReceivedHttpError`, subresource failures ignored)
shows a loud picker — "{Label} failed to load this video" + "Play from X"
buttons for every playable host + "Open on {Label}" for the failed host's
watch page. While playing, a "Playing from X" row offers the other hosts as
one-click switches. A retry of the same source re-runs the player via a
`retryKey` (the URL alone is unchanged). The fresh TeraBox dlink is now
minted only when the playing host IS TeraBox, and the player AND the
Download button share that URL — a download never fetches the stale link
the player just refused. Images keep the playable-first fallback
(`displayImage`) and now say so: "Showing from X — Y has no link for this
image" (the web image modal's label).

**Fix 2 — download-to-device (`data/download/`, `DetailScreen.kt`):**
a Download button under the media pane saves the ORIGINAL file from the
currently-playing/shown source — never a resized/thumb variant, never a
silent cross-host fallback. The app's existing storage model is plain file
writes through temp + rename (VideoThumbStore, UploadQueue); the
user-visible equivalent is MediaStore Downloads (`ItemDownloader`): the row
is created IS_PENDING (the temp file), bytes stream in with progress, the
pending flag clears only when the whole file landed — into
`Downloads/ImgVault/<sanitized title>.<ext>`. DownloadManager was NOT
used: it saves first and validates never, so an HTML watch page would land
as a file before anything could refuse it. Validation is the extension's
(`downloads.js` / `downloadTargets.js`, ported in `ItemDownload.kt`):
an HTML content-type throws before a byte is written, an empty response
throws after the stream and the pending row is deleted. Filename is the
extension's `getDownloadFileName` (title sanitised, extension from URL
path → content-type → kind default; a title already carrying an extension
keeps it). Progress shows bytes/total (indeterminate when no
Content-Length); failure is loud with the reason. Android 10+ only
(MediaStore Downloads needs API 29) — older phones fail loudly naming the
API level instead of silently doing nothing. Link items have no Download
button: they have no file (the extension throws the same way).

**Fix 3 — link items (`ui/gallery/`, `data/link/`, `MainActivity.kt`):**
link tiles render in the grid (`PhotoTile` link branch): preview image from
the chain, favicon overlay, link badge; no preview → the honest Link icon +
title (the web's Link2 placeholder), never a stretched favicon. Tapping a
link tile opens the URL in the browser (plain ACTION_VIEW intent — the app
has no Custom Tabs dependency; `ui/gallery/ExternalLinks.kt`
`openExternalUrl`, http/https only, false when unopenable) — when it cannot
be opened the detail screen opens instead and says so. The detail
`LinkPane` shows title + favicon + preview + URL + description + "Open
link". The preview chain is the extension's `pickLinkPreviewImage`
(`linkPreviewImageUrl → previewImageUrl → ogImage → thumbnailUrl`,
favicon excluded) — the last three come from `extra_metadata` (the
extension's `fromNeonMediaRow` spreads every extra key top-level, so no
columns exist; new `MediaItem` vals `previewImageUrl` / `ogImage` /
`thumbnailUrl` / `linkPreviewRetryAt` / `linkTargetUrl`). Self-healing
refresh is a port of `linkPreviewRefresh.js` (2.19.38) + the save-time
extractor (`extractMetaImageFromHtml` — same patterns, never a second
parser): failure-triggered only, one refresh per item per session (claim
set in `LinkPreviewRefresher`, one instance in `ServiceLocator`), 7-day
no-image gate (`extra_metadata.linkPreviewRetryAt`), a fresh URL equal to
the failed/stored one is gated instead of re-stored, a page FETCH failure
writes nothing and sets no gate. Writes go through
`GalleryRepository.saveLinkPreview` (column + gate deletion in one
statement — removing the gate from only one side would resurrect it) and
`setLinkPreviewRetryGate` (JSONB `||` merge, same as `mergeExtra`).

**Tests:** `MediaItemSourcesTest` (10 — playable-source ordering,
direct-beats-watch, t.me post-page skip, chain order + favicon exclusion,
link target, host labels), `ItemDownloadTest` (17 — HTML/empty rejection,
URL resolution incl. post-page skip, filename port cases),
`LinkPreviewTest` (18 — 7-day gate incl. boundary, refresh plan cases,
extractor pattern order + relative URLs + img fallback),
`LinkPreviewRefresherTest` (7 — fresh URL stored, no-image gate, dead-URL
gate, fetch failure writes nothing, session claim, gated item never
fetched, no-URL item throws). The refresher takes its Neon writes as
callbacks so it runs against `FakeHttp` with no database; `ItemDownloader`
has no unit test — MediaStore needs a real device, the phone covers it.

**Not verified here:** no JDK/Gradle on this VM, so no local test run —
CI (`:app:testDebugUnitTest`) is the verifier at merge. Not phone-tested:
picker on a real failed host, switcher + download of a TeraBox video
(fresh dlink path), download of a Filemoon watch-page video (must fail
loudly with the HTML message), link tile tap opening the browser, a healed
preview appearing after a refresh, and the 7-day gate suppressing a second
refresh are all still owed on the phone.

## 1.0.58 — rendered-page image resolve: shared Facebook photo links extract directly (2026-12-05)

**Problem:** sharing a Facebook photo post link (facebook.com/share/p/…) failed with "No video or image found" — yt-dlp has no extractor for share links, and the plain-fetch og:image fallback found nothing: Facebook serves a login/JS shell to a plain fetch, so the meta image never appears. The manual workaround (open the link in a browser, long-press the image) was rejected — sharing the link must extract the image directly, zero manual steps.

**Fix — rendered-page image resolve (step 3b, `data/upload/LinkMediaExtractor.kt`):** after the plain imageFallback returns empty or throws (including the login-wall throw, which is now remembered instead of thrown immediately), the page loads in the invisible WebView — the same attached 1x1 machinery browser-resolve uses — seeded first with the caller's cookies (WebView cookies, else the synced desktop session from 1.0.49), so the page opens logged-in. The scrape JS now also collects meta images (og:image family + twitter:image) and every `<img>` with its rendered size. `pickRenderedImageCandidates` takes the meta images first (as-is, no host filter — the same parity as extractImageUrlsFromHtml), else the largest content `<img>` (chrome excluded: avatar/icon/logo/sprite/emoji, the static-asset CDN, rsrc.php, svg, data: URLs, and anything under 200px on either side), capped at MAX_LINK_IMAGES. Found images download through the existing downloadImages path and the row waits QUEUED for the modal, like every other extracted link. When the render exposes nothing, the remembered plain-fallback failure (or the summary / no-media error) surfaces unchanged — no message changed for the still-failing case.

**Why not the alternatives:** yt-dlp's generic extractor cannot grow an extractor from cookies — the failure itself rules it out. mbasic/m.facebook.com is the same plain-fetch mechanism that already failed on this exact post (with the synced cookies in the header), on a deprecated endpoint. Facebook oEmbed returns an embed iframe, not a direct image, and needs a token. The rendered page is the only environment that has the image — it is also the environment the extension already works in, which is why its og extraction succeeds where the app's plain fetch fails.

**Traps:** the video early-return gate in scrapeRenderedPage is unchanged for browser-resolve — the image gate is an extra clause behind `wantImages`, so a video page with early `<img>` content cannot cut the video wait short. Cookie seeding is fire-and-forget + flush, the TeraBoxSessionRefresher shape (the setCookie callback is unreliable); the Domain attribute is only added for non-host-only cookies, or the jar rejects the seed and the page loads logged-out. The WebView needs the ACTIVITY context to attach — scrapeRenderedPage already casts context to Activity, unchanged.

**Tests:** `LinkMediaExtractorTest` (9 new — meta-first + dedupe + cap, largest content image wins, chrome exclusions, tiny-image skip, empty scrape, webViewCookieString domain/path/secure shapes). No local run — no JDK/Gradle on this VM; CI (`:app:testDebugUnitTest`) is the verifier at merge.

**Not verified here:** no CI run (unpushed), no phone test — the live proof is sharing the user's facebook.com/share/p/ post again and watching the image land in the queue. Also still owed: the 1.0.50–1.0.57 push, and the laptop/phone were asleep during this build so the exact share URL could not be pulled from the queue.

## 1.0.59 — pre-download destination pick: share → modal first, download after (2026-12-07)

**Problem, in his words:** the destination could only be picked AFTER the download — sharing a reel downloaded the whole file (37 MB) before he had chosen where it goes. He wants it the extension's way: share → the app opens → the modal shows immediately → he picks the host → only then does anything download.

**Fix — the pick moves before the download:**
- `MainActivity.handleShareIntent` enqueues ONLY (the 1.0.46 extract-on-share loop is gone) and remembers the first new item's id; the NavHost opens the queue as before. Link-dup at intake (1.0.50) is untouched — a duplicate link still toasts and creates no row and no modal.
- `QueueScreen` takes `autoOpenItemId`: a `LaunchedEffect` waits until the row shows up in the list (the DataStore Flow lags the enqueue by a frame), sets `selected`, and consumes the id — once, so a rotation or recomposition never re-opens it. `ACTION_SEND_MULTIPLE` auto-opens the first item; the rest wait as before.
- `extractLinkShare` moved out of MainActivity into `data/upload/LinkShareExtraction.kt` (same body, now takes the Context) and is called from exactly ONE place: the modal's Upload tap, for a fresh or failed link row. Dismissing the modal downloads NOTHING — the row stays QUEUED for a later tap.
- `UploadModal` works on a link row with no file: the header shows the shared URL + "Shared link · from X" (no fake byte size — the old size was the URL's length), the title field / vault switch / destination radios / Upload button are all live, and Upload is ENABLED. The destination list for a no-file row is EVERY host (`destinationsForKind(unknownKind = true)`: image options first, then the video-only hosts) with no cap partition — size 0 / blank mime rejects nothing, and the worker re-checks with the real file after extraction (a wrong-kind pick fails loudly there, and the row can be re-picked). The `isLinkOnly` error branch now shows ONLY for a FAILED link row, above the same form, so Upload retries the extraction from the modal; a fresh row never sees it.
- The modal's Upload on a fresh link row: extract first (the modal shows the EXTRACTING branch, no Upload button), then the existing TeraBox page-context refresh, then `startUpload` to the picked destination with the modal's title (a typed title survives — `startUpload` takes the modal's title over the extraction's filename title). On extraction failure the modal stays open on the FAILED row. Shared FILEs are unchanged: same auto-open modal, Upload starts the worker directly.

**Traps:** extraction runs in the ACTIVITY's `lifecycleScope`, not the screen's `rememberCoroutineScope` — a screen scope would cancel a 37 MB download the moment the user pressed Back; the Activity scope is what MainActivity used before 1.0.59. `extracting` (a screen `remember`) closes the double-tap window between the tap and the recomposition that hides the Upload button. A cancelled extraction puts the row back to QUEUED (NonCancellable reset, then rethrow) instead of FAILED — cancelling is not a failure. The modal's title/destination/vault remembers are keyed by item id, so the `selected` swaps (QUEUED → EXTRACTING copy → FAILED row) keep the user's picks.

**Tests:** `UploadDestinationsTest` (2 new — unknown kind offers all six hosts in order with no cap rejection; missing keys disable with reasons) + `QueueModalGatingTest` (5 new — fresh link extracts + can upload, failed link shows the error + can retry, extracting link has no Upload button, file rows never extract, an extracted link row is a file row). No local run — no JDK/Gradle on this VM; CI (`:app:testDebugUnitTest`) is the verifier at merge. The "enqueue starts no extraction" half is structural, not a JVM test: `extractLinkShare` has exactly one call site (the modal's Upload tap) and `enqueueShare` never extracted — no Robolectric in the test deps, and MainActivity cannot run in a JVM test.

**Not verified here:** no CI run (unpushed, pushing needs his go), no phone test — the live proof is sharing a reel link and watching the modal open before any download, picking TeraBox, and seeing the file extract then upload; plus dismissing the modal and confirming nothing downloaded.

## 1.0.60 — OTA install: the confirmation prompt was never launched (2026-12-17)

**Symptom (first real in-app OTA attempt, 1.0.58 → 1.0.59):** the update
screen said "The update did not go through. The system installer did not
install the update (status -1)." No system prompt ever appeared. Every
earlier build reached the phone by adb, so this path had never run live.

**Root cause:** `STATUS_PENDING_USER_ACTION` is **-1**. Committing a
`PackageInstaller` session does not show a prompt by itself — the installer
answers -1 with the confirmation prompt in `Intent.EXTRA_INTENT`, and the
APP must launch it. `InstallResultReceiver` ignored that intent entirely,
and `UpdateViewModel` treated every non-success status as a failure, so the
normal "waiting for your confirmation" step was reported as the failure and
the prompt was dropped on the floor. Download, hash verify, signing cert,
and the install permission were all fine — the flow died at the hand-off.

**Fix:** the receiver launches the `EXTRA_INTENT` confirmation prompt
(`FLAG_ACTIVITY_NEW_TASK`, typed `getParcelableExtra` on API 33+), fails
loudly if a pending-action broadcast carries no prompt, and logs every
installer verdict (`ImgVaultUpdate` tag). The ViewModel stays on
`Installing` for -1; the final verdict arrives as a second broadcast.
Failure text now carries the status NAME plus `EXTRA_STATUS_MESSAGE`
(`installFailureMessage`) — never a bare number again. Status map, for the
record (the old note here had it wrong): 0 SUCCESS, -1 PENDING_USER_ACTION,
1 FAILURE, 2 FAILURE_BLOCKED, 3 FAILURE_ABORTED (user cancelled),
4 FAILURE_INVALID, 5 FAILURE_CONFLICT, 6 FAILURE_STORAGE,
7 FAILURE_INCOMPATIBLE (signature mismatch).

**Consequence:** the installer code that runs during an update is the OLD
app's, so 1.0.58 → 1.0.60 in-app still hits the -1 bug. Getting onto 1.0.60
takes ONE manual APK install; every update FROM 1.0.60 onward goes through
the fixed path.

**Tests:** `InstallResultTest` (5 new — -1 is pending not failure, every
status name, failure text carries name + installer message). CI is the
verifier; the live proof is the next in-app update showing the system
prompt and installing.

## 1.0.61 — broken gallery tile: one dead url meant a mute placeholder (2026-12-17)

**Symptom:** one Dec 15 tile (a Reddit-titled photo) rendered as a bare
broken-image icon + title while every other tile loaded; the app-bar
title wrapped as Img/Vau/.. beside seven action icons.

**Root cause:** `PhotoTile` tried exactly ONE url — the first host
thumbnail from `MediaItem.thumbnail()`. A dead thumbnail, an item whose
only copy is on TeraBox (which `thumbnail()` never looks at), or an item
with only a `sourceImageUrl` (the web gallery's last fallback,
`getGalleryImageUrl`) all landed on the same mute placeholder, forever:
the TeraBox fresh-thumbnail heal was gated on `isVideo`, the link
preview heal only fired after a stored preview FAILED (an empty preview
never healed, and a healed url never retried because the failed flag was
remembered by item id alone), and no tile ever said why it was blank.

**Fix:** tiles walk a candidate chain — `MediaItem.tileImageCandidates`
(host thumbnails → host full images → video poster → TeraBox-only still
direct link → source image; Telegram post pages and a video's mp4 direct
link are never candidates) and `linkPreviewCandidates` (stored preview
chain → the same host/source chain, mirroring the web). Each failure is
logged and advances the chain; when every candidate is exhausted the
tile heals (link: re-scrape via `LinkPreviewRefresher`, including the
empty-preview case, and the healed url is tried immediately from the
result, not after the next sync; TeraBox: fresh thumbnail + fresh direct
link for stills too) and only then shows the placeholder WITH the reason
and an in-place Retry. `TileFallback`/`VideoPlaceholder` take a `reason`.
App bar: title `maxLines=1, softWrap=false`, four actions visible
(sort/queue/vault/settings), update/trash/collections in the overflow
menu — seven 48dp actions left the title ~36dp.

**Tests:** `MediaItemSourcesTest` (6 new — candidate order, source-only,
TeraBox-only still vs video, Telegram post page excluded, link chain
fall-through, dedupe/non-http dropped). CI is the verifier; live proof
is the Dec 15 tile showing its photo, or naming why it cannot.

## 1.0.62 — gallery redesign: brand purple, bottom navigation, uniform grid (2026-12-17)

**Problem, in his words:** "UI টা currently shit" — mockup approved
same day ("এইভাবেই বানাও"), built exactly as mocked. The brown
Material dynamic colours are gone: `ui/theme/Theme.kt` is a FIXED
deep-purple dark scheme around the launcher bolt's #370278
(`BrandColors`), so every screen looks like ImgVault on every phone.
No dynamic-colour toggle — it needs a stored preference + Settings
row + theme plumbing, not a cheap add; revisit only if he asks.

**Navigation mapping (old seven-icon top bar → new homes, nothing
lost):** sort → header icon (same 7-mode menu); vault / upload queue
/ settings → floating pill bottom navigation in `MainActivity`
(Gallery / Vault / Queue / Settings, pink dot on Queue while
anything waits, tab switches use popUpTo-start + save/restoreState
so screens are not stacked twice); collections / trash / app update
→ header overflow menu (the search pill's tune icon opens the same
menu). The bar shows only on the four tab routes (+ collection
gallery); detail/trash/collections/login/update screens keep their
back arrows and no bar. Share intents still land on the Queue tab
with the destination modal auto-opened; the launch update check
still opens the Update screen. Tab screens carry ~104dp bottom
padding so content clears the floating bar.

**Gallery:** bolt tile + "ImgVault" + "<total> items · backed up"
(total from the Room cache, `GalleryViewModel.totalCount`), search
pill ("Search photos, hosts, tags…"), kind chips with counts
(selected = light pill), sort row ("Newest added · all hosts" +
Select). Select mode is NEW (there was no gallery multi-select):
Select or long-press enters it, tiles get a check ring, the floating
selection bar offers bulk move-to-trash with a confirm dialog and a
loud failure count. The grid is the approved UNIFORM three-column
square grid — `buildUniformGrid` in `ui/grid/JustifiedLayout.kt`,
date headers carry counts ("Today · Thu, Dec 17 · 6 items"), tiles
rounded 14dp, video badge is one dark pill bottom-left, link/audio
kind badge top-right. The vault draws the same grid (one grid rule
kept); pinch still changes density, now 2–5 columns. The old
justified geometry (`buildGrid`) stays for its tests but no screen
draws it. The 1.0.61 tile candidate-walking/heal/retry behaviour is
untouched — the redesign only re-skins around it.

**Tests:** `JustifiedLayoutTest` +3 (uniform 3-column geometry +
counted headers, short last row keeps column width + singular
"1 item", yesterday header text). CI is the verifier; live proof is
the gallery matching the mockup on his phone, bottom nav switching
tabs, and a share still opening the queue modal.

## 1.0.63 — real icon in the header; TeraBox tile names its failure (2026-12-17)

**Icon:** 1.0.62's header bolt was the mockup's generic Material
`FlashOn` glyph on a gradient tile — a redraw, not his icon. The
header now draws the REAL asset: `nextgen-extension/public/icons/1.png`
copied byte-identical to `res/drawable-nodpi/imgvault_icon.png`
(sha256 `f24baa43…` both sides). The launcher icon was already the
real artwork (adaptive foreground + mipmaps derived from the same
512px source, #370278 + white bolt) and is untouched. Rule: brand
marks in the UI come from the canonical asset file, never a vector
redraw.

**TeraBox tile failure:** the Dec 15 tile said "TeraBox refresh
failed" + Retry, while TeraBox UPLOAD from the app worked fine the
same day — session/cookie alive, NOT auth expiry, NOT a daily-cookie
problem. The divergence was heal-vs-upload: upload refreshes the
page context first (QueueScreen, when stale >11h or bdstoken
missing) and mints by KNOWN PATH (`fileLinks` filemetas, no listing);
the tile heal refreshed nothing (it raced the gallery-open refresh)
and ignored the item's stored `teraboxPath`, depending on the root
listing containing the fs_id. Root cause of the generic label: the
mint calls
(`resolveThumbnail` / `resolveDlink`) returned `String?`, so every
failure — no cookie, dead session (errno -6), security-verification
gate (errno 4000023, stale jsToken), file gone (errno -9 / not in the
root listing), network drop — collapsed into the same null. The tile
heal also never ran the page-context refresh itself: it raced the
gallery-open refresh (tiles mint before the headless WebView lands)
and the client's old 4000023 retry used the plain-HTTP token scrape,
which is dead (simple-verify gate).

**Cookie lifecycle (his question: new cookie every day? NO):** the
session cookie (`ndus`/`bduss`) is durable for days; only the jsToken
(~12h, with bdstoken/dp-logid page context) is perishable, and
`TeraBoxSessionRefresher` renews it by itself in a headless WebView
(gallery open when stale >11h, upload modal, trash, and now the tile
heal). Auth is both: WebView login captures cookie + token into the
secure store, a pasted cookie is the other way in; either way the
refresher keeps the token fresh while the cookie lives. A new login
is needed only when the cookie itself dies (errno -6) or TeraBox
gates the session (4000023 that a refresh cannot clear).

**Fix:** the tile heal mints by known path first
(`mintByPathDetailed`, one filemetas call — the upload shape), with
the root-listing fs_id lookup as the labelled second method only
when the path is gone (errno -9, renamed/moved) or never stored; on
a verify/login failure it runs the page-context refresh and retries
once, exactly like the upload path. Mints return `TeraBoxMintOutcome` (Success(url) /
Failed(message, errno, needsLogin, needsVerify)) from
`core/terabox/TeraBoxMintOutcome.kt`; errno mapping is pure and
unit-tested (-6 login expired, 4000023 verification required, -9
file no longer on TeraBox, anything else keeps errno + server
errmsg; no-cookie / no-token / gone / HTTP / network each name
themselves). `listRootDetailed` carries the reason instead of an
empty list (strict delete mode still throws, now with the real
message). The tile heal, on a needsVerify/needsLogin failure, runs
the page-context refresh and retries the mint once before showing
anything; a still-dead session shows the reason plus a "Log in" tap
target to Settings next to Retry. The refresher is mutex-guarded so
a gallery of stale tiles spawns one WebView, not one per tile (the
dedupe checks bdstoken too, so the upload path's refresh-for-bdstoken
is not skipped).

**Tests:** `TeraBoxMintOutcomeTest` (8 new — every errno class, the
no-cookie/no-token/gone messages, failure picking). CI is the
verifier; live proof is the Dec 15 tile either showing its photo
after the self-heal or naming the exact reason it cannot.

## 1.0.64 — tile heal cancelled itself; tiles back to original aspect (2026-12-17)

**Crash symptom:** the Dec 15 tile read "TeraBox refresh crashed:
The coro…" with Retry printed over the reason text. The exception
was Compose's `LeftCompositionCancellationException` ("The coroutine
scope left the composition") — the heal was cancelling ITSELF.
`PhotoTile`'s heal ran in `LaunchedEffect(exhausted, triedFresh)`
and its first step was `triedFresh = true`: changing an effect key
cancels the running effect coroutine and relaunches it (the new run
returned immediately on the triedFresh guard). The mint's first
suspension point threw the cancellation, plain `runCatching`
swallowed it into a fake `Failed` outcome, and the cancelled
coroutine kept writing tile state. Uploads were unaffected — only
the tile effect had the self-cancelling key.

**Fix:** `triedFresh` is never an effect key; Retry bumps a
`healAttempt` counter key instead. Every suspending call in the
tile (and the gallery-open refresh, bulk trash) goes through
`runCatchingCancellable` (`core/coroutines/CancellableResult.kt`),
which rethrows `CancellationException` — cancellation is control
flow, never a failure outcome. `TeraBoxClient`'s catch blocks
rethrow it too. A mint that genuinely throws now names the
exception class (`teraBoxMintCrashFailure`) and logs the throwable.

**Overlap:** Retry/Log in floated over the tile corner while the
fallback centred its reason text, so a long reason ran underneath
the button. Actions now render in flow at the bottom of the
fallback column (`TileFallback`/`VideoPlaceholder` take an
`actions` slot), the photo scrim and duration badge no longer draw
over a fallback, and the fallback adapts to tile height: short
tiles drop icon+title and give the height to reason+actions, tall
tiles give the reason up to six lines so the errno is not the part
that gets cut.

**Original aspect:** the 1.0.62 uniform square grid is gone. The
shared grid is justified rows again (`buildGrid` in
`ui/grid/JustifiedLayout.kt`, gallery AND vault): rows share one
height, tile widths follow each item's stored width/height
(`tileAspectRatio`, shared by `MediaItem` and `VaultItem`; missing
dimensions get a square, ratios clamp only at 0.4–3.0 extremes),
date headers keep their counts, and pinch changes the row density
(target ratio ~2–5 photos per row) instead of a column count. A
last row of many narrow tiles solves down so tiles+gaps never
overflow the screen. `buildUniformGrid` was deleted, not kept as a
second path.

**Tests:** `CancellableResultTest` (3 — cancellation propagates,
ordinary failure captured, success passes), `TeraBoxMintOutcomeTest`
+1 (crash names the class), `JustifiedLayoutTest` reworked
(original aspect under counted headers, missing-dimension square,
pinch density packing, narrow last row fits). CI is the verifier;
live proof is the Dec 15 tile showing its photo (or an exact,
readable reason with Retry clear of the text) and portrait/landscape
tiles at their own shapes.

## 1.0.65 — link previews: rendered page is the second method (2026-12-17)

**Root cause:** the link-preview heal only ever ran the plain fetch
(`LinkPreviewRefresher`: OkHttp GET + `extractMetaImageFromHtml`).
On JS/login-shell sites (Facebook & friends) that HTML has no
og:image at all, so the heal gated the item for 7 days as
"No preview image found on the page" while the rendered page —
which the app could already scrape since 1.0.58 — had the image.
Manual Retry also did nothing: it re-ran into the session claim /
7-day gate (`AlreadyClaimed`).

**Chain now** (each step labelled in the log, never silent):
stored preview chain → plain fetch og/twitter/meta/img extraction →
**rendered page** (`LinkMediaExtractor.scrapeRenderedPreview`, the
same invisible-WebView + seeded-cookies machinery as
`renderedImageResolve`, meta images first else largest content
`<img>` ≥200px, chrome excluded). The favicon is NOT a step: it
already renders small in the tile corner, and stretching a 16px
icon across the tile would look broken — the loud reason stays.
A found URL persists through the same `saveLinkPreview` write.
The 7-day gate is set only on a proven no-image verdict (page
loaded plain or rendered, no usable image, or still serving the
dead URL); fetch/scrape failures return a named `Failed(reason)`
— HTTP code, unreachable, rendered page did not load, scrape
error — each its own tile note via `linkPreviewFailureNote`.
Manual Retry passes `force = true` and really re-runs the chain.
Detail view heals on open when no preview was ever stored, same
as the tile (it only healed on load failure before).

**Header ghosting:** the sticky date header's background was
`BrandColors.Background` at 0.92 alpha, so the previous day's
tiles ghosted through the header text while scrolling (Dec 17
screenshot). Opaque now — a sticky header background is never
translucent.

**Tests:** `LinkPreviewRefresherTest` +6 (plain-shell →
rendered heals, plain HTTP 403 → rendered heals, rendered
no-image gates with both failures named, rendered scrape failure
sets no gate, rendered dead URL gates, force bypasses claim+gate;
fetch-failure/no-URL now named `Failed` results, not throws),
`LinkPreviewTest` +1 (failure-note classes). Live proof is the
Dec 4 link tile showing its preview, or naming the exact reason.

## 1.0.66 — settings redesign: grouped summary cards, editors behind rows (2026-12-18)

**What:** Settings is now the approved mockup — real icon tile +
"Settings / Hosts, sync and updates", grouped cards (HOSTS & KEYS /
SYNC / APP, 20dp radius, white-5% fill, section labels), each row an
icon tile + title + subtitle + status value + chevron. Every control
from the old one-long-form screen survives behind its row as an
editor sub-page in the same screen (`SettingsPage` in
`ui/settings/SettingsScreen.kt`, back handler returns home first):
Neon connection string + Test, TeraBox login + cookie + jsToken,
Telegram token + channel, Filemoon/uDrop×2/Pixvid/ImgBB keys,
Facebook login, cookie sync (key + QR scan + Check sync + status),
cloud sync (Sync now + status + conflict pick), the four defaults
dropdowns, the update-check toggle + a manual-check button into the
existing Update screen, Trash into the existing Trash screen, About
(real icon + installed version). Same `SettingsViewModel`, same
drafts, same global Save on every editor page — a UI restructure, no
behaviour change. Rows the mockup did not draw but the old screen had
(ImgBB, Neon database, Facebook, Defaults) are extra rows in the same
cards — dropping them would have lost real controls.

**Statuses are real state only** (`ui/settings/SettingsStatus.kt`,
pure, pinned by `SettingsStatusTest`): a stored key reads "Key set",
never "Connected" (no live check ran); Filemoon has NO disabled flag
in app state, so the mockup's red "Disabled" / "PermaVid" is not
shown — it reads like every other key host; settings cloud sync is
manual-only (no on/off toggle exists), so its value is the last run's
age ("Never synced" until then), never "On"; TeraBox shows the stored
session ("Logged in" only with a cookie), not an account email (the
app stores a cookie, not whose it is); cookie sync shows the real
mailbox cookie count + push age (stale >48h warns, read failure says
"Check failed", before the first read "Checking") via the new
structured `cookieSyncSummary` flow beside the existing status line;
the version is the PackageManager read, same as the update screen.
Trash shows no count and no auto-delete note — neither is known
cheaply in Settings and no auto-delete exists; the row opens Trash.

**Trap:** the collected `cookieSyncStatus` String flow shadows the
pure `cookieSyncStatus(summary, now)` function — the screen collects
it as `cookieSyncText`. Keep it that way.

## 1.0.67 — remaining pages: vault, queue sheet, detail, trash, collections (2026-12-18)

**What:** all remaining approved mockups built in one release, same
design language as gallery/settings. Shared chrome lives in
`ui/common/PageChrome.kt` (gradient + glow, real-icon tab header,
back-circle pushed header, section labels, grouped card, host
letter tiles) — one copy, every page draws it.

**Vault:** locked = full-password entry (letters/symbols, NOT a
numeric PIN — his correction), eye toggle, lock tile, REAL row
count (`VaultRepository.countVaultItems`, counts rows, decrypts
nothing; a failed read shows no count, never a made-up one).
Unlocked = Secret Vault header + lock action, search pill, kind
chips with real counts, the shared justified grid. Unlock/move
logic untouched.

**Queue + destination sheet:** card rows with real states; the pick
is a bottom sheet driven by ONE generalized capability list
(`data/upload/HostCapabilities.kt`), DERIVED from `ProviderCatalog`
(image = catalog image services + TeraBox Android extra; video =
catalog video services; audio = catalog audio services; 3D =
`threeDHost`). Every host always listed; a host that cannot take
the shared item's kind greys out AUTOMATICALLY (his example: share
a video → ImgBB greyed) with the reason on the row ("Image only ·
can't take this video"), never hidden. Reason priority: kind >
missing key > size cap. A stale picked host that greys out moves
the radio to the first host that can take it. Unknown-kind link
rows grey nothing (1.0.59 pre-download pick unchanged; dismiss
downloads nothing).
**Code-reality corrections vs the mockup:** Pixvid is an IMAGE host
(`PixvidUploader.uploadImage`) — the mockup greyed it for an image,
wrong; uDrop is video/audio/3D with no image leg. Capability sets:
TeraBox + Telegram image/video/audio/3D, ImgBB + Pixvid image-only,
Filemoon video-only, uDrop video/audio/3D. Settings' Pixvid editor
subtitle said "Video host" — fixed to "Image host".

**Detail:** scroll page, media card at the item's aspect (link
items natural height, never clipped), served-by + duration pills,
title/description/chips, tags + collection (Change wired), host
copies with per-host detail (TeraBox path + fs_id, Telegram
message id, watch+direct; missing host = Missing row), source,
file & dates, technical (ID/kind/hashes/EXIF/vault/AI). Field set
= `packages/shared/mediaFieldRegistry.js`; mapping is pure in
`ui/gallery/DetailFields.kt`, pinned by `DetailFieldsTest`.
`MediaItem` gained the columns the queries always selected but the
mapper dropped (fileTypeSource, creationDateSource, lastVisitedAt,
spz/texture sizes, configJson, createdAt, updatedAt) — defaults
keep old cache blobs decoding. Display depth only: description/tag
editing and missing-host re-upload are NOT wired on Android
(parity gap), so no Edit/Add/Retry affordance is drawn for them;
per-host open + download are real. In-pane Download button
removed — host-copy rows carry per-host download.

**Trash:** card rows, deleted date, per-item restore/delete,
Restore all (new, counts failures loudly) + Empty trash pinned.
**No days-left countdown:** no auto-delete/retention rule exists
anywhere in the data (checked extension/web/Android Dec 18), so
the mockup's "28 days left" would be a fake — the header says
items stay until deleted forever. Host-cleanup delete unchanged.

**Collections:** two-column cards, cover collage of up to three
REAL item thumbs (`CollectionsRepository.coverThumbs`, one query,
vaulted rows excluded; none = folder mark, never a fake picture),
name + real count, dashed New collection card, rename/delete on
the card overflow. CRUD untouched.

**Tests:** `HostCapabilitiesTest` (4), `DetailFieldsTest` (7),
`UploadDestinationsTest` reworked for all-hosts-greyed (image/
video/audio/3D greying, capability lines), `CollectionsLogicTest`
+1 (cover grouping). CI is the verifier; live proof is each page
matching its mockup on his phone, a video share greying ImgBB in
the sheet, and the vault count reading real.

## 1.0.68 — parity batch 1: host deletes, detail heal, pull-refresh, density, clear key/cache (2026-12-18)

**What:** the seven quick wins from `~/workspace/imgvault-parity-gaps.md`
(#10, #11, #34, #35, #20, #21, #43), so Android matches
extension/web on these.

**#10/#11 Filemoon + uDrop delete.** The shared plan's rules
(`packages/shared/galleryHostDeletes.js`) now run on Android:
`TrashLogic.hostPlan` carries `filemoonFilecode` (stored fileId
first, else parsed from the /d/ or /e/ URL) and `udropFileId`
(stored fileId only — uDrop URLs carry no id). A copy WITH an id
deletes fail-closed (missing key throws, row stays; API failure
throws with the server's message); a copy with NO id warns loudly
and the row delete proceeds — the manual-dashboard warning only
survives for unidentifiable copies. Calls: Filemoon
`GET api.byse.sx/file/delete?key&file_code` (status 200), uDrop
authorize → `POST /api/v2/file/delete`. uDrop VAULT blobs delete
through the same call by `encryptedBlobFileId` (missing id/keys
throw — vault rule); the old "Android stores no uDrop keys"
message was stale and is gone. Enabler: `HostLink.fileId` — the
mapper used to drop the stored fileId/fs_id, so no copy was even
addressable. No per-host delete row exists in detail, so nothing
was wired there.

**#34 Detail heal chain.** The tile's candidate chain + heal moved
into `ui/gallery/HealedImage.kt` (`rememberHealedImage` /
`HealedImageState`) — ONE machinery, tile and detail both draw it.
Detail image: full-size display URL first, then host
thumb/full/poster/source, then the TeraBox mint; link pane: stored
preview chain → host/source → plain→rendered re-scrape. Exhaustion
names the reason with Retry (login-needed names Settings →
TeraBox). The tile keeps only its disk-thumb + video-frame paths.

**#35 Open + copy.** Host-copy rows and Source rows: open (failure
named, was silent) + copy-to-clipboard with named feedback
(`copyToClipboard` in `ExternalLinks.kt`); link pane gets Copy
link beside Open link.

**#20 Pull-to-refresh.** Gallery: `PullToRefreshBox` → real delta
sync; manual failure shows a dismissible banner with Retry over
the cached grid (background failures stay log-only). Vault:
re-reads rows staying unlocked; failure named, items stay, never
re-locks.

**#21 Density persistence.** `AppSettings.gridDensity` (DataStore),
one value for gallery + vault (same grid). `JustifiedGrid` is
density-controlled now; callers persist when photos-per-row
changes. Read path normalizes (null/NaN → 1f, clamp 0.55–1.8);
`AppSettings.gridColumnsFor` is the mapping, pinned by
`GridDensityTest`.

**#43 Clear key / clear cache.** Every secret editor: "Clear
stored value" → confirm dialog → deleted, draft dropped, result
named (`SecretField` enum + `clearSecret`); empty-field-keeps-old
stays and the field says so. Clearing the TeraBox session clears
cookie + jsToken + bdstoken + dp-logid together. New Settings →
Storage: measured cache size (Coil image cache + video thumbs,
`data/cache/AppCache.kt`), Clear frees and names real freed
bytes; upload queue / gallery cache / settings / secrets are data,
untouched. Also fixed: Settings home Pixvid subtitle still said
"Video host" (1.0.67 fixed only the editor) — "Image host" now.

**Tests:** TrashLogicTest reworked +5 (plan legs, filecode parse),
Filemoon/Udrop delete request+parser tests +5, GridDensityTest +4.
CI is the verifier; live proof is a Filemoon/uDrop permanent
delete cleaning the host copy, a dead detail image healing or
naming its reason, pull-refresh on both grids, density surviving
restart, and a cleared key reading "Not set yet".

## 1.0.69 — parity batch 2: kind foundation (audio, link creation, 3D scene upload) (2026-12-18)

**What:** gaps #3, #4, #1 from `~/workspace/imgvault-parity-gaps.md` —
the kinds beyond image/video are first-class on Android now.

**#3 Audio end-to-end.** The worker decides kind through the one
capability list (`uploadKindOf`), never `mime.startsWith("video/")`
alone: an audio file inserts kind `audio`, `isAudio` in
extra_metadata, file_type = the audio mime, duration probed from the
header, host links nested under `videoHosts` (songs ride the video
hosts, extension shape). Modal greying was already capability-driven
(TeraBox/Telegram/uDrop take audio; Filemoon/ImgBB/Pixvid grey with
reason). Extracted audio keeps its audio mime (was video/mp4 via
`videoMimeForFile`) and defaults to uDrop (extension song default).
Vault upload + move-in write kind `audio` + `isAudio` in the
encrypted metadata. Detail already played audio through the
ExoPlayer pane once `isAudio` is true; tile now shows the music
mark + duration pill from `isAudio`, not only `file_type audio/`.
**Heal:** rows Android mis-kinded before this release (kind `image`,
file_type `mp3`, no isAudio) read as audio on the phone — the shared
`isAudioMediaItem` rule in `MediaItem.isAudio` + the gallery kind
derivation. Read-side only; Neon rows are never rewritten silently.

**#4 Link item creation.** The share sheet gains Download media /
Save as link modes for a link row carrying a URL (FAILED extraction
rows included — the rescue path). Save-as-link runs direct from the
modal (the rendered-page preview scrape needs the Activity): dup
re-check, plain-fetch title+og preview → labelled [rendered-page]
second method, then the extension's link row shape (kind `link`,
is_link, canonical via Android's `canonicalizeLinkUrl`, origin
favicon, extra_metadata `{}`). No host upload, nothing downloaded
but the preview scrape. Failure names itself in the sheet, row kept.

**#1 3D scene upload.** A lone model file (.spz/.glb/…) or a bundle
shared together (.spz + texture .webp + config .json, classified by
`classifySceneBundle`, one queue row, parts in its dir) uploads to
the picked 3D host (uDrop/TeraBox/Telegram; others grey in the sheet
and fail loudly in the worker). Row = extension scene shape: kind
`scene`, file_type `model/<ext>`, spz/texture/config columns
(config flattened by the `sceneConfig.js` port), `sceneFiles` host
ids in extra. Missing bundle part / invalid config JSON fails
loudly before any byte goes out. Scene + vault toggle fails loudly
(scene vaulting unbuilt everywhere). Tile shows the scene mark;
detail shows the texture + honest "viewer not built yet" (gap #2).
Remainder: in-app file picker for bundle assembly is gap #5 —
share-path bundle works now.

**Tests:** HostCapabilities +4 (audio/scene eligibility, bundle
classification, shared audio extensions), GalleryRepository +3
(audio/scene/link insert shapes), QueueModalGating +1
(canSaveAsLink), GalleryFilter +1 (mis-kinded mp3 heal),
LinkPreview +1 (favicon), SceneConfig +3 (flatten port). CI is the
verifier; live proof is an mp3 share landing under the Audio chip
with a playing detail, a shared link saved as a link item with
preview, and a .spz (+texture/config) share uploading as a scene.

## 1.0.70 — kind foundation fix-forwards (2026-12-18)

Same-day audit of the 1.0.69 paths found: Telegram document uploads
(audio/scene) stored no watch URL (empty `spz_url`, no host-copy
link) — the document result now carries the t.me post page and the
insert nests `videoHosts.telegram` for document rows too. Scene
tiles lead with the texture; audio/scene tiles no longer try the
TeraBox direct file as a picture. The worker kind-guards the picked
host (a pre-download pick that cannot take the extracted kind fails
loudly before bytes go out). Audio shares default to uDrop at
intake. Detail audio host copies drop Filemoon (it rejects audio —
a permanent fake Missing). Player direct-media endings cover the
full audio extension list.

## 1.0.71 — parity batch 3: detail editing, prev/next, EXIF at intake (2026-12-18)

**What:** gaps #32, #33, #38 from `~/workspace/imgvault-parity-gaps.md`
(#22's tag-edit leg rides #32).

**#32 Detail field editing.** Edit sheet (title row + overflow) edits
title, description, tags (chips add/remove), creation date (text +
date picker, blank clears), source page/image URL; link items add
link URL (canonical recomputed beside it), images add the two host
URLs the web edits (Pixvid/ImgBB). Collection Change already worked.
Write shape = the web PATCH, not the extension's full-row upsert:
targeted column UPDATE (`data/DetailEdit.kt` pure builder +
`GalleryRepository.updateItemFields`), only named columns +
`updated_at`, trashed/gone row refuses loudly via RETURNING.
Host-URL edits sync `extra_metadata.imageHosts` exactly like the web
(`syncImageHostUrl`: new url in, existing directUrl NOT replaced,
deleteUrl/thumbnail kept; clear drops url/display/direct + the
top-level mirror). Filemoon/uDrop/TeraBox/Telegram URLs stay
read-only — editable nowhere, their cleanup ids (filecode, file_id,
fs_id, messageId) ride beside them and a typed URL would orphan
cleanup. UI is optimistic: edit shows at once, failure reverts to
the pre-edit item and names itself. A hand-set creation date stamps
`creation_date_source = 'Manual edit (Android)'` — honest provenance,
never keeps claiming EXIF/OS.

**#33 Prev/next.** Arrows + "n / N" pinned above the detail actions,
gallery AND vault detail. The grid hands the detail screen its exact
displayed id order at tap time (`DetailNavList` — active search /
kind filter / sort / collection scope), the walk stops at both ends,
never wraps (extension arrows). Arrows not swipe: the media pane
owns horizontal gestures (zoom pan, video seek). Process-local list:
cold start into detail draws no arrows, never a fake position.
Navigating reloads the row fresh (EXIF included), resets scroll +
download state.

**#38 EXIF at intake.** Image intake (shared file + downloaded
image — both land as a local file in `UploadWorker.buildMetadata`)
extracts EXIF via framework `ExifInterface` (`data/upload/
ExifExtractor.kt`, pure shape builder + device reader) and stores
it in the `exif_metadata` column — the extension's column, which
Android never selected before, so Technical EXIF only ever showed
the legacy extra mirror. Keys/types mirror exifr's revived output
(DateTime→ModifyDate, ISOSpeedRatings→ISO, rationals divide out,
dates ISO instants, GPS decimal degrees + latitude/longitude).
**GPS is kept, nothing stripped — same as the extension** (it stores
GPS in Neon plaintext too). Differences, named: IPTC/XMP/JFIF/ICC
segments are not read on Android (exifr reads all). Creation date
now follows the extension priority — EXIF DateTimeOriginal →
ModifyDate → CreateDate beats file mtime, source column names the
key. Parse failure logs loudly and the upload continues without
EXIF (extension behavior). Detail load (`ITEM_SQL`/`ROW_SQL`) selects
`exif_metadata`; the gallery feed does not (cache stays lean).
**Vault:** EXIF rides INSIDE the encrypted metadata, never the
plaintext column — vault upload + move-in embed it, move-in blanks
`exif_metadata` + strips the extra mirror (before this, a vaulted
row would have kept plaintext EXIF in Neon), move-out writes it
back. Pixvid/Filemoon inserts also gained the
duration/fileTypeSource/creationDate fields the other hosts already
stored.

**Tests:** DetailEditTest (9: validation, date shapes, targeted
SQL, canonical, host sync keep-delete-handle, optimistic copy),
DetailNavTest (4), ExifExtractorTest (5: exifr keys/types, GPS kept,
honest null, rational, date priority), GalleryRepositoryTest +2
(exif column / null). CI is the verifier; live proof is editing a
title/tag/date on the phone and seeing it stick after reopen,
arrows walking a filtered gallery + the vault, and a fresh camera
photo share showing EXIF rows in Technical.

## 1.0.72 — parity batch 4: tag filter + collection/tag pick at upload (2026-12-18)

**What:** gaps #22 (remaining legs) and #8 from
`~/workspace/imgvault-parity-gaps.md`. Tag display/edit shipped in
detail (1.0.67/1.0.71); search already matched tags (verified in
`GalleryFilter.matchesQuery`, extension fields) and still does.

**#22 Tag filter + visibility.** Gallery: a tag chips row under the
kind chips — every real tag in the current collection scope with
its count, most-used first, derived from the loaded items
(`GalleryFilter.tagCounts`, case variants one row, an item counts
once per tag; no tags anywhere = no row, never an invented
catalogue). Tap scopes the grid to that EXACT tag (case-insensitive,
never substring — "cat" does not pull "category" the way search
does), tap again clears; the banner names the scope with a loud
"Show all", same as the collection banner. Detail tag chips are
tappable now: `gallery-tag/{tag}` opens the gallery scoped to it.
Pipeline order: collection → tag → search → kind → sort; kind
counts are taken over the collection+tag+searched set. Vault: tags
were already inside the encrypted metadata and the list state
already decrypts it — `VaultItem.tags` surfaces them (empty when
unreadable, never guessed), the unlocked pane gets the same chips
row + banner, and vault search matches tags too.

**#8 Collection + tag pick at upload.** The destination sheet
gains a Collection picker (existing collections with counts,
"No collection", inline "New collection…" create — a failed load
or create is named in the sheet, nothing silently selected) and a
Tags entry (picked chips with remove, free entry comma-splitting,
existing-tag suggestions with counts from the gallery cache,
typed-but-not-added text flushed on Upload/Save). The pick is
stored on the queue row (`QueuedUpload.collectionId/Name/tags`,
defaults keep old queue JSON decoding) BEFORE any download, so
every sheet intake applies it: file, link extraction (extra files
inherit the pick), save-as-link, scene, audio, vault. Defaults
(none picked) = the old behaviour; dismiss still downloads
nothing; pick-before-download unchanged. Inserts write the pick:
gallery + link inserts gained `tags` (jsonb, normalized like the
detail editor) + `collection_id` columns and `RETURNING id` — the
collection count increments only when the row actually landed, so
a retried worker / double-tap on ON CONFLICT DO NOTHING never
counts twice. Vault upload: tags ride INSIDE the encrypted
metadata (like a move-in's), `collection_id` is stored but the
count does not move (vaulted items are excluded from it;
move-out increments then — same as move-in keeping the id). A
collection deleted between pick and insert fails the insert
loudly on the FK; the row stays FAILED with the reason and the
sheet can re-pick.

**Tests:** GalleryFilterTest +6 (exact-tag scope, tag+collection
combine, no-filter, counts derivation/casing/dedupe, empty,
search-still-matches-tags), GalleryRepositoryTest +4 (upload/link
insert pick shape + defaults), VaultUploadTest +2 (tags inside
metadata + empty default), UploadQueuePickTest +2 (pick survives
the queue JSON round-trip, pre-pick rows decode with no pick).
CI is the verifier; live proof is a detail tag tap landing on a
tag-scoped gallery, vault tag chips filtering, and a share picked
into a collection + tags showing both on the landed item.

## 1.0.73 — parity batch 5: 3D scene viewer (2026-12-18)

**What:** gap #2 from `~/workspace/imgvault-parity-gaps.md`. Scene
detail's "viewer not built yet" note is gone: the texture card (tap
anywhere, or the View in 3D button) opens a full-screen viewer with
touch orbit / pinch zoom / two-finger pan, reset + fullscreen
(immersive) buttons, and the extension/web hint line. Prev/next is
untouched — the viewer is an overlay on the detail screen and
closing it lands back exactly where the walk was.

**Route: bundled core, native bytes.** Rendering is the shared
`packages/scene-viewer/index.js` (Spark splats + OrbitControls, the
same core the extension page and web `/scene-viewer` run), bundled
with three + Spark (both MIT) into one minified IIFE committed at
`app/src/main/assets/scene-viewer/scene-viewer.js` (3.0 MB raw,
~1.0 MB gzipped in the APK). `android/scene-viewer/` holds the host
entry + vite config + rebuild README; CI stays Gradle-only, the
asset is committed like any other. The web route was rejected: it
would put scene URLs in a remote page and depend on the deployment
being up; bundled works offline once the scene is cached.

**Data layer mirrors the extension's host split.** The page only
ever loads `https://imgvault.scene/scene-viewer.html?id=…&title=…`
and every request is intercepted: page/bundle from assets,
`/scene.spz` from the native cache file, `/scene-config.json` from
the stored `config_json`, anything else 403 + log. No host URL or
credential reaches the WebView. Bytes are downloaded NATIVELY first
(`data/scene/SceneFileStore.kt`, plan in `SceneViewerLogic.kt`,
extension `getSceneDirectUrl` parity): uDrop `/file/` link as-is
(never stale), TeraBox fresh dlink minted from stored path/fs_id
with the 1.0.63 session-refresh retry (stored dlink only as the
labelled last resort), Telegram via Bot API `getFile` by the
`sceneFiles` file id (20 MB cap named before the call). Progress is
named per step with real byte counts; failures name host + HTTP
status / mint reason / Telegram's description, with Retry — page
side parse/renderer failures cross the `AndroidSceneBridge` and get
the same loud treatment, never a black pane.

**Cache:** `cacheDir/scene_cache`, keyed by item id + stored link +
stored size (a re-upload never serves old bytes), validated before
use (≥1 KB, not HTML, size matches the stored spz size), 512 MB cap
with oldest-first eviction that never evicts the just-opened scene.
Settings → Clear cache clears it (AppCache). The core's IndexedDB
cache is disabled in the Android entry — one store, clearable,
instead of a second invisible copy inside the WebView. An
unparseable stored config opens with auto-fit framing and says so
on screen (extension policy, but named).

**Tests:** SceneViewerLogicTest +10 (per-host fetch plan, cache key
stability/change, HTML/tiny/size-mismatch validation, eviction,
config parse/unreadable), SceneViewerUrlTest +3 (URL carries id +
title only, no param smuggling, percent-encoding). Suite 662 @Test.
CI is the verifier; live proof is opening a scene on the phone —
orbit/pinch/pan, a second open loading from cache, and a TeraBox
scene opening after its stored dlink has expired.

## 1.0.74 — parity batch 6: vault management (2026-12-18)

**What:** gaps #24–#28 from `~/workspace/imgvault-parity-gaps.md`.

**#24 Create / change passcode.** Locked pane checks the config row:
none = create form (full password + confirm, ≥4 extension rule,
loud no-recovery warning); exists = unlock. Create mints via the
pinned `VaultCrypto.createVaultConfig`, writes the sentinel row
(web shape: mode/createdAt/updatedAt), reads back and unwraps
before calling it created; refuses over an existing config
(overwrite orphans every blob). Change (unlocked overflow) mirrors
the extension: verify current by passHash, RE-WRAP the same master
key (`rewrapMasterKey`) — items/blobs never re-encrypted — preserve
unknown config fields, read back + verify same master key, roll
the old config back on failed verify. Unlock now always reads the
DB config (stale local `vaultConfigJson` preference dropped) and a
wrong password says so instead of raw AEAD.

**#25 Vault blob host picker.** Catalog vault hosts (uDrop /
TeraBox / Telegram) multi-select in the queue sheet (vault toggle
on) and the detail move-to-vault dialog; pick stored on the queue
row (`vaultHostKeys`) before download. Pre-flight
(`data/vault/VaultManagement.kt`): unconfigured hosts grey naming
Settings, Telegram greys over the 20 MB Bot API read-back cap on
the ENCRYPTED size (IVG1 overhead counted), last selected cannot
be deselected, picked-but-ineligible refuses before upload.
Runner legs are per-host with partial success first-class: ≥1 copy
saves, failed legs named (move dialog warning / queue log), zero
copies fails naming all. uDrop leg is real now
(`UDropUploader.uploadVideo` + `downloadUrlFor` read-back).

**Read-side copy resolution (the #27 blocker, fixed):**
`VaultRepository.resolveVaultBlobUrls` resolves PER COPY from
`encryptedBlobHosts` — TeraBox fileId is an fs_id → fresh dlink
minted (watch page never GETted as bytes), Telegram fileId →
getFile, uDrop fileId → signed URL. Legacy rows fall back to
top-level fields + stored vaultHost. `loadVaultBytes`, video
stream and download all ride it.

**#26 Vault search/sort/filter/select.** `ui/vault/VaultFilter.kt`:
search title/file/pageTitle/description/link/tags, kind chips +
Audio/3D, exact-tag scope (kept), gallery's 7 persisted sort
orders + menu, kind counts over the searched set. Select mode
(long-press or overflow): bulk Move out / Trash, every item tried,
failures counted + first reason named.

**#27 Full view.** Image detail decrypts the full blob on open
(`loadVaultBytes`, memory only), preview instant, pinch zoom +
double-tap + scale badge (gallery gesture core), failure keeps
preview + names reason. Audio streams decrypted like video. Link
items show decrypted title/URL + Open link. Scene items say
download/move-out for the viewer (scene vaulting still unbuilt
everywhere).

**#28 Download-to-device.** Detail download button: media
stream-decrypts straight into the MediaStore pending row
(`ItemDownloader.saveStream` + `downloadVaultPlaintext`), progress
+ saved name / loud failure, pending row deleted on failure —
decrypted bytes never sit in shared storage. Link items save a
`.url` file.

**Tests:** `VaultManagementTest` (9: passcode rules, wrong-current,
encrypted-size math, Telegram cap grey, unconfigured grey,
last-host rule, vault filter/sort/select). Suite 671 @Test.
CI is the verifier; live proof is creating/changing on a test
account, a uDrop-leg vault move reading back, bulk move-out, a
full-image zoom, and a decrypted download landing in
Downloads/ImgVault.

## 1.0.75 — parity batch 7: bulk + trash + grid (2026-12-18)

**What:** gaps #16, #17, #29, #30, #19, #18 from
`~/workspace/imgvault-parity-gaps.md`. Shared bulk accounting in
`data/bulk/BulkLogic.kt`: sequential, every item tried, partial
success counted, first failures named with reasons, warnings kept,
cancellation rethrown (never counted as an item failure).

**#16 Bulk download.** Gallery select → Download: preferred host
per kind first (`bulkDownloadTarget`, source named), TeraBox
dlinks minted fresh or the item fails with the mint reason (never
the dead stored link), link items save `.url`, scenes save the
`.spz` (texture/config are separate bundle parts, not silently
bundled). Vault select → Download: decrypted originals through
the 1.0.74 `saveStream` + `downloadVaultPlaintext` path, `.url`
for links, undecryptable items fail named. Progress dialog
(item n of m + bytes) and a counted summary both sides.

**#17 Bulk vault move.** Gallery select → Vault: the 1.0.74 host
picker over the whole selection (eligibility judged on the
largest item, said in the dialog), links vault as metadata,
scenes refuse named (no vault shape for the bundle), leg
warnings and per-item failures counted + named.

**#29 Trash search/filter/select.** Search pill + kind chips with
counts (`ui/trash/TrashFilter.kt`, gallery search/kind rules) +
Select mode (long-press too): bulk Restore / Delete forever,
host cleanup per item fail-closed (a failed host delete keeps
that row), every item tried, failures counted + named. Per-item
actions, Restore all and Empty trash unchanged.

**#30 Trash detail.** Tap a trashed row: preview + detail field
set read-only (host copies, source, file & dates, technical),
Restore / Delete forever pinned, and the extension's one
trashed-row edit — creation date (`updateTrashedCreationDate`,
SQL requires `deleted_at is not null`; provenance becomes
"Manual edit (Android)"). Vault-provenance items say fields stay
encrypted and refuse the date edit (it lives in the metadata).

**#19 Grid/list toggle.** One persisted `feedLayout` (grid
default, list) shared gallery + vault like density; segmented
toggle in both sort rows. List rows reuse the tile composables
as 112×96 thumbs + title/meta/tags; toggling keeps the place
(first-visible-item anchor across layouts).

**#18 Timeline scrollbar.** Date rail overlay in the shared
grid/list (`ui/grid/DateRail.kt` + pure `TimelineRail.kt`): drag
handle jumps by date with a date bubble, only under date sorts
(newest/oldest) and only when there are ≥2 date sections to
scrub. Sibling overlay consuming its own drags — pinch density
and pull-to-refresh are untouched; a drag starting on the rail
is a scrub (Google Photos shape). Index-proportional, not
height-proportional: the bubble names the exact section.

**Tests:** `BulkLogicTest` (6), `TimelineRailTest` (6),
`TrashFilterTest` (3), `ItemDownloadTest` +4 (bulk target),
`GridDensityTest` +1 (feed layout), `DetailEditTest` +1 (trashed
date SQL). Suite 692 @Test. CI is the verifier; live proof is a
bulk download landing in Downloads/ImgVault, a bulk vault move,
trash bulk restore/delete, a trash detail date edit, list mode
both feeds, and a rail scrub.

## 1.0.76 — batch 7 hardening (2026-12-18)

Audit follow-up on 1.0.75, same day: vault move-in now refuses an
HTML watch/download page or an empty body before encrypting (a
watch-only source can no longer vault an HTML page and blank the
plaintext row); the bulk vault picker confirm is gated on the
leg-selection error; trash selection is pruned when search/kind
changes and bulk actions act on visible rows only; the TeraBox
page-context refresh predicate covers dlink-only and
vault-copy-only TeraBox shapes; trash queries select
`exif_metadata` so trash-detail technical rows are truthful.
Suite 694 @Test.


## 1.0.77 — parity batch 8: intake expansion (2026-12-18)

**What:** gaps #5, #6, #7, #14, #9 from
`~/workspace/imgvault-parity-gaps.md`.

**#5 In-app file picker / batch add.** Gallery + Queue overflow
"Add files" → system multi-document picker (`*/*`). Files copy
into queue storage at once under one `batchId`
(`UploadQueue.enqueuePickedFiles`); a scene bundle inside the
selection (one `.spz` + ≤1 texture `.webp` + ≤1 config `.json`,
`classifySceneBundleSelection` — ambiguous selections never
guessed) queues as one scene row, the rest file by file. The
sheet pick applies to the whole batch; mixed kinds show per-host
eligible counts ("Image · 2 of 5 files", `destinationsForBatch`),
a host selectable when it can take ≥1 file, greyed with reasons
when it can take none. Sheet title names the first file only;
the rest keep their own titles. Unreadable picks are counted and
toasted, never silent.

**#6 Paste-URL intake.** Gallery + Queue "Paste URL" dialog →
the same link row a share makes (`enqueuePastedUrl` →
`queueTextItem`, link-dup check at intake, source "Paste URL").
Pick-before-download and dismiss-downloads-nothing unchanged;
save-as-link still offered in the sheet.

**#7 Multi-host upload.** The sheet's hosts are checkboxes now.
One queue row carries every picked host (`destinations`;
`effectiveDestinations` reads the legacy single `destination` on
old rows). The worker partitions legs by kind + cap
(`partitionDestinationsForKind` — ineligible legs are named
missing, never sent), uploads leg by leg through the shared
`HostUploadLegs.kt` (`uploadHostCopy` / `uploadSceneHostCopy`),
and inserts ONCE with every landed copy. Partial success is
success: DONE row carries the warning naming landed + missing
legs (`MultiHostUpload.kt` accounting); zero landed legs fails
loudly naming all. `extra_metadata` is built as a real JSON
object (`buildUploadedExtra`) — the old hand-built string
repeated the `imageHosts`/`videoHosts` keys per host, which a
JSON reader collapses to the last copy; now every copy nests
with its file/message/delete ids, scene hosts all land in
`sceneFiles` (single spz/texture columns keep the first copy).
Vault mode is unchanged (its own blob-host picker).

**#14 Missing-host retry from detail.** Missing capable Host
copies rows get Retry when eligible — kind, credentials, cap
and a surviving source are judged pure
(`MissingHostRetry.kt` `missingHostRetryPlan`); ineligible rows
name the reason instead of a fake button. Scenes gained their
host-copy card (uDrop/TeraBox/Telegram from `sceneFiles`). The
runner acquires source bytes with validation (fresh TeraBox
dlink mint, Telegram `getFile` inside its cap, uDrop signed
URL, direct/source links; HTML watch pages and empty bodies
refused, scene parts size-checked, an unrecoverable scene
texture refuses rather than uploading a degraded bundle),
uploads through the same legs as the queue, and merges the copy
onto the existing row in place (`GalleryRepository.updateHostCopy`
+ `mergeHostCopyExtra`, original `source` preserved). Progress
and failure are named per host on the detail screen; the row
flips Missing → Stored in place.

**#9 Suno resolve.** `data/upload/SunoApi.kt`, a port of
`nextgen-extension/src/utils/sunoApi.js`. yt-dlp still runs
first; only its Suno-unsupported failure enters the labelled
`[suno-resolve]` 2nd method: clip lookup → usable `video_url`
MP4 → official download endpoint (session token from the
`__session` cookie when present, polled 5×1500 ms) → the
`[suno-encrypted]` 3rd method (playback-license unwrap:
SHA-256(material) AES-GCM, AAD = song id; AES-CTR stream decrypt
to `.m4a`, `ftyp` verified early, partial file deleted on
failure, no cookies to the media CDN). Plain `audio_url` is
never a target — it only appears in the loud failure
enumeration. Song-id extraction covers all four extension
patterns. Provenance stays the original Suno page URL.

**Tests:** `MultiHostUploadTest` (5), `BatchIntakeTest` (6:
batch eligibility counts, scene subset/ambiguity, queue JSON
round-trip + legacy row), `MissingHostRetryTest` (10),
`HostCopyExtraTest` (4), `SunoApiTest` (13: id patterns, tier
priority/polling/fall-through, failure enumeration, crypto
fixture incl. counter carry + wrong material/AAD + non-ftyp),
`DetailFieldsTest` +1 (scene host copies) and Missing-row
expectations updated to the named retry reasons. Suite 733
@Test. CI is the verifier; live proof is a mixed picker batch
landing on two hosts, a pasted Suno link saving as audio, and
a detail Retry flipping a Missing row to Stored.

## 1.0.78 — parity batch 9: share links, logs, journal, backup, notifications, view/share-out (2026-12-18)

**What:** gaps #36, #40, #41, #39, #42, #44 from
`~/workspace/imgvault-parity-gaps.md`.

**#36 Public share links.** Android mints/lists/revokes the same
`public.share_links` rows web writes (32-hex token, item /
`collection:<id>:<filter>` / `filter:<filter>` keys, frozen
`image_data` snapshot, soft revoke, re-share refreshes the same
URL). No web session: Neon direct, owner = sole `public.users`
row, zero/multiple users refuse loudly instead of guessing.
Payload sanitization is stronger than web: delete URLs and host
file/message ids are stripped from both host maps and nested
extra, plus `ai` and encrypted fields — the public viewer returns
the whole JSON to anyone with the token. Audio/scene view-share
refuses loudly; web would silently widen an unknown filter to
`all`, Android must not publish the whole gallery by accident.
Entry points: detail Share link / Share album, collection card
Share album, gallery Share {view} / Share collection, Settings +
gallery Shared links (copy/share/open/revoke, optimistic revoke
with restore). Vault move-in revokes item links AND album/filter
snapshots containing the item (web only revokes the item row);
failure is a loud warning, the move stands.

**#40 Upload logs/history.** Durable DataStore history
(`UploadLog.kt`, 200 entries / 90 days): queue start, extraction
start/finish/failure, save-as-link, worker success/warning/
retry/failure/duplicate, journal recoveries — item, hosts,
result, reason, time. Messages are sanitized before storage
(URL queries and credential-shaped values stripped). Logs screen
from Queue overflow and Settings, loud empty state, clear
history with confirm.

**#41 Upload journal recovery sweep.** Queue rows carry
`runId` / `workRequestedAtMs` / `startedAtMs` / `heartbeatAtMs` /
`attemptCount` (old rows decode with defaults). Reconciler runs
on app start and queue open: a never-started row is untouched,
live WorkManager work is left alone, a stuck UPLOADING/started
QUEUED row with a surviving file requeues under a new run id,
a missing file fails by name, interrupted extraction fails with
the retry named. Worker progress is read-modify-write with
heartbeat; a stale run can never overwrite a newer run;
cancellation is no longer recorded as an upload failure.
Retryable worker failures return the row to QUEUED (not FAILED)
until retries exhaust.

**#39 Backup export.** Settings → Backup export writes the
extension export envelope (`backupVersion`, `source:
neon-android`, timestamps, `rootCollectionsAttempted`,
`collections`, `errors`, plus a named `excluded` list) for
`media_items` / `collections` / `share_links` to a user-picked
SAF file. Settings/accounts/sessions/users never export; share
tokens, vault envelopes, host delete URLs and host file/message
ids are stripped recursively. Result names item/collection/link
counts and size; a failed table read fails the whole export by
name, never a partial backup claimed complete. No import exists
anywhere, same as extension.

**#42 Completion/failure notifications.**
`POST_NOTIFICATIONS` is asked in context at the first upload /
save-as-link tap from the queue sheet, once; denial never nags
and uploads proceed either way. Terminal success (with warning
named) and failure (item/host/reason) notify on a separate
results channel; tap opens the saved item detail or the queue.
Retryable intermediate failures log but do not notify.

**#44 ACTION_VIEW + share-out.** VIEW receiver for
image/video/audio/model content+file URIs, plus `.spz`
octet-stream by path pattern; web links are never claimed. A
viewed file queues exactly like a share (copied in, destination
picked before upload). Detail Share file… downloads the original
into cache with downloader validation (fresh TeraBox dlink
minted first), exposes only `cache/share-out/` through
FileProvider, and opens the system sheet; link items and source
links share as text. Widgets/shortcuts not built — not trivial
enough to ride this batch, flagged.

**Tests:** `ShareLinkLogicTest` (11), `UploadLogJournalTest`
(11), `BackupExportTest` (4). Suite 762 @Test. CI is the
verifier; live proof is a phone-minted item/album/view link
opening logged-out, revoke returning the web 410 page, a
web-created link appearing in-app, logs filling after an upload,
a killed-upload recovery, a backup file with counts, a result
notification tap, and Open-with + Share file round-trips.

**FB image auto-upload fix (same release, user bug).** A Facebook
photo post yielded several images but only the first auto-started
after the sheet Upload tap: extras inherited the link row's empty
`batchId`, so the sheet began one row and images 2-5 waited for
manual taps. Multi-file extraction now mints a real batch id,
stamps first + extras, extras inherit the sheet pick, and the one
Upload tap starts the full extracted set (`extractedBatchRows`).
Extracted image kind-default destination is TeraBox like video
(was ImgBB); audio keeps uDrop. Pick-before-download unchanged —
"auto" means after the one tap everything uploads.

## 1.0.79 — backup export hardening (2026-12-18)

Audit follow-up on 1.0.78, same day: the backup query now
excludes system rows in SQL (`left(id, 11) <> '__imgvault_'` and
`systemType <> 'secretVaultConfig'` — note the older
`left(id, 9)` filters elsewhere never match the 11-char prefix),
the pure export builder drops system rows again, and the
recursive scrub also removes `wrappedMasterKey`, `salt`,
`kdfSalt`, `kdfIterations`, `vaultVersion`. The vault-config row
(wrapped key + salts + pass hash = offline passcode brute-force
material) can no longer ride in a backup file. Suite 763 @Test.

## 1.0.80 — Resolve / host integrity (2026-12-18)

Parity #15, the extension's Resolve page on the phone. Settings →
Resolve (also Queue overflow → Resolve host copies). One tab per
host (TeraBox, Telegram, Filemoon, uDrop, Pixvid, ImgBB) instead
of the extension's Images/Videos/3D split; buckets Found /
Broken / Missing / Orphan / Unverified / Unsupported / Dismissed
with named reasons, search, check-all, resolve-all broken+missing
sequentially with failures counted, never hidden.

**Listing completeness is the safety rule.** Every check loads
fresh rows first (gallery + vault-hidden + trash, system rows
excluded with the correct 11-char prefix) and a listing failure
throws with no counts — a partial listing would flip healthy
files to broken. A failed check clears that host's stale result.
uDrop lists recursively per folder (trash/deleted dropped),
Filemoon paginates `/file/list` by `results_total` and keeps
going past an exact multiple of 100 when the total is absent
(the extension truncates there), TeraBox lists every folder
paginated and throws on any errno/non-list answer.

**Orphan protection is wider than the extension's.** Trash,
vault-blob (`encryptedBlobHosts`), scene-part and multi-link
(`<host>Links`) references all protect a host file from the
orphan list — the extension never loads trash, so its Resolve
puts delete buttons on trashed items' live files. TeraBox
orphans are root-folder only (non-root files belong to another
tool, excluded count shown) and duplicate-aware: stored fs_id is
authoritative, a same-name different-fs_id file is an orphan, a
name-only claim is a reference. Scene orphans group model +
texture mates; a standalone texture stays separate.

**Unlistable means unknown, never zero.** ImgBB/Pixvid have no
account-listing API in app or extension: stored URLs are probed
live (HEAD, one-byte GET when HEAD is refused; 404/410 broken,
403/429/5xx/HTML-challenge unverified) and the orphan note says
UNKNOWN. A private (numeric) Telegram channel cannot be
enumerated: orphans unknown, stored copies verified by Bot API
`getFile` where a file id exists, message-only copies unverified,
the over-20 MB getFile gate unverified (never broken). A public
channel walks `t.me/s/<channel>` media posts; a ref absent from
the listing is broken only when its post page also lacks it, and
a probe outage is unverified, not gone.

**Actions.** Broken/missing re-upload reuses the missing-host
retry machinery; broken rows plan from the item with the dead
destination blanked (`withoutHostCopy`) so the dead copy is
never its own source, and the landed copy overwrites the dead
reference (stale `<host>Links` dropped in the same merge).
Remove-dead-reference clears columns + nested entry + aliases +
multi-links + sceneFiles entry, never vault-blob refs, and says
the host file itself is not deleted. Orphan link ranks pending
reservations and name/title/slug/size matches first, search
picker, explicit pick + confirm, already-stored overwrite
warned, pending flags cleared in the same write; a Telegram
orphan knows only its message id, so the copy records the post
page with no file id and read-back stays unavailable until a
re-upload. Orphan delete re-reads fresh rows and re-proves the
file unreferenced before the host call (fail-closed), group
partial failures named exactly, TeraBox deletes by exact listed
root path into the recycle bin only. Filemoon unsupported
(duration rejection) dismiss/undismiss re-reads the fresh row
and never deletes the flag key.

**#13 Telegram MTProto — not built this batch, decision owed.**
TDLib has no official Android AAR: official route is building
the native library from `tdlib/td` source (CMake + NDK +
OpenSSL, JNI bindings) in CI, or trusting a community prebuilt
AAR (e.g. `io.github.tdlib-android:core`, ~38.9 MB for four
ABIs, Boost-1.0) with the user's Telegram session — that trust
call is the user's, not an agent default. Either way it needs
his own `api_id`/`api_hash` from my.telegram.org entered in
Settings (zero-secrets) and a phone + code login that is his
tap; Bot API stays default until MTProto is logged in and every
MTProto leg would be labelled. Legs that benefit: vault blobs
over 20 MB, large video/document upload+download to 2 GB,
Resolve gate verification, private-channel enumeration. Until
then Bot API caps stand and Resolve says so per copy.

**Tests:** `ResolveLogicTest` (14), `ResolveParsersTest` (8),
broken-copy plan in `MissingHostRetryTest` (+1). Suite 786
@Test. CI is the verifier; live proof owed on phone: each host
check against the real accounts, one broken re-upload, one
orphan link, one orphan delete, Filemoon dismiss round-trip.

## 1.0.81 — reel poster bug + queue link display (2026-12-18)

**Root cause.** An Instagram reel shared to the app landed as
"Instagram.webp" (image kind, uploaded to TeraBox). Extraction
order was yt-dlp → 2nd-method fallbacks → photo-post image
fallback, with no notion that a `/reel/` URL promises a video.
When yt-dlp failed on the reel (IG login wall / stale synced
cookies), the image fallback downloaded the og:image poster and
inserted it as an image — silent degradation, exactly the banned
class. `isRestrictedFailure` also missed Instagram's login-wall
shapes ("Login required", "empty media response", "requested
content is not available"), so the cookie-sync-refresh retry
never ran for IG.

**Fix.** `urlExpectsVideo(url)` classifies video-only surfaces
(IG `/reel/` `/reels/` `/tv/`, FB reel/watch/videos + fb.watch,
YouTube watch/shorts/live + youtu.be, TikTok `/video/`).
Ambiguous post URLs (IG `/p/`, FB `/share/p/`) keep the image
fallback — they can be photo posts. For a video-expectation URL
whose yt-dlp run failed: labelled `[rendered-video-resolve]`
2nd method (rendered page, seeded cookies, direct video URL
only — `isDirectVideoUrl` rejects poster extensions), else a
loud FAILED row via `videoLinkFailureMessage`: cause named,
"poster image was NOT saved instead", cookie hint per host
(IG: login cookies may have expired, push fresh sync, Retry).
Image fallback never runs for these URLs.

**Queue header + shared link.** Header subtitle counted every
row as "waiting" ("18 items waiting" over 18 uploaded rows);
`queueHeaderSubtitle` counts waiting/active/failed separately,
all-done reads "All uploaded". Each queue row now shows the
shared link (middle-truncated, tap copies full URL) from the
row's stored `sourceText` — existing rows included; direct file
shares store no link and show nothing. File+text shares
previously dropped the text; `enqueueStream` now persists it as
`sourceText`.

**Tests:** `LinkMediaExtractorTest` +7 (classification, poster
rejection, IG restricted shapes, failure message),
`QueueHeaderTest` 6 (counts, shared-link mapping, truncate).

## 1.0.82 — detail image cut + thumbnail-grade source (2026-12-18)

**Verdict: both layers.** (1) UI: the detail media card clamped
aspect to 0.65..1.8 AND the "Showing from X" fallback note lived
INSIDE the aspect box, stealing height — a square image rendered
in a landscape strip with purple side bars and read as cut. The
card now uses `detailMediaAspectRatio` (original aspect, clamp
0.5..2.0, pane Fits never Crops) and the note sits below the
card. (2) Source: the stored file really was 366x366 / 6.6 KB —
IG og:image is a square-cropped thumbnail and meta images always
won over rendered content images; the 1x1 scrape WebView also
picked the smallest srcset candidate. Fixes: scrape collects the
largest srcset candidate; a single small-token meta image loses
to a clearly larger rendered content image; `extractImageUrlsFromHtml`
upgrades a meta thumb to the largest same-stem variant the page
JSON carries; downloads try the uncropped CDN variant first
(`[full-size-variant]`, stp size/crop tokens off, IG/FB CDNs
only) and fall back to the original URL loudly when a signed URL
refuses the rewrite. The existing 366px item is left alone —
re-share / missing-host retry is the manual route to a full copy.

**Tests:** `LinkMediaExtractorTest` +4 (size token, variant
rewrite, meta-vs-content, html variant), `JustifiedLayoutTest`
detail aspect assertions.

## 1.0.83 — OTA install prompt opens by itself (2026-12-19)

**His order:** after the update download finished, a button tap stood
between him and the system install dialog — remove it. `download()` now
commits the PackageInstaller session automatically the moment the APK is
hash-verified (`beginInstall(automatic = true)`), so the confirmation
prompt appears on its own. The system user action is still REQUIRED —
only the in-app tap before it is gone. Resting states: install
permission missing on the automatic path rests on `ReadyToInstall` with
the reason as a notice (auto-opening system Settings unasked would be
worse; his own Install tap opens that page, as before); dismissing the
prompt (`STATUS_FAILURE_ABORTED`) returns to `ReadyToInstall` with the
Install button and a notice — never an auto-relaunch loop, never a
dead-end failure for a deliberate dismissal. Real failures keep the
verified APK in `Failed(manifest, apk)` so Install retries without
re-downloading. Verdict rules are pure (`stateAfterInstallResult`) and
pinned in `InstallResultTest` +5. One UpdateScreen serves both entry
points (launch check + Settings), so both get the behavior. Note the
usual OTA truth: the OLD build runs the update, so 1.0.82 → 1.0.83
still needs the tap; auto-prompt starts with the update after that.

## 1.0.84 — Google Photos detail + real host icons + Resolve button (2026-12-19)

**Decompile first (his order):** Google Photos 8.4.0 APK fetched via
apkeep/APKPure, resources decompiled with jadx (JDK 21 + jadx 1.5.2 in
`~/workspace/decompile`). Evidence: `photo_pager_fragment.xml` =
CoordinatorLayout, full-screen pager, 96dp top gradient
(`top_gradient_height`) under a transparent TouchPassThroughToolbar
with centred date/location header, bottom `photo_bar_container`
(Compose photo bar), centre-edge prev/next stubs at 16dp margins,
`details_container` + 132dp shadow scrim; `details_fragment.xml` =
VerticalParentRecyclerView (orthogonal scroll arbitration vs the
horizontal pager) on `photos_mediadetails_background` (surface colour,
16dp rounded top corners); mediadetails rows are 16dp-padded,
48dp section headers. Photo bar + date header are ComposeViews.

**Replicated in Compose, brand purple kept:** gallery + vault detail
media fills the viewport first (Fit on BackgroundDeep, never Crop);
the info sheet (16dp rounded top) sits below in the SAME scroll, so
scrolling pushes the media up — his clarification, not a sheet-over.
Chrome floats: header over a 96dp gradient, bottom icon+label action
bar (Share/Edit/Vault/Info/Trash; vault Download/Restore/Info/Trash)
over a bottom gradient, position pill above it, prev/next as
centre-edge circles. Tap image toggles chrome; pinch always zooms,
pan only while zoomed (`transformable(canPan = scale > 1)`) so a
drag at scale 1 scrolls to the details. Info scrolls one viewport.
Nothing from the old detail was dropped; overflow menu unchanged.
Vault restore/delete dialogs now stay open until success so their
error text can actually be seen (was closed before the VM ran —
silent failures).

**Real host icons:** letter tiles replaced with the hosts' real
marks fetched from their own sites, bundled `drawable-nodpi/host_*.png`
(TeraBox 256, Telegram 180, Filemoon/byse 256, uDrop 180, ImgBB 300),
wired through the single `HostTile` (detail, destination sheet,
resolve) + Settings host rows; greyed = desaturated + dimmed.
Pixvid has NO brand icon to bundle — its site ships only the stock
Chevereto placeholder — so it keeps the letter tile, named in code.

**Resolve button:** missing-host retry plumbing shipped in 1.0.77
but `HostCopyRowView` never rendered the button — a Missing row said
"Retry uploads from X" with nothing to tap. Now every missing row
shows Resolve (disabled with the reason named when ineligible,
spinner while resolving).

**3D scene telegram-local path (same release):** extension/web rows
store `spz_url` as the platform-local `/telegram-media/<fileId>?mt=`
path (served same-origin by the web route / extension SW). The app
GETted it raw when `sceneFiles.host` named another first copy
(uDrop/TeraBox branch took spzUrl as a DirectUrl) — OkHttp scheme
error on the phone. Now: telegram-local spz_url always resolves its
file id (from the path itself, port of `telegramFileIdFromLocalUrl`)
through Bot API getFile (20 MB cap named); only absolute http(s)
links are ever DirectUrl; a host with nothing fetchable falls
through to another landed sceneFiles copy; Missing reasons and the
download guard name the host/shape in plain words, never the raw
OkHttp exception. uDrop/TeraBox relative shapes audited — same guard.

## 1.0.85 — pixvid host icon (2026-12-21)

**His call:** pixvid has no brand mark of its own — its site ships
the stock Chevereto "ch" tile as favicon/logo — and he said keep
what they themselves use. Bundled `drawable-nodpi/host_pixvid.png`
(256x256 RGBA, the blue "ch" tile; pixvid.org bot-walls direct
fetches with 429, so the bytes came from Google's favicon cache of
pixvid.org — same stock mark, verified visually), wired as the one
`"pixvid"` line in `HostTile`'s icon `when`, so detail, destination
sheet/queue, resolve and Settings host rows all show it. The pink
"P" letter-tile special case is gone; letter tile remains only for
a host with no bundled icon.

## 1.0.86 — trash delete unblocked: settings pull + partial empty (2026-12-21)

**Root cause:** his Trash (13 items) could not empty — "Telegram post
delete needs the bot token and channel in Settings (missing
telegramBotToken)". The token IS in sync scope both sides
(extension `saveUserSettingsNeon` writes `telegram_bot_token` to
`public.settings`; Android `SettingsSync` reads it), but settings
sync is explicit-only ("Sync now" tap) and the phone had never
pulled it. Worse, `GalleryRepository.emptyTrash` aborted the whole
batch on the first blocked item, so one Telegram row trapped all 13.

**Fix:** (1) Labelled 2nd method `[settings-pull]` —
`SettingsSync.pullMissing()` fills ONLY locally-blank fields from
the cloud row (pure `fillEmptySnapshot`, never overwrites a set
field, never pushes, explicit-sync baseline untouched);
`HostDeleter.deleteTelegramPost` calls it (at most once a minute)
when token/channel are missing, then re-reads. Still missing after
the pull = loud error naming the exact fix (Settings → Cloud sync
→ Sync now, or paste in Settings → Telegram; the fields already
exist there). (2) Empty trash is partial progress via `runBulk`
(like bulk delete-selected already was): every item tried,
fail-closed per item, notice counts + names failures and says
blocked items stay in trash; progress line wired. Tests:
`fillEmptySnapshot` x2 in SettingsSyncTest; batch partial already
pinned by BulkLogicTest.

## 1.0.87 — queue stuck row: worker start hardening (2026-12-21)

**Report:** queue top row "Video by morganpietro.art … Waiting ·
12.9 MB", header "1 waiting · 1 failed". He HAD picked the
destination in the modal — the pick was not missing. Trace: modal
confirm → `startBatchUpload` → `UploadQueue.startUpload` writes the
row QUEUED + `workRequestedAtMs` and enqueues unique WorkManager
work; only the worker flips it to UPLOADING. Two strand paths:
(1) `UploadWorker.doWork` called `setForeground` BEFORE the
UPLOADING write and outside the try — a refused foreground
promotion (MIUI FGS limits) threw out of doWork, WorkManager
retried with backoff, row sat QUEUED "Waiting" while its work
looked ACTIVE; (2) the journal sweep left QUEUED+ACTIVE rows alone
forever, so ENQUEUED-forever was never recovered. The status line
also said bare "Waiting" for both unpicked and picked rows.

**Fix:** worker writes UPLOADING first; foreground promotion is
`runCatching` + loud log, upload continues without it. Journal:
QUEUED started row whose worker never began
(`startedAtMs < workRequestedAtMs`) past the 15-min stale window
requeues even when work looks ACTIVE. Row UX: status names the
wait ("Waiting for destination — tap to choose" vs "Upload queued
to X — starting…" vs "has not started yet — tap Start now") and a
visible proceed button (Choose destination / Start now re-enqueues
with the stored pick). Failed rows already named their reason on
the row — pinned by test. Tests: journal x2, queue status x2.

## 1.0.88 — single instance: recents showed four ImgVaults (2026-12-21)

**Report:** recents held 4 separate ImgVault tasks (gallery at
different counts/scrolls, queue). **Root cause per entry point:**
MainActivity was `singleTop`, which only dedups when the activity
is already on top of its task — shares from other apps arrive with
NEW_TASK / document flags and each spawned a fresh task+instance.
Notification PendingIntents already carried CLEAR_TOP|SINGLE_TOP
but no NEW_TASK; the OTA installer return and launcher are plain
MAIN intents; no widget/shortcuts/aliases exist, no taskAffinity
splits anywhere.

**Fix:** `launchMode="singleTask"` +
`documentLaunchMode="intoExisting"` on MainActivity — every entry
point (launcher, SEND/SEND_MULTIPLE share, ACTION_VIEW file,
notification tap, installer return) routes into the one instance
via `onNewIntent`, which already processed shares (queue + modal)
and notification routes; NavHost state survives since it is the
same activity. Notification intent flags now explicit
NEW_TASK|CLEAR_TOP|SINGLE_TOP. Pure `incomingIntentKind(action,
hasOpenRoute)` extracted from `handleIncomingIntent` so the
share-while-open routing is pinned by `IncomingIntentKindTest` x4
(notification extra wins, share/view processed, launcher plain).
Existing duplicate tasks on the phone clear themselves once the
updated build is the one launched; swiping the stale cards away
once is cosmetic, not required.

## 1.0.89 — vault count hidden while locked (2026-12-23)

**Report:** lock screen showed "192 items · encrypted on this
device" before password entry — he called it a security issue:
the count itself must not show while locked. **Fix:** locked
subtitle is the generic `VAULT_LOCKED_SUBTITLE` ("Encrypted on
this device", pinned digit-free by `VaultLockedSubtitleTest`);
the whole count plumbing is gone (screen param, ViewModel
`itemCount`/`refreshCount`, repository `countVaultItems` +
`COUNT_SQL`) so nothing pre-unlock even reads the count. Count
stays in the unlocked header (`"${items.size} items · encrypted"`).
**Sweep:** no vault tab badge exists, Settings has no vault count
row, resolve counts gallery hosts only, notifications are
upload-only — lock screen was the only leak.

## 1.0.90 — daisyUI themes: all 35, brand stays default (2026-12-23)

**Order:** "Daisy UI support add করো, যতগুলা theme আছে সবগুলা add
করবা।" **Source:** daisyUI 5.8.3 npm package `theme/<name>.css`
(daisyui.com/docs/themes lists 35 built-in themes), fetched
2026-12-23; every `--color-*` oklch value converted to sRGB offline
(OKLab matrices) into `ui/theme/DaisyThemes.kt` — colours only,
radius/depth/noise not ported. 14 dark / 21 light per each file's
own `color-scheme`.

**How it recolors everything:** screens read `BrandColors` tokens;
the tokens are now getters over `ThemeState.palette` (Compose
snapshot state), so swapping the palette recomposes every surface
that read a token, and the Material `ColorScheme` derives from the
same palette (`colorSchemeFor`). The brand palette is byte-identical
to the pre-theme app and stays the default ("ImgVault" in the
picker, stored id `imgvault`). daisyUI roles map: base-100/200/300
→ background/surface/surfaceVariant, base-content → onBackground
(muted/faint are blends toward base-100 — daisyUI has no muted
role), primary → accent + selected chip, accent → dot, error/
success/warning/info carry over with their -content partners.

**Picker + persistence:** Settings → Appearance (App section) —
brand first, then the 35 in daisyUI order, each card previews its
own palette, tap applies instantly app-wide (this page included)
and persists in DataStore `themeId` (`AppSettings.themeId`, applied
by the MainActivity settings collector on launch). Unknown stored
ids normalize to brand. Status/nav bar icon appearance follows
`palette.isDark`.

**Hardcoded-colour sweep:** semantic literals (error/success/
warning ambers and reds, violet buttons, lavender text tints,
low-alpha white glass on chrome surfaces) now read tokens;
`StatusOk/Bad/Warn` are getters, not load-time vals. Deliberately
NOT themed: scrims/badges/text drawn ON media (white-on-dark stays,
Google Photos style) and host brand tiles. Tests:
`DaisyThemesTest` x4 (35 count + order + dark split, oklch spot
checks, brand default identity, role mapping).

## 1.0.91 — background seam gone (2026-12-23)

**Report:** same lock-screen screenshot — top bright purple,
bottom dark, visible horizontal seam mid-screen. **Cause:** the
header glow was a 300dp box holding a 620px radial gradient;
at the box's bottom edge the glow still had alpha (~0.09), so it
clipped to zero in one step. Three copies existed:
`BrandPageBackground` (vault/queue/detail/trash/collections/
resolve/logs/shared-links) plus gallery's and settings' own.
**Fix:** one `Modifier.brandHeaderGlow()` in PageChrome —
`drawBehind` over the full page, radial centered on the top
edge, radius 0.95x width, alpha reaches zero well before the
bottom; gallery/settings copies deleted in favor of it; base
vertical gradient gets explicit stops (0 / 0.45 / 1).
**Publish race note:** 1.0.89's CI built + released fine but its
manifest push was rejected (daisyui-themes commit landed
mid-run); the vault-count fix rode 1.0.90's manifest instead.

## 1.0.92 — stale OTA manifest (2026-12-23)

**Report:** phone on 1.0.88, App update said "latest" 5-6 checks
while origin manifest named 1.0.91 (92). **Cause:** live
`GET /api/app-release` served the bundled 1.0.88 copy
(`Cache-Control: no-store`, Age 0 — not a cache): Vercel created
NO deployment for the Dec 23 pushes (last deployment Dec 21
13:10 UTC for 13d59ea; Dec 23 commits had zero statuses), so the
deploy-time-bundled `android-release.json` stayed stale.
**Fix:** web route reads the manifest live from GitHub raw
(never backwards vs bundled; bundled is the labelled fallback,
`X-Manifest-Source` names the answer), so a missed deploy can
no longer strand the updater. App: manifest fetch sends
`Cache-Control: no-cache`; UpToDate carries server version +
checked-at and the screen says both, instead of dressing the
installed version up as "the newest published build".
**1.0.93 follow-up:** the push carrying the route fix also got
no Vercel deployment (zero deployments for every Dec 23 push,
last Dec 21), so the app itself now asks both the web manifest
and the GitHub-raw manifest (`[github-raw-manifest]`, labelled
2nd source) and takes the newer — OTA no longer depends on a
web deploy landing. One manual install of 1.0.93 (or one Vercel
redeploy) unstrands a phone still on the stale web copy.

## 1.0.94 — queue failed rows recover (2026-12-23)

**Report:** Queue 3 failed — FB video "No host copy landed —
TeraBox: TeraBox precreate failed (…" (errno truncated on the
2-line row) and Instagram.png "The queued file is missing — it
may have been cleared. Re-share it."
**Causes:** (1) precreate/create had no recovery: a token-shaped
rejection (errno -6 / 4000023, page context stale mid-batch) or
a transient no-answer failed the leg at once, and the worker's
retryable list did not cover precreate shapes, so the row went
straight to FAILED. (2) queued payloads already live in
`filesDir/upload-queue/<id>/` and Settings Clear cache
(`AppCache`: image_cache/thumbs/scene_cache only) never touches
them — the file was purged outside the app (OS/storage
cleaner), and Retry re-ran the same missing file forever even
though the row carries the shared link + picked destinations.
**Fix:** `teraBoxWriteRetry` classifies write-op answers —
token-shaped renews the page context once
(`[terabox-token-refresh]`, forced WebView refresh bypassing
the staleness gate, plain-HTTP jsToken re-scrape as its second
leg) and retries the leg; transient retries with backoff
(2 tries); permanent errnos fail loudly at once. Worker
retryable list covers precreate/no-answer/locateupload
(bounded by runAttemptCount). Missing payload + shared link:
worker re-downloads via the extractor (`[re-download]`,
upload-log INFO), extras become started rows with the same
picks; no link fails naming that. The upload sheet shows the
full FAILED error (row still truncates). Pinned by
`QueueFailureRecoveryTest`.

## 1.0.95 — upload stall watchdog + honest progress (2026-12-24)

**Report:** Queue "1 uploading · 4 failed", row stuck "Uploading to
TeraBox · 0% · 0 B / 1.9 MB" for a long time, notification
indeterminate; two FB rows still "TeraBox precreate failed".
**Causes:** progress fired only after a whole 4 MB chunk, so any
file under 4 MB showed 0% for its entire upload; the shared HTTP
client's 120s read timeout let a hung superfile2 sit silent across
3 chunk attempts (minutes at 0%); no phase was shown, so precreate /
locateupload / chunk / create were indistinguishable. Precreate:
1.0.94 refresh-retry existed, but the extension also retries the op
on www.terabox.com before declaring the 4000023 verification wall —
Android never did, and the final error was a bare errno.
**Fix:** counting request body feeds real intra-chunk bytes (500ms
pump); stall watchdog cancels the in-flight call after 60s with no
byte/phase movement and fails naming "stalled at X% — no progress
for 60s during <phase>" (worker-retryable, bounded); upload-path
client connect 20s / write 30s / read 60s, API calls hard-capped
45s; phase ("Preparing…", "Refreshing TeraBox session", "Uploading
chunk 1/2…", "Finalizing…") on the queue row + notification,
notification determinate always; QUEUED-with-error rows read
"Retrying — last attempt: …". Write ops: refresh → dm retry → www
base retry (`[terabox-www-base]`, extension parity); surviving
4000023 names the CAPTCHA fix, -6 names re-login, and neither
worker-retries. One upload at a time per uploader (mutex) so
watchdog state cannot cross-cancel parallel queue items. Pinned by
QueueFailureRecoveryTest (watchdog, write-error wording, retry
classification).

## 1.0.96 — TeraBox name sanitizer port (2026-12-24)

**Report:** Queue 6 failed, ALL Facebook share videos "TeraBox
precreate failed", Instagram uploads to TeraBox succeeding in the
same queue.
**Cause:** filename, not rate/type. FB yt-dlp names are long
titles + emoji + fullwidth ｜ + brackets + .mkv (136 chars for the
screenshot row); IG names are short ("Video by x [id].mp4").
TeraBox rejects emoji/fullwidth/overly long names at precreate
with errno -7 — the extension already knew this
(`sanitizeTeraBoxFileName` in `uploaders.js`, caps at 120), but
Android's inline sanitizer only replaced non-ASCII with "_" and
never capped length.
**Fix:** ported the extension sanitizer as
`sanitizeTeraBoxFileName` in `TeraBoxUploader.kt` — emoji/variation
selectors dropped, fullwidth mapped, forbidden chars to "_",
whitespace/underscore runs collapsed, length capped at 120 keeping
the extension (.mkv stays .mkv). Only the remote write name
changes; gallery title + local file untouched. Sanitized renames
are logged. Surviving errno -7 is named in `teraBoxWriteError`;
the upload sheet already shows the full FAILED error (1.0.94).
Pinned by `TeraBoxFileNameTest`.

## 1.0.97 — calm inline update loading (2026-12-24)

**Report:** App update check showed a giant 220dp wavy ring covering
the screen; user disliked it. **Fix:** Checking is now a disabled
button with an 18dp spinner + "Checking…" and a status line;
Downloading/Installing are a card with a 20dp spinner, thin linear
bar, percent + MB, caption; Installed is an inline check row. No
full-screen overlay anywhere. The wavy ring, pulsing install badge,
their math + test, and the graphics-shapes dependency are deleted.
Sweep: every other screen's CircularProgressIndicator is default
40dp or smaller (16–20dp inline) — no other giant overlay exists.

## 1.0.98 — wrong image from a Facebook share link (2027-01-01)

**Report:** sharing a Facebook photo post link downloaded and
uploaded a different, wrong image instead of the post's photo.
**Cause:** the 1.0.82 full-size rule let a single small meta image
(og:image under 720px) lose to the largest rendered content image
with NO identity check. A rendered Facebook post page carries
suggested/related posts below the post; when one of those images
rendered larger (srcset width), it replaced the post's own
og:image. Same class: no-meta scrapes took the largest content
image on the page, and the plain-fetch fallback took the first
meaningful `<img>` in raw Facebook HTML.
**Fix:** the meta image is the anchor. A content image may only
replace it when it is the same file (same stem) at a larger size —
the IG 366px-crop upgrade survives, a different photo never wins.
og:image + twitter:image variants of one photo collapse to the
largest instead of queueing twice. No meta on Facebook/Instagram:
the pick is the topmost large image wrapped in a photo-viewer
anchor (`/photo/…fbid=…`, `/photos/…`, scraped as `anchorHref` +
document-top); several distinct large images with no anchor are
ambiguous and extraction fails loudly naming it
(`renderedImageAmbiguity`) instead of uploading a guess. Plain
fetch takes no first-`<img>` on Facebook/Instagram (rendered page
is the method that can tell); generic sites keep largest/first
rules. A content-only first scrape read on those hosts waits one
more read so the post image/meta can land before accepting.
Pinned by LinkMediaExtractorTest wrong-image fixtures.
Extension parity note: the extension never replaces a meta image
with a bigger page image — `extractMetaImageFromHtml` /
`getLinkPreviewFromTab` take the first meta-chain match
(og:image:secure_url > og:image:url > og:image > twitter) and only
fall to the biggest content image when no meta exists; saving an
image there is element-anchored (right-click srcUrl / closest
`<img>`), and yt-dlp runs in the native host for video links. The
rendered scrape now collects meta in that same priority order.

## 1.0.99 — re-download rendered scrape never opened in the worker (2027-01-01)

**Report:** Dodo & Lulu FB image row FAILED "queued file is missing
and [re-download] failed: No video or image found ... (yt-dlp has
no extractor for this site yet)".
**Cause:** re-download already used the same extractor entry point
as a fresh share, but `scrapeRenderedPage` attached its invisible
WebView via `context as? Activity` — the UploadWorker only has the
application context, so the WebView stayed unattached and never
loaded (its own comment: MUST attach or it never loads). Plain
fetch finds no meta on the FB login shell, so the chain ended at
the misleading yt-dlp-only message. Payload audit: in-app deletes
are success-only (worker, after a host copy landed), user row
remove, and enqueue-failure cleanup; journal sweep and Settings
Clear cache never touch `filesDir/upload-queue` — the original
purge was outside the app, so re-download is the recovery and it
must actually work.
**Fix:** `ForegroundActivity` tracker (resumed Activity, weak ref,
registered in ImgVaultApp); scrape attaches to it when the caller
context is not an Activity, and names "app not in foreground, open
ImgVault and tap Retry" when none exists. Extraction failure now
names every method tried with its reason (`extractionFailureMessage`:
yt-dlp / plain fetch / rendered page) instead of blaming yt-dlp.
Worker ignores re-runs of DONE rows (payload dropped on success by
design, not "missing"). Image/video downloads write `.part` +
rename so a killed download never leaves a half payload. Pinned by
QueueFailureRecoveryTest (retention + method naming).

## 1.0.100 — download morph ring restored, checking ring stays gone (2027-01-01)

**Correction:** 1.0.97 deleted the morph wavy ring everywhere, but
the user only disliked the checking/scanning ring. The download
ring was good and is wanted. **Fix:** `BoloWavyProgress.kt`,
`BoloWavyRingMath.kt`, its test, and the graphics-shapes
dependency restored from before d772904; Downloading uses
`BoloWavyProgressRing` again (percent/MB readout inside the ring).
Checking stays the small inline button spinner + status line, no
ring, screen readable. Installing/Installed keep the calm card /
inline check row from 1.0.97 (pre-1.0.97 they never used the ring).
Do not delete the download ring again.

## 1.0.101 — uploaded to TeraBox but gallery never showed it (2027-01-01)

**Report:** retried the failed Dodo & Lulu FB image row, queue said
successfully uploaded to TeraBox, gallery refresh repeatedly never
showed the new image. Neon could not be read from the VM (laptop
asleep, conn string only there), so the row's exact state is
unverified; the defects below are code-proven and each produces
exactly this symptom.
**Causes:** (1) the gallery insert was `ON CONFLICT (id) DO NOTHING`
and the worker reported success without verifying the row landed
visible — if an earlier attempt of the same queue row had landed the
row (worker then died before DONE) or the row was trashed meanwhile,
the retry uploaded to the host and the gallery kept the stale /
trashed / buried row. The extension upserts
(`upsertMediaRowNeon`); Android had diverged. (2) The image duplicate
check never excluded the upload's own row (the video check always
did), so a retry after insert-landed duplicate-blocked on itself and
"Upload anyway" fell into (1). (3) Gallery syncs were unserialized:
a sync whose fetch predates a just-inserted row, applying after the
sync that added it, deletes the new row from the Room cache
(deleteIds = cached ids the stale fetch does not list). (4) The
[re-download] recovery updated the stored queue row but not the
worker's local item, so the insert carried stale name/mime/size.
(5) Worker success never synced the gallery cache; visibility waited
for a resume/pull sync.
**Fix:** insert upserts on conflict (extension parity): updates in
place, `deleted_at = null`, `internal_added_timestamp` bumped to now
(top of gallery), extra_metadata merged; a vaulted row is refused
and the upload fails loudly naming the vault instead of overwriting
it. `was_inserted` (xmax = 0) drives the collection count (fresh
rows only) and the queue result names an existing-row update
("Already in the gallery — existing item updated and moved to the
top"), never a silent merge. Image dup check excludes its own row.
Gallery syncs serialize on a mutex. The worker assigns the recovered
row locally and syncs the gallery cache after a successful upload
(sync failure named in the queue result, upload still succeeds — the
row is in Neon). Pinned by GalleryRepositoryTest (upsert shape),
DuplicateCheckerTest (own-row exclusion), MultiHostUploadTest
(landing note).

## 1.0.102 — video player controls overlap, tap hid one layer only (2027-01-01)

**Report:** vault video detail: prev/next arrows overlapped the
skip buttons, the time readout sat on the Download label, the
seekbar crowded the action bar, and one tap hid one layer while
the other stayed. Mockup approved first
(`imgvault-ui-mockup/video-player-controls.png`).
**Cause:** PlayerView's built-in controller (`useController =
true`) is a second chrome layer with its own tap/timer, separate
from the screens' `chromeVisible`; its centre row and bottom
readout were drawn over the app chrome.
**Fix:** built-in controller off in gallery + vault; shared
`ui/common/PlayerChrome.kt` transport (skip back 5 / play-pause /
skip 15 only, clear gaps) + seekbar row (current time left,
duration right) in the bottom column between counter pill and
action bar. ONE `chromeVisible` boolean drives top bar, edge
arrows, transport, counter, seekbar and action bar; tap toggles
all together, hidden is pure video. Prev/next arrows stay pinned
to the screen edges. Action bar is a solid translucent strip
with a top divider. Gallery source switcher gets bottom room so
it never slides under the stacked rows; web-page hosts keep
their in-page controls (custom transport only while a direct
player is bound). Image detail already had the single-boolean
chrome, no split defect there. Pinned by PlayerChromeTest (time
format, skip clamp, seek fraction).

## 1.0.103 — upload success means a visible row with the uploaded content (2027-01-01)

**Standing invariant (his order, generalized, no one-off):** an
upload may only report success when a VISIBLE gallery row exists
carrying the UPLOADED content identity — same sha256 (when known),
same file_size, `deleted_at` null, not vaulted, and at least one
landed host copy's identity stored on the row. Every host leg
lands through the single `GalleryRepository.insertUploadedItem`,
so the invariant holds for all hosts symmetrically.

**Defect:** a retry with different correct content under the same
queue id/filename merged into the earlier attempt's trashed
wrong-content row (the 1.0.101 upsert untrashed and overwrote it),
success was reported, and the gallery showed nothing recognisable.
Identity is content, not the queue id.

**Fix, insert path (`data/UploadLandingLogic.kt` pure half):** the
row under the requested id is read first (sha256 / file_size /
deleted_at / vault flag). Same hash, or either hash blank, keeps
the 1.0.101 upsert/untrash (`UPDATED_EXISTING`). A different
non-blank hash never touches the old row — a trashed wrong-content
row stays trashed — and lands under a deterministic
content-addressed id (`<id>-<sha256 first 12>`, full-hash id next
if that row also holds different content; a same-hash row there
upserts). The queue result names it: "Different content than the
earlier item — added as a new gallery item"
(`DIFFERENT_CONTENT_NEW_ITEM`). After the insert, whichever id
landed, the row is re-read and verified against the invariant
(host identity = TeraBox path/fsId, Telegram file/message id,
ImgBB/Pixvid/Filemoon/uDrop url/id, scene part ids — wherever the
host shape stored it, columns or extra_metadata). A mismatch
auto-repairs ONCE into a fresh content-addressed row
(`REPAIRED_NEW_ITEM`, named in the queue result) and re-verifies;
still bad throws `ImgVaultException` naming the mismatch, so the
queue FAILS instead of reporting a success the gallery cannot
show. The vault refusal stays loud as before and is never
repaired around. The collection count moves only on the final
verified fresh row. `insertUploadedItem` now returns
`InsertUploadedResult(outcome, finalId)`.

**Fix, Resolve orphan healing:** orphan entries gain "Add to
gallery" beside Link/Delete (never auto-delete). It re-proves the
file unreferenced from fresh rows (the delete's fail-closed gate,
now shared), plans the row from listing metadata
(`orphanGalleryPlan`: deterministic `android-orphan-<host>-<hash
of host+file id/path/message/url>`, title from filename,
kind/mime from extension, listed size; a Telegram orphan knows
only its message id and defaults kind image), carries the host
copy fields (TeraBox path/fsId + minted dlink, other hosts url/id
where the listing provides them, scene texture mates included),
and lands through the same verified insert. TeraBox scope stays
honest in the UI: orphans are root-folder only, non-root files
get no delete or Add to gallery button. A FOUND entry whose
listed host file size differs from the row's `file_size` now
carries a "size mismatch" reason (`sizeMismatchReason`) wherever
the listing has a size — the copy exists but is not the file the
row describes.

**Pinned by** `UploadLandingLogicTest` (hash differ/same/blank,
trashed wrong-content candidate choice, content-addressed and
repair ids, verification mismatches per host shape),
`ResolveLogicTest` (orphan plan id/metadata per kind, size
mismatch flag) and `MultiHostUploadTest` (both new landing
notes). Phone proof owed: re-share/retry the Dodo & Lulu image —
it must land as a new visible gallery item with the old wrong
row still trashed; and an orphan's Add to gallery must create a
visible row and clear the orphan on re-check.
**Trap (first CI run):** a local `fun add` inside `buildSet`
shadows the set's own `add` inside itself and recurses to
`StackOverflowError` — the identity collector is `addIdentity`.
872 tests ran, those 4 verification cases failed, fix-forward
same versionCode (104 was never published).

## 1.0.104 — DONE rows heal themselves, no retry/re-share (2027-01-01)

**Standing invariant, retroactive half:** the 1.0.103 rule
(success = a visible gallery row carrying the uploaded content)
is enforced on rows that ALREADY say DONE. A DONE row cannot be
retried — the payload dropped on success by design — so "retry /
re-share it" is not a fix for an existing successful-but-invisible
item (his correction, same day: the Dodo queue row already showed
successful). The app heals it itself.

**Audit:** a pre-1.0.104 DONE row retains title, fileName,
mimeType, sizeBytes, sourceText (shared link), destinations,
collection/tags, warning and heartbeatAtMs (when DONE was
written) — no sha256, no host result (path/fs_id/url), no gallery
row id, no thumbnail. From 1.0.104 the worker also stores
`landedGalleryId` + `landedSha256` on the DONE row, so future
rows verify exactly; older rows verify by queue-derived id +
size and heal by filename-variant + size.

**Sweep (`data/upload/DoneQueueHealSweep.kt`, pure half
`DoneQueueHealLogic.kt`):** runs on app launch (MainActivity) and
Queue open (QueueViewModel init), mutex-serialized, 60s throttle.
Every DONE row is judged against fresh rows (gallery + trash +
vault). Healthy = untouched. Timing is the intent signal: trashed
AFTER the DONE write (or vaulted) = the user disposing of a
landed item, settled, never resurrected; trashed BEFORE the DONE
write = the upload landed after the trash (trashed row is the
earlier wrong content), unhealthy. Missing row / size-or-hash
mismatch = unhealthy. Vault uploads and link-only rows skip.

**Heal:** one Resolve listing per needed listable host (TeraBox /
uDrop / Filemoon / Telegram), shared across rows. Orphan
candidates = picked destination + filename variant (exact or the
`(1)` rename copy, TeraBox-sanitized name counts) + listed size
equal to the queue size. Exactly one candidate: a visible row is
created from it under the queue row's title/filename/mime/source
link/collection/tags, deterministic id
`android-share-<queueId>-heal-<hash of host file>`, through the
1.0.103 verified insert (`ResolveRepository.addHostFileToGallery`);
the queue result names the heal ("Healed missing gallery item —
… Nothing was re-uploaded"). No orphan but the trashed-before-DONE
row references a TeraBox path: the upload overwrote that path, so
a second visible row heals from that exact file, trashed row
untouched. Idempotent: heal ids are deterministic and a healed
row verifies HEALTHY next sweep — repeats create no duplicates.

**Loud flip:** no candidate, ambiguous candidates (>1, none
picked automatically), or an unlistable host only (ImgBB/Pixvid —
named honestly) flips the row from false success to
needs-attention FAILED (`needsRepair`), error naming exactly what
is missing; the queue button becomes **Repair**, re-downloading
from the stored shared link through the worker's missing-payload
path (no link = error names re-share). A gallery-read or host
listing failure (offline, dead cookie) flips NOTHING — the sweep
retries next launch instead of manufacturing failures.

**Pinned by** `DoneQueueHealLogicTest` (trashed-before/after-DONE,
healthy no-op, healed-row idempotency, missing row, size
mismatch, vault skip, `(1)` orphan candidate, ambiguous set,
deterministic heal id, name variants, needs-attention text).
Phone proof owed: update to 1.0.104, open the app (or Queue) —
the Dodo image appears in the gallery with NO retry/re-share,
queue row names the heal, old wrong row stays in trash.

**Same release, buffering intent (his correction 23:39):** a
network stall showed the PLAY icon (derived from `isPlaying`,
false while buffering), looking paused while intent was still
playing, with no way to pause before data returned and autoplay
resumed. `PlayerChrome` now derives the centre icon from
`playWhenReady` intent (`centerControl`, pure): buffering +
intent playing = small inline spinner around a PAUSE affordance
plus "Buffering…" in the seek row; tap pauses intent
(`playWhenReady=false`), icon becomes PLAY, and the video stays
paused when data returns — no autoplay. Tap again resumes.
Ended shows PLAY and restarts. Gallery + vault share the one
transport. Pinned by `PlayerChromeTest` intent-mapping cases.
First CI run of this version also caught the sweep judging DONE
link-extracted rows as link-only skips (`isLinkOnly` is a
pre-extraction shape); fixed same versionCode, 105 unpublished.
