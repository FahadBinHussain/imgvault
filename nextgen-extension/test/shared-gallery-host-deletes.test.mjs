// node:test suite for packages/shared/galleryHostDeletes.js — the PURE plan
// step of permanent-delete host cleanup (audit P0 #3). No network, no
// credentials, no chrome: the plan only reads the row and says, per host,
// what would be deleted and whether the copy is even identifiable.
// The executors (extension utils/galleryHostDeletes.js, web lib/hostDeletes.js)
// carry the same plan into host API calls; they are tested separately.
import { describe, test } from 'node:test';
import assert from 'node:assert/strict';
import {
  filemoonFilecodeFromUrls,
  planGalleryHostDeletes,
  teraBoxFsIdFromUrl,
} from '../../packages/shared/galleryHostDeletes.js';

const videoItem = (videoHosts, extra = {}) => ({
  id: 'item-1',
  fileName: 'clip.mp4',
  videoHosts,
  extraMetadata: extra,
});

describe('filemoonFilecodeFromUrls', () => {
  test('extracts from /d/ and /e/ URLs', () => {
    assert.equal(filemoonFilecodeFromUrls('https://filemoon.sx/d/abc123'), 'abc123');
    assert.equal(filemoonFilecodeFromUrls(undefined, 'https://filemoon.sx/e/xyz789'), 'xyz789');
  });
  test('returns empty for anything else', () => {
    assert.equal(filemoonFilecodeFromUrls('https://example.com/d/abc'), '');
    assert.equal(filemoonFilecodeFromUrls(''), '');
    assert.equal(filemoonFilecodeFromUrls(null, null), '');
  });
});

describe('teraBoxFsIdFromUrl', () => {
  test('takes the trailing numeric segment of ?fid=', () => {
    assert.equal(
      teraBoxFsIdFromUrl('https://dm-data.terabox.com/file/abc?fid=4398193731262-250528-777&rt=pr'),
      '777'
    );
  });
  test('returns empty without a numeric trailing segment', () => {
    assert.equal(teraBoxFsIdFromUrl('https://example.com/file/x'), '');
    assert.equal(teraBoxFsIdFromUrl(''), '');
    assert.equal(teraBoxFsIdFromUrl(null), '');
  });
});

