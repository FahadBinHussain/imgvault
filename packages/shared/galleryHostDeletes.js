// Pure plan step for permanent-delete host cleanup (audit P0 #3): given one
// trashed row, say per host what gallery copy would be deleted and whether
// the copy is even identifiable. No network, no credentials, no chrome —
// both the extension executor (nextgen-extension/src/utils/galleryHostDeletes.js)
// and the web executor (web/src/lib/hostDeletes.js) run this same plan, so
// the two platforms can never drift on WHAT gets deleted.
//
// Rules (pinned by nextgen-extension/test/shared-gallery-host-deletes.test.mjs):
//   - a host with no copy on the row plans nothing (silent skip)
//   - filemoon: filecode = stored fileId, else parsed from the /d/ or /e/ URL
//   - udrop: fileId = stored fileId only — the watch/direct URL carries no id
//   - terabox: one entry per fsId — the video link's stored fileId/fs_id, the
//     ?fid= trailing segment of any terabox URL, plus scene spz/texture fsIds
//     (extraMetadata.sceneFiles fileId, or ?fid= in spzUrl/textureUrl); the
//     same fsId twice plans once
//   - an entry with hasId false is UNIDENTIFIABLE: the executor warns loudly
//     and proceeds (the copy cannot be located, and trapping the row forever
//     helps nobody). This differs deliberately from the vault-blob rule, where
//     a missing id THROWS — a vault blob is the only copy of encrypted data,
//     a gallery copy is a mirror. An entry WITH an id but missing credentials
//     still THROWS in the executor (the credential is fixable, the row stays).
//
// The two tiny parsers below duplicate the twins in teraBoxApi.js /
// hostDeletes.js (?fid=) and filemoonApi.js (extractFilemoonFilecode) — the
// shared module cannot import from either platform. Their behaviour is
// pinned by the same test cases as the twins; do not change one without
// checking the other two.
import { getVideoProviderLinks, getVideoUploadService } from './videoProviderLinks.js';

const hasText = (value) => typeof value === 'string' && value.trim().length > 0;
const pickText = (...values) => {
  const found = values.find(hasText);
  return found ? found.trim() : '';
};

/** Filemoon filecode from a /d/<code> or /e/<code> URL (twin of filemoonApi.extractFilemoonFilecode). */
export function filemoonFilecodeFromUrls(watchUrl, directUrl) {
  for (const url of [watchUrl, directUrl]) {
    if (!url) continue;
    const match = String(url).match(/filemoon\.sx\/(?:d|e)\/([a-zA-Z0-9]+)/i);
    if (match) return match[1];
  }
  return '';
}

/** TeraBox fs_id = trailing numeric segment of ?fid=<vuk>-<app>-<fs_id> (twin of teraBoxFsIdFromUrl). */
export function teraBoxFsIdFromUrl(u) {
  try {
    const m = String(u || '').match(/[?&]fid=([^&#]+)/);
    if (!m) return '';
    const parts = decodeURIComponent(m[1]).split('-');
    const last = parts[parts.length - 1];
    return /^\d+$/.test(last || '') ? last : '';
  } catch (_) {
    return '';
  }
}

const labelFor = (host) => getVideoUploadService(host)?.label || host;

/**
 * @param {Object} item - trashed media_items row (videoHosts may live on the
 *   row or in extraMetadata.videoHosts; scene files in extraMetadata.sceneFiles)
 * @returns {Array<{host:string,label:string,filecode?:string,fileId?:string,fsId?:string,fileName:string,hasId:boolean}>}
 */
export function planGalleryHostDeletes(item) {
  if (!item || typeof item !== 'object') return [];
  const extra = item.extraMetadata && typeof item.extraMetadata === 'object' ? item.extraMetadata : {};
  const links = getVideoProviderLinks(item) || {};
  // getVideoProviderLinks only keeps a host when it has a URL — a stored
  // fileId/fs_id with no URL is still a deletable copy, so read the raw
  // host maps too and fall back to them when the link reader dropped the host.
  const rawLinks = {
    ...((extra.videoHosts && typeof extra.videoHosts === 'object' ? extra.videoHosts : {}) || {}),
    ...((item.videoHosts && typeof item.videoHosts === 'object' ? item.videoHosts : {}) || {}),
  };
  const plans = [];

  const fileNameOf = (link) => pickText(link?.filename, item.fileName);

  const fm = links.filemoon || rawLinks.filemoon;
  if (fm && (fm.watchUrl || fm.directUrl || fm.fileId)) {
    const filecode = pickText(fm.fileId) || filemoonFilecodeFromUrls(fm.watchUrl, fm.directUrl);
    plans.push({
      host: 'filemoon',
      label: labelFor('filemoon'),
      filecode,
      fileName: fileNameOf(fm),
      hasId: Boolean(filecode),
    });
  }

  const ud = links.udrop || rawLinks.udrop;
  if (ud && (ud.watchUrl || ud.directUrl || ud.fileId)) {
    const fileId = pickText(ud.fileId);
    plans.push({
      host: 'udrop',
      label: labelFor('udrop'),
      fileId,
      fileName: fileNameOf(ud),
      hasId: Boolean(fileId),
    });
  }

  // TeraBox: one entry per fsId. Sources, in order: the video link's stored
  // fileId/fs_id, ?fid= in the link URLs, scene spz/texture fileIds, ?fid= in
  // the scene URLs. The same fsId from two sources plans once.
  const tb = links.terabox || rawLinks.terabox;
  const seenFsIds = new Set();
  const addTeraBox = (fsId, fileName) => {
    const id = String(fsId || '').trim();
    if (!id || seenFsIds.has(id)) return;
    seenFsIds.add(id);
    plans.push({ host: 'terabox', label: labelFor('terabox'), fsId: id, fileName: fileName || '', hasId: true });
  };
  if (tb && (tb.watchUrl || tb.directUrl || tb.fileId || tb.fs_id)) {
    const fsId = pickText(tb.fileId, tb.fs_id) || teraBoxFsIdFromUrl(tb.directUrl) || teraBoxFsIdFromUrl(tb.watchUrl);
    if (fsId) {
      addTeraBox(fsId, fileNameOf(tb));
    } else {
      plans.push({
        host: 'terabox',
        label: labelFor('terabox'),
        fsId: '',
        fileName: fileNameOf(tb),
        hasId: false,
      });
    }
  }
  const sceneFiles = extra.sceneFiles && typeof extra.sceneFiles === 'object' ? extra.sceneFiles : {};
  for (const part of [sceneFiles.spz, sceneFiles.texture]) {
    if (!part || typeof part !== 'object') continue;
    const fsId = pickText(part.fileId, part.fs_id);
    if (fsId) addTeraBox(fsId, pickText(part.filename, item.fileName));
  }
  for (const url of [item.spzUrl, item.textureUrl]) {
    const fsId = teraBoxFsIdFromUrl(url);
    if (fsId) addTeraBox(fsId, pickText(item.fileName));
  }

  return plans;
}
