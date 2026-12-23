import bundledRelease from '../../../data/android-release.json'

// Public manifest for the ImgVault Android updater (simple convenient updater:
// check versionCode, download the APK, verify SHA-256, install via the system
// prompt). No auth — this is public release metadata, like
// /api/releases/latest-assets.
//
// The manifest file in the repo is the source of truth and CI commits it on
// every publish. This route reads that file LIVE from GitHub instead of
// trusting the copy bundled at deploy time: on 2026-12-23 Vercel created no
// deployment for the publish commits, so the bundled copy kept serving the
// previous build and the phone said "latest" for a stale version. The
// bundled copy is the labelled fallback when GitHub cannot be reached, and
// the response never goes backwards — whichever copy names the newer
// versionCode wins. X-Manifest-Source names which one answered.
const LIVE_MANIFEST_URL =
  'https://raw.githubusercontent.com/FahadBinHussain/imgvault/main/web/src/data/android-release.json'

export async function GET() {
  let manifest = bundledRelease
  let source = 'bundled'
  try {
    const response = await fetch(LIVE_MANIFEST_URL, {
      cache: 'no-store',
      signal: AbortSignal.timeout(5000),
    })
    if (response.ok) {
      const live = await response.json()
      if (Number(live?.versionCode) >= Number(bundledRelease.versionCode)) {
        manifest = live
        source = 'github-raw'
      }
    }
  } catch {
    // GitHub unreachable: the bundled copy answers, named by the header.
  }
  return Response.json(manifest, {
    headers: {
      'Cache-Control': 'no-store',
      'X-Manifest-Source': source,
    },
  })
}
