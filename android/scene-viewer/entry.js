// Android host entry for the shared scene-viewer core (parity #2).
// Rendering is packages/scene-viewer/index.js — the same core the
// extension page and the web /scene-viewer route run. This file only
// owns the Android data layer, exactly like nextgen-extension/src/
// scene-viewer.js owns the extension one:
//   fetchSpz  -> GET /scene.spz        (native cache file, intercepted)
//   getConfig -> GET /scene-config.json (stored config_json, intercepted)
// The native side downloads the .spz first (fresh TeraBox dlink /
// Telegram getFile / uDrop link, real progress, loud failures) and
// serves it same-origin, so the page needs no credentials, no CORS
// and no host URL ever reaches the WebView.
import { startSceneViewer } from '../../packages/scene-viewer/index.js';

// The core's IndexedDB cache is disabled on Android: the native
// scene_cache is the one store (Settings -> Clear cache clears it,
// size-capped with LRU eviction). A second 30 MB copy inside the
// WebView that no settings screen could clear would be a leak.
// open() erroring makes the core's openViewerCache resolve null,
// which it already handles as "no cache".
try {
  Object.defineProperty(window, 'indexedDB', {
    value: {
      open() {
        const req = {};
        setTimeout(() => req.onerror && req.onerror(new Event('error')), 0);
        return req;
      },
    },
  });
} catch {}

const params = new URLSearchParams(window.location.search);
const sceneId = params.get('id') || 'android-scene';
const title = params.get('title') || '3D Scene';

async function fetchSpz() {
  const resp = await fetch('/scene.spz');
  if (!resp.ok) throw new Error(`Scene file request failed: HTTP ${resp.status}`);
  return resp.arrayBuffer();
}

async function getConfig() {
  const resp = await fetch('/scene-config.json');
  if (!resp.ok) return null;
  const text = await resp.text();
  if (!text || text === 'null') return null;
  return JSON.parse(text);
}

// Surface page failures to the native side so it can show its own
// loud error + Retry instead of a black pane. The core also paints
// its in-page error; whichever the user sees names the reason.
window.addEventListener('error', (event) => {
  try {
    window.AndroidSceneBridge?.onViewerError(
      String(event.message || event.error || 'unknown viewer error'),
    );
  } catch {}
});

// The core wires fullscreenBtn to document.requestFullscreen, which
// a WebView cannot honour. Replace the button (dropping that
// listener) with the native immersive toggle.
function rewireFullscreen() {
  const btn = document.getElementById('fullscreenBtn');
  if (!btn) return;
  const fresh = btn.cloneNode(true);
  btn.replaceWith(fresh);
  fresh.addEventListener('click', () => {
    try {
      window.AndroidSceneBridge?.onToggleFullscreen();
    } catch {}
  });
}

// The core paints its own in-page error for splat parse failures;
// mirror it to the native side too, so the loud error + Retry the
// user gets is the app's, with the core's exact reason inside.
const errorBox = document.getElementById('error');
if (errorBox) {
  new MutationObserver(() => {
    if (errorBox.classList.contains('visible')) {
      const msg = document.getElementById('errorMsg')?.textContent || '';
      try {
        window.AndroidSceneBridge?.onViewerError(msg || 'scene failed to load');
      } catch {}
    }
  }).observe(errorBox, { attributes: true, attributeFilter: ['class'] });
}

startSceneViewer({
  spzUrl: '/scene.spz',
  sceneId,
  title,
  fetchSpz,
  getConfig,
})
  .then(rewireFullscreen)
  .catch((err) => {
    console.error('[Viewer]', err);
    rewireFullscreen();
    try {
      window.AndroidSceneBridge?.onViewerError(
        String(err?.message || err || 'viewer failed to start'),
      );
    } catch {}
  });
