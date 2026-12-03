# PENDING — live-verify host-cleanup 2.19.52 (extension + web)

Saved 2026-12-02 23:02 Dhaka. Laptop was ASLEEP; user said: save it, run it when the laptop is on.
Focus approval ALREADY GIVEN 2026-12-02 19:09 ("হ্যাঁ, tab-টা সামনে আনো, তুমি upload করো").
Watcher: hook `imgvault-laptop-watch` (~/hooks/scripts/) — fires once when laptop SSH answers, then disables.

## Shipped state (done, do not redo)

- Commit `ed8d94d` "trash permanent delete now cleans filemoon/udrop/terabox gallery copies, 2.19.52" — pushed to main.
- Web deployed: Vercel `dpl_9Dtrf1ZASp7mM9QCEs1CJa8gjqXG`, Ready 2026-12-02 18:46:42 Dhaka.
- Extension 2.19.52 reloaded; Edge Secure Preferences confirms LOADED 2.19.52.
- AGENTS.md entry pushed (`7bef8af`). MEMORY.md + final Bangla report still owed (after verification).

## Blocker found (proven 2026-12-02 ~19:12)

## Attempt 2026-12-03 07:36 — BLOCKED, nothing run

Real wake (laptop answered SSH). Edge running (msedge PID 1312), C:\tmp\hostdel-test.mp4
present (6,740 B), phone aa6p6honnbaimrxk on adb. But the gallery tab
F00484107D1577FEFE938ADAEB53EC71 was GONE — 14 tabs listed, no extension tab at all
(the stray about:blank 7FB010C8608404EB26B70E49EA503E56 is gone too). Per the hook rule
(gallery tab gone = do not launch anything new), nothing was opened and the verification
did NOT run. Hook marker consumed (fires once) — re-arm the hook, or re-open the gallery
tab and re-run on his word. Android 1.0.47 install + live verify still owed (needs his
full IG reel + FB photo-post URLs).

## Attempt 2026-12-02 ~23:06 — BLOCKED, nothing run

CORRECTION 2026-12-02 ~23:08: the 23:05 "fire" was NOT a real laptop wake — it was a forced
wake-path test during hook setup (test script with the SSH check stubbed true), which
disabled the hook and wrote the fired-marker. The laptop was down throughout: SSH failed
on both paths (laptop-ssh.sh socat proxy + laptop-ps.sh tailscale-ssh-connect.py,
"proxy closed the CONNECT request", exit 255). Nothing ran, nothing launched, no test
touched. Hook RE-ARMED same night: marker removed, real script restored, re-enabled,
live run confirmed silent ("laptop still asleep or unreachable", no marker). It will fire
for real when the laptop answers SSH. Also: VM copy `/tmp/hostdel-test.mp4` is gone
(wiped on restart); regenerate with the ffmpeg line below or re-scp from laptop.

Background tab defers video loading: `<video>` never fires loadedmetadata in a hidden tab
(`visibilityState: hidden`, readyState 0 / networkState 2 — proven with the exact file bytes
as blob URL AND remote w3schools mp4). So `extractVideoFileMetadata` hangs, `processMediaFile`
never stages the file, upload never starts. SW is fine: `extractMetadata` 2ms,
`checkVideoDuplicate` ~1019ms, change event fires with the file. Fix = tab visible ~1 min
for the upload staging only; trash/delete/verify steps run fine in background.

## Resume sequence

1. SSH check laptop up, Edge running. Gallery tab target was
   `F00484107D1577FEFE938ADAEB53EC71` (re-find by URL if gone:
   `chrome-extension://cjialghkacooiecjckibhcifilfiibnn/index.html#/gallery`).
2. Bring gallery tab to front (Page.bringToFront — APPROVED, this job only).
3. Set file on the upload input: `DOM.getDocument` depth=0 + `DOM.querySelector`
   `input[type=file]`, then `DOM.setFileInputFiles` with `C:\tmp\hostdel-test.mp4`.
   (depth=-1 times out; never read `document.body.innerText` — page is 52,517px tall.)
4. Wait for staging: modal button reads "Upload Video", filename visible. Click the
   modal Upload button (gradient class). Wait for Neon row:
   `file_name='hostdel-test.mp4'`.
5. Record row id + videoHosts ids (filemoon filecode, udrop fileId, terabox path/fsId).
6. Move to trash (extension UI), then TrashPage permanent delete. Verify: Filemoon list
   (filecode gone), uDrop list (file id gone), TeraBox root list (path gone), Neon row gone.
