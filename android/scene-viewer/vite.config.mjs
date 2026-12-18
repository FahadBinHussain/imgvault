// Bundles the shared scene-viewer core + Android host entry into ONE
// minified IIFE for the APK assets. Run from the repo root:
//   cd nextgen-extension && ./node_modules/.bin/vite build \
//     --config ../android/scene-viewer/vite.config.mjs
// (vite lives in the extension's node_modules; three + spark resolve
// from packages/scene-viewer/node_modules — `pnpm install` there
// first on a fresh clone.) Output is committed: CI builds Android
// only and must not need node. Rebuild + commit the asset whenever
// packages/scene-viewer or entry.js changes.
import { resolve } from 'path';
import { fileURLToPath } from 'url';

const here = fileURLToPath(new URL('.', import.meta.url));

export default {
  publicDir: false,
  build: {
    outDir: resolve(here, '../app/src/main/assets/scene-viewer'),
    emptyOutDir: false,
    target: 'es2022',
    minify: 'esbuild',
    sourcemap: false,
    lib: {
      entry: resolve(here, 'entry.js'),
      formats: ['iife'],
      name: 'ImgVaultSceneViewer',
      fileName: () => 'scene-viewer.js',
    },
  },
};
