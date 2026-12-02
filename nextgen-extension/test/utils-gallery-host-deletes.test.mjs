// node:test suite for src/utils/galleryHostDeletes.js — the EXECUTOR of
// permanent-delete gallery-copy cleanup (audit P0 #3). Host functions are
// injected fakes: these tests pin the orchestration (plan → credentials →
// resolve → delete, throw/warn/release rules), not the host APIs themselves
// (covered by utils-filemoon / utils-udrop / utils-terabox). No network, no
// chrome — the real implementations are only the defaults. The last block
// pins the wiring into background.js + TrashPage.jsx at the source level,
// because background.js cannot be imported in plain node (see the header
// comments in the regression suites).
import { describe, test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { deleteGalleryHostCopies } from '../src/utils/galleryHostDeletes.js';

const dir = dirname(fileURLToPath(import.meta.url));
const readSrc = (rel) => readFileSync(join(dir, '..', rel), 'utf8');

const SETTINGS = {
  filemoonApiKey: 'fake-fm-key',
  udropKey1: 'fake-k1',
  udropKey2: 'fake-k2',
  teraboxCookie: 'fake-tb-cookie',
};

const videoItem = (videoHosts, extra = {}) => ({
  id: 'item-1',
  fileName: 'clip.mp4',
  videoHosts,
  extraMetadata: extra,
});

// --- fake host functions -------------------------------------------------
const fakeDeps = (overrides = {}) => {
  const calls = [];
  const deps = {
    deleteFilemoonFile: async (key, code) => {
      calls.push(['filemoon', key, code]);
    },
    authorizeUdrop: async (k1, k2) => {
      calls.push(['udrop-auth', k1, k2]);
      return { access_token: 'tok', account_id: 'acc' };
    },
    deleteUdropFile: async (tok, acc, id) => {
      calls.push(['udrop', tok, acc, id]);
    },
    resolveTeraBoxFilePath: async (cookie, fsId, name) => {
      calls.push(['tb-resolve', cookie, fsId, name]);
      return '/clip.mp4';
    },
    listAllTeraBoxFiles: async (cookie) => {
      calls.push(['tb-list', cookie]);
      return [];
    },
    deleteTeraBoxFiles: async (cookie, paths) => {
      calls.push(['tb-delete', cookie, paths]);
    },
    ...overrides,
  };
  return { deps, calls };
};

describe('deleteGalleryHostCopies — no-op cases', () => {
  test('plain item with no video hosts touches nothing', async () => {
    const { deps, calls } = fakeDeps();
    const result = await deleteGalleryHostCopies({ id: 'x', fileName: 'a.jpg' }, SETTINGS, deps);
    assert.deepEqual(result, { deleted: [], released: [], warnings: [] });
    assert.equal(calls.length, 0);
  });

  test('image-only hosts touch nothing', async () => {
    const { deps, calls } = fakeDeps();
    const result = await deleteGalleryHostCopies(
      { id: 'img-1', imageHosts: { imgbb: { watchUrl: 'https://i.ibb.co/a.jpg' } } },
      SETTINGS,
      deps
    );
    assert.deepEqual(result, { deleted: [], released: [], warnings: [] });
    assert.equal(calls.length, 0);
  });
});

describe('deleteGalleryHostCopies — filemoon', () => {
  test('deletes by stored filecode with the API key', async () => {
    const { deps, calls } = fakeDeps();
    const result = await deleteGalleryHostCopies(
      videoItem({ filemoon: { fileId: 'fm9', watchUrl: 'https://filemoon.sx/d/fm9' } }),
      SETTINGS,
      deps
    );
    assert.deepEqual(calls, [['filemoon', 'fake-fm-key', 'fm9']]);
    assert.equal(result.deleted.length, 1);
    assert.equal(result.deleted[0].host, 'filemoon');
  });

  test('missing API key throws and calls nothing — the row stays', async () => {
    const { deps, calls } = fakeDeps();
    await assert.rejects(
      deleteGalleryHostCopies(
        videoItem({ filemoon: { fileId: 'fm9' } }),
        { ...SETTINGS, filemoonApiKey: '' },
        deps
      ),
      /Filemoon API key not configured/
    );
    assert.equal(calls.length, 0);
  });

  test('a filemoon API failure throws with host context and stops the run', async () => {
    const { deps, calls } = fakeDeps({
      deleteFilemoonFile: async () => {
        throw new Error('Byse /file/delete HTTP 500');
      },
    });
    await assert.rejects(
      deleteGalleryHostCopies(
        videoItem({
          filemoon: { fileId: 'fm9' },
          udrop: { fileId: 'ud1' },
        }),
        SETTINGS,
        deps
      ),
      /Gallery host delete failed on filemoon: Byse \/file\/delete HTTP 500/
    );
    assert.equal(calls.length, 0);
  });

  test('no filecode anywhere warns and proceeds — the copy cannot be located', async () => {
    const { deps, calls } = fakeDeps();
    const result = await deleteGalleryHostCopies(
      videoItem({ filemoon: { watchUrl: 'https://filemoon.sx/some-page' } }),
      SETTINGS,
      deps
    );
    assert.equal(calls.length, 0);
    assert.equal(result.warnings.length, 1);
    assert.match(result.warnings[0].detail, /no filecode stored/);
    assert.equal(result.deleted.length, 0);
  });
});

describe('deleteGalleryHostCopies — udrop', () => {
  test('authorizes then deletes by stored file id', async () => {
    const { deps, calls } = fakeDeps();
    const result = await deleteGalleryHostCopies(
      videoItem({ udrop: { fileId: '42', watchUrl: 'https://www.udrop.com/v/42' } }),
      SETTINGS,
      deps
    );
    assert.deepEqual(calls, [
      ['udrop-auth', 'fake-k1', 'fake-k2'],
      ['udrop', 'tok', 'acc', '42'],
    ]);
    assert.equal(result.deleted.length, 1);
  });

  test('missing keys throw and call nothing', async () => {
    const { deps, calls } = fakeDeps();
    await assert.rejects(
      deleteGalleryHostCopies(videoItem({ udrop: { fileId: '42' } }), { ...SETTINGS, udropKey2: '' }, deps),
      /UDrop API keys not configured/
    );
    assert.equal(calls.length, 0);
  });

  test('no file id warns and proceeds', async () => {
    const { deps, calls } = fakeDeps();
    const result = await deleteGalleryHostCopies(
      videoItem({ udrop: { watchUrl: 'https://www.udrop.com/v/abcdef' } }),
      SETTINGS,
      deps
    );
    assert.equal(calls.length, 0);
    assert.equal(result.warnings.length, 1);
    assert.match(result.warnings[0].detail, /no file id stored/);
  });
});

describe('deleteGalleryHostCopies — terabox', () => {
  test('root hit deletes the resolved path, one path per call', async () => {
    const { deps, calls } = fakeDeps();
    const result = await deleteGalleryHostCopies(
      videoItem({ terabox: { fileId: '777', filename: 'clip.mp4' } }),
      SETTINGS,
      deps
    );
    assert.deepEqual(calls, [
      ['tb-resolve', 'fake-tb-cookie', '777', 'clip.mp4'],
      ['tb-delete', 'fake-tb-cookie', ['/clip.mp4']],
    ]);
    assert.equal(result.deleted.length, 1);
    assert.match(result.deleted[0].detail, /\/clip\.mp4/);
  });

  test('root miss falls back to the recursive listing and deletes the hit', async () => {
    const { deps, calls } = fakeDeps({
      resolveTeraBoxFilePath: async () => '',
      listAllTeraBoxFiles: async () => [
        { fs_id: '777', path: '/sub/clip.mp4', server_filename: 'clip.mp4' },
      ],
    });
    const result = await deleteGalleryHostCopies(
      videoItem({ terabox: { fileId: '777', filename: 'clip.mp4' } }),
      SETTINGS,
      deps
    );
    const deletes = calls.filter((c) => c[0] === 'tb-delete');
    assert.equal(deletes.length, 1);
    assert.deepEqual(deletes[0], ['tb-delete', 'fake-tb-cookie', ['/sub/clip.mp4']]);
    assert.equal(result.deleted.length, 1);
  });

  test('absent from the complete listing releases the row — no delete call', async () => {
    const { deps, calls } = fakeDeps({
      resolveTeraBoxFilePath: async () => '',
      listAllTeraBoxFiles: async () => [],
    });
    const result = await deleteGalleryHostCopies(
      videoItem({ terabox: { fileId: '777', filename: 'clip.mp4' } }),
      SETTINGS,
      deps
    );
    assert.equal(calls.filter((c) => c[0] === 'tb-delete').length, 0);
    assert.equal(result.released.length, 1);
    assert.match(result.released[0].detail, /absent from the account listing/);
    assert.equal(result.deleted.length, 0);
  });

  test('a listing failure throws — a broken listing never reads as "already gone"', async () => {
    const { deps } = fakeDeps({
      resolveTeraBoxFilePath: async () => '',
      listAllTeraBoxFiles: async () => {
        throw new Error('TeraBox /api/list failed: errno=-6');
      },
    });
    await assert.rejects(
      deleteGalleryHostCopies(videoItem({ terabox: { fileId: '777' } }), SETTINGS, deps),
      /Gallery host delete failed on terabox: TeraBox \/api\/list failed/
    );
  });

  test('missing cookie throws before any listing', async () => {
    const { deps, calls } = fakeDeps();
    await assert.rejects(
      deleteGalleryHostCopies(
        videoItem({ terabox: { fileId: '777' } }),
        { ...SETTINGS, teraboxCookie: '' },
        deps
      ),
      /No TeraBox cookie/
    );
    assert.equal(calls.length, 0);
  });

  test('no fs_id anywhere warns and proceeds', async () => {
    const { deps, calls } = fakeDeps();
    const result = await deleteGalleryHostCopies(
      videoItem({ terabox: { watchUrl: 'https://www.terabox.com/some-page' } }),
      SETTINGS,
      deps
    );
    assert.equal(calls.length, 0);
    assert.equal(result.warnings.length, 1);
    assert.match(result.warnings[0].detail, /no fs_id stored/);
  });

  test('scene spz + texture fsIds each delete their own path', async () => {
    const { deps, calls } = fakeDeps({
      resolveTeraBoxFilePath: async (cookie, fsId) => `/${fsId}.bin`,
    });
    const result = await deleteGalleryHostCopies(
      videoItem(
        { terabox: { fileId: '111' } },
        { sceneFiles: { spz: { fileId: '222', filename: 'scene.spz' }, texture: { fileId: '333', filename: 'tex.png' } } }
      ),
      SETTINGS,
      deps
    );
    assert.deepEqual(
      calls.filter((c) => c[0] === 'tb-delete').map((c) => c[2]),
      [['/111.bin'], ['/222.bin'], ['/333.bin']]
    );
    assert.equal(result.deleted.length, 3);
  });
});

describe('deleteGalleryHostCopies — all hosts together', () => {
  test('deletes filemoon, udrop and terabox in plan order', async () => {
    const { deps, calls } = fakeDeps();
    const result = await deleteGalleryHostCopies(
      videoItem({
        filemoon: { fileId: 'fm1' },
        udrop: { fileId: 'ud1' },
        terabox: { fileId: 'tb1' },
      }),
      SETTINGS,
      deps
    );
    assert.deepEqual(
      calls.map((c) => c[0]),
      ['filemoon', 'udrop-auth', 'udrop', 'tb-resolve', 'tb-delete']
    );
    assert.equal(result.deleted.length, 3);
    assert.equal(result.warnings.length, 0);
    assert.equal(result.released.length, 0);
  });
});

describe('wiring — source-level (background.js cannot be imported in node)', () => {
  test('permanentlyDeleteItem runs the gallery host deletes before dropping the row', () => {
    const src = readSrc('src/background/background.js');
    const fn = src.slice(src.indexOf('async permanentlyDeleteItem'));
    const galleryAt = fn.indexOf('deleteGalleryHostCopies');
    const rowAt = fn.indexOf('storage.permanentlyDelete');
    assert.ok(galleryAt > 0, 'permanentlyDeleteItem must call deleteGalleryHostCopies');
    assert.ok(rowAt > galleryAt, 'gallery host deletes must run BEFORE the row delete');
    const telegramAt = fn.indexOf('deleteTelegramPosts');
    assert.ok(telegramAt > 0 && telegramAt < galleryAt, 'telegram posts delete first (retry-safe release), gallery copies after');
  });

  test('TrashPage no longer tells the user to delete Filemoon/uDrop manually', () => {
    const src = readSrc('src/pages/TrashPage.jsx');
    assert.doesNotMatch(src, /must be manually deleted from dashboard/);
    assert.match(src, /Filemoon video \(deleted with the item\)/);
    assert.match(src, /U ?Drop video \(deleted with the item\)/);
    assert.match(src, /TeraBox video \(deleted with the item\)/);
  });
});
