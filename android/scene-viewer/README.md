# Android scene viewer bundle

`entry.js` is the Android host for the shared Gaussian-splat viewer
core (`packages/scene-viewer/index.js`) — the same core the extension
page and the web `/scene-viewer` route render with. It is bundled
with three.js + Spark (both MIT) into one minified IIFE committed at
`android/app/src/main/assets/scene-viewer/scene-viewer.js`, because
Android CI builds with Gradle only and must not need node.

Rebuild after changing `entry.js` or `packages/scene-viewer`:

```sh
# fresh clone only: install the core's deps (three, spark)
cd packages/scene-viewer && pnpm install && cd ../..
# vite lives in the extension's node_modules
cd nextgen-extension && ./node_modules/.bin/vite build \
  --config ../android/scene-viewer/vite.config.mjs
```

Then commit the regenerated asset with the change that caused it.

How it runs: the app downloads the `.spz` natively into
`cacheDir/scene_cache` (fresh TeraBox dlink / Telegram getFile /
uDrop link — see `data/scene/SceneFileStore.kt`), then a WebView
loads `https://imgvault.scene/scene-viewer.html` with every request
intercepted: the page and bundle from assets, `/scene.spz` from the
cache file, `/scene-config.json` from the stored `config_json`.
Nothing else is allowed out — no host URL or credential ever reaches
the page. The core's IndexedDB cache is disabled in `entry.js`; the
native cache (Settings → Clear cache, 512 MB LRU cap) is the one
store.