describe('planGalleryHostDeletes', () => {
  test('empty plan for an item with no video hosts', () => {
    assert.deepEqual(planGalleryHostDeletes({ id: 'x', fileName: 'a.jpg' }), []);
    assert.deepEqual(planGalleryHostDeletes({}), []);
    assert.deepEqual(planGalleryHostDeletes(null), []);
  });

  test('image-only hosts never plan a video-host delete', () => {
    assert.deepEqual(
      planGalleryHostDeletes({
        id: 'img-1',
        imageHosts: { imgbb: { watchUrl: 'https://i.ibb.co/a.jpg' } },
      }),
      []
    );
  });

  test('filemoon: stored fileId wins over the URL', () => {
    const [plan] = planGalleryHostDeletes(
      videoItem({ filemoon: { fileId: 'stored1', watchUrl: 'https://filemoon.sx/d/url1', filename: 'clip.mp4' } })
    );
    assert.equal(plan.host, 'filemoon');
    assert.equal(plan.filecode, 'stored1');
    assert.equal(plan.hasId, true);
    assert.equal(plan.fileName, 'clip.mp4');
  });

  test('filemoon: filecode parsed from the watch/direct URL when no fileId is stored', () => {
    const [plan] = planGalleryHostDeletes(
      videoItem({ filemoon: { watchUrl: 'https://filemoon.sx/d/urlcode9' } })
    );
    assert.equal(plan.filecode, 'urlcode9');
    assert.equal(plan.hasId, true);
  });

  test('filemoon: URL present but no code anywhere plans an unidentifiable entry', () => {
    const [plan] = planGalleryHostDeletes(
      videoItem({ filemoon: { watchUrl: 'https://filemoon.sx/some-page' } })
    );
    assert.equal(plan.host, 'filemoon');
    assert.equal(plan.filecode, '');
    assert.equal(plan.hasId, false);
  });

  test('udrop: stored fileId plans the delete', () => {
    const [plan] = planGalleryHostDeletes(
      videoItem({ udrop: { fileId: '42', watchUrl: 'https://www.udrop.com/v/42', filename: 'clip.mp4' } })
    );
    assert.equal(plan.host, 'udrop');
    assert.equal(plan.fileId, '42');
    assert.equal(plan.hasId, true);
  });

  test('udrop: URL only (no fileId) plans an unidentifiable entry — the URL carries no id', () => {
    const [plan] = planGalleryHostDeletes(
      videoItem({ udrop: { watchUrl: 'https://www.udrop.com/v/abcdef' } })
    );
    assert.equal(plan.host, 'udrop');
    assert.equal(plan.fileId, '');
    assert.equal(plan.hasId, false);
  });

  test('terabox: fsId from the stored fileId', () => {
    const [plan] = planGalleryHostDeletes(
      videoItem({ terabox: { fileId: '777', directUrl: 'https://dm-data.terabox.com/file/x', filename: 'clip.mp4' } })
    );
    assert.equal(plan.host, 'terabox');
    assert.equal(plan.fsId, '777');
    assert.equal(plan.hasId, true);
  });

  test('terabox: fsId from ?fid= in the dlink when no fileId is stored', () => {
    const [plan] = planGalleryHostDeletes(
      videoItem({
        terabox: { directUrl: 'https://dm-data.terabox.com/file/abc?fid=4398193731262-250528-888&rt=pr' },
      })
    );
    assert.equal(plan.fsId, '888');
    assert.equal(plan.hasId, true);
  });

  test('terabox: URL present but no fsId anywhere plans an unidentifiable entry', () => {
    const [plan] = planGalleryHostDeletes(
      videoItem({ terabox: { watchUrl: 'https://www.terabox.com/some-page' } })
    );
    assert.equal(plan.host, 'terabox');
    assert.equal(plan.fsId, '');
    assert.equal(plan.hasId, false);
  });

  test('terabox: scene spz + texture fsIds plan their own entries', () => {
    const plans = planGalleryHostDeletes(
      videoItem(
        { terabox: { directUrl: 'https://dm-data.terabox.com/file/a?fid=1-250528-111&rt=pr' } },
        { sceneFiles: { spz: { fileId: '222', filename: 'scene.spz' }, texture: { fileId: '333', filename: 'tex.png' } } }
      )
    );
    assert.deepEqual(
      plans.map((p) => p.fsId),
      ['111', '222', '333']
    );
    assert.ok(plans.every((p) => p.host === 'terabox' && p.hasId));
    assert.equal(plans[1].fileName, 'scene.spz');
  });

  test('terabox: the same fsId from the link and a scene file is planned once', () => {
    const plans = planGalleryHostDeletes(
      videoItem(
        { terabox: { fileId: '555' } },
        { sceneFiles: { spz: { fileId: '555', filename: 'scene.spz' } } }
      )
    );
    assert.equal(plans.length, 1);
    assert.equal(plans[0].fsId, '555');
  });

  test('all three video hosts plan together, in filemoon/udrop/terabox order', () => {
    const plans = planGalleryHostDeletes(
      videoItem({
        filemoon: { fileId: 'fm1' },
        udrop: { fileId: 'ud1' },
        terabox: { fileId: 'tb1' },
      })
    );
    assert.deepEqual(
      plans.map((p) => p.host),
      ['filemoon', 'udrop', 'terabox']
    );
  });

  test('fileName falls back to the item fileName when the link has none', () => {
    const [plan] = planGalleryHostDeletes(videoItem({ filemoon: { fileId: 'fm1' } }));
    assert.equal(plan.fileName, 'clip.mp4');
  });
});