7. Second cycle: upload again, permanent-delete via WEB trash page, verify same 3 hosts.
8. Cleanup: delete leftover test rows; delete `/tmp/hostdel-test.mp4` (VM) +
   `C:\tmp\hostdel-test.mp4` + my `C:\tmp\bu-*.py` + `neon-hostdel-row.py`; close my
   gallery tab + stray about:blank tab `7FB010C8608404EB26B70E49EA503E56`.
   NEVER touch his own trashed items (deleted 2026-11-24/25, some adult titles).
9. Docs: MEMORY.md update + final Bangla report (where it ran, how long, live status).

## Files

- Test video: `/tmp/hostdel-test.mp4` (VM, 6,740 bytes, 3s blue 320x240 silent AAC)
  + `C:\tmp\hostdel-test.mp4` (laptop, verified present). Regenerate with faststart if lost:
  `ffmpeg -f lavfi -i color=c=0x2244aa:s=320x240:d=3 -f lavfi -i anullsrc=r=44100:cl=stereo -c:v libx264 -pix_fmt yuv420p -c:a aac -shortest -movflags +faststart`.
- Laptop scripts persist in `C:\tmp\`: `run-bu.ps1`, `bu-*.py` (probe/click/set-file/modal-check/sw-probe/video-meta/vis),
  `neon-hostdel-row.py`, `neon-test-rows.py`, `neon-hash-check.py`, `get-neon-url.py`,
  `get-terabox-pagectx.py`, `get-terabox-cookie.py`. VM /tmp copies may be wiped on restart — re-scp from laptop if needed.
- Runner: script.py → VM /tmp → scp to `C:\tmp\` → `pwsh -File C:\tmp\run-bu.ps1 C:\tmp\<script>.py`
  (run-bu.ps1 pipes UTF-8-WITHOUT-BOM into browser-use). js() has a ~5s eval timeout.
- Neon check: laptop `C:\tmp\neon-hostdel-row.py` (queries `file_name='hostdel-test.mp4'`).

## ALSO OWED ON WAKE — Android 1.0.47 install + live verify (added 2026-12-02 23:50)

1.0.47 (release android-v48, versionCode 48, CI green) is published but NOT installed — laptop was asleep. Do this after (or before) the host-cleanup cycles above, same laptop session:
1. Install via adb (phone serial aa6p6honnbaimrxk, portrait locked, muted + brightness low): download the android-v48 APK from the GitHub release and `adb install -r` it.
2. Live-verify the three links: his exact Instagram reel + Facebook photo post (FULL URLs — ask the user in the main chat if not supplied; screenshots only had truncated instagram.com/reel/DgBD... and facebook.com/share/p/1F...; fallback public FB reel facebook.com/reel/948972954425834 — report any substitution explicitly). For each: share into the app → queue item appears → upload modal shows (host + vault toggle) → pick a host → upload completes → gallery row exists. Also verify a file share still shows the modal, and the vault toggle's locked state.
3. Delete all test uploads after verification (Neon rows + host copies).
4. Fill the AGENTS.md 1.0.47 "Verified live" line in the repo (commit + push) and report: version, per-link results, hosts the modal offered.
- APK is 68 MB (was 15.7 MB) — youtubedl-android bundles CPython + yt-dlp + ffmpeg. GPL-3.0 flag is the user's call, not a blocker.

## DEC 3 RESULTS — host-cleanup verification (run 2026-12-03, extension 2.19.52 + web, commit ed8d94d)

Cycle A (extension permanent delete) — PASS with caveats:
- Upload via extension gallery (test video hostdel-test.mp4): uDrop OK (fileId 2650692, shortUrl R51q), Telegram OK (message 717). Filemoon FAILED — "account was disabled by administrator". TeraBox FAILED — "security verification required (errno 4000023)". Both are account-side, not code.
- Row c4abe8e5-98f4-44bd-9b4f-c1db57881ca3. Soft delete set deleted_at 2026-12-03 02:04:21 UTC. Permanent delete via extension TrashPage: Neon row GONE (rowCount 0), trash 5→4, uDrop copy → status "trash" (uDrop delete moves to trash; extension list filters trash out). Telegram 717 delete passed without throw (within 48h window; no read-only re-check exists). Filemoon/TeraBox cleanup not verifiable in Cycle A (no copies existed); the no-copy skip path ran without throwing.
- His 4 old trashed items (deleted 2026-11-24/25) never touched.

Cycle B (web permanent delete) — BLOCKED on missing web TeraBox cookie, fail-closed verified:
- Upload again via extension: row 99cb8df3-2d54-475a-a7bc-c9e19b8cd755, THREE hosts: uDrop 2650705/R51D, TeraBox fsId 162703816961826 (dlink minted), Telegram 718. Filemoon still missing (account disabled). TeraBox worked this time (session resolved on its own). Soft delete done (deleted_at 2026-12-03 02:16:12 UTC).
- Web permanent delete (POST /api/trash {action:'delete'}) returned 500: "No TeraBox cookie. Set it in Settings → API Keys → TeraBox Cookie — item kept in trash so the fs_id is not lost." Web loadHostSettings (web/src/app/api/trash/route.js:91) reads teraboxCookie from the signed-in user's userConfigs.appSettings.teraboxCookie in Neon — the web has none; the extension's cookie lives in chrome.storage.sync, a different store.
- Fail-closed verified live: row SURVIVED (rowCount 1, still in trash, web trash still 5 items); uDrop R51D was deleted BEFORE the throw (web delete order: filemoon skip → uDrop delete → TeraBox throw; both test files now status "trash" on uDrop); TeraBox untouched (throw at teraboxAuthorize before any TeraBox call). Telegram 718 presumably deleted (web runs deleteTelegramPostsForItem before gallery, no throw) — same no-read-only-check caveat.
- RETRY (needs user first): user pastes the TeraBox cookie into web Settings → API Keys → TeraBox Cookie, then retry permanent delete on row 99cb8df3 (still in trash) → verify TeraBox fsId 162703816961826 gone + row gone. Do NOT move the cookie myself (credential transfer without explicit authorization; value must never be printed).
- TeraBox tab BD74C99EA1155EA31996B2A683FF313F (dm.terabox.com/main) left OPEN for the user — still shows "Security verification"; file list behind it could not be read.

Focus note (user order 2026-12-03 08:11, overrides earlier focus approvals): Cycle A ran fully focused; Cycle B staging ran focused (finished before the order arrived). All remaining Cycle B steps ran FOCUS-FREE (switch_tab only, no activate_tab) and worked — DOM clicks and js work fine in a hidden tab; only video metadata loading ever needed visibility. Do NOT redo the focused cycles. Focus-free order for next time: (1) CDP Target.activateTarget, (2) Edge window non-minimized / small separate background window, (3) check document.visibilityState via js, (4) if after 30–60s unfocused video still readyState 0 with no loadedmetadata, capture evidence and STOP that cycle — do NOT silently focus.

Still owed: Filemoon live verification is blocked until the Filemoon account (disabled by administrator) is restored. TeraBox security-verification tab is open for the user to complete.

## DEC 3 RESULTS — Android 1.0.47 CODE AUDIT (audit-only, no phone work, user order 2026-12-03 07:44 + scope add 07:50)

- User tests 1.0.47 himself; no install, no live share tests, no test uploads by this agent. Parent installs android-v48 separately via adb.
- Audit tables (extension vs Android 1.0.47, file:line on both sides) are in the final report to the parent (2026-12-03): original items (a)–(d) — generic yt-dlp, site-fixes, modal flow, Suno loud failure — plus the three added areas — duplicate checkers, metadata 100%, best version.
- Headline findings: (a)–(d) all PRESENT/ADAPTED, nothing MISSING. Duplicate checker: same thresholds (pHash 100/1024, aHash 15/64, dHash 20/64), same blocking rule, trash rows counted, image+video covered — and Android does NOT have the extension's direct-upload sha256 hole (UploadWorker.buildMetadata computes SHA-256 always). Link-dup: extension blocks re-saving a link (background.js:706) + 'L' badge (326); Android has NO intake link check — only the upload-time URL match in findVideoDuplicate. Metadata: Android gallery rows MISS duration + video width/height (vault path has them via MediaMetadataRetriever), file_type_source/creation_date_source, real creation date, link_url/canonical/preview/favicon, exif, description/tags/collection; Filemoon/uDrop columns never populated (hosts not offered on Android). Best version: identical -f bestvideo+bestaudio/best + mkv merge; retry-with-best is AUTOMATIC on Android vs manual "Retry with best" click on the extension.
- Do NOT fill the AGENTS.md 1.0.47 "Verified live" line (user tests himself now).
