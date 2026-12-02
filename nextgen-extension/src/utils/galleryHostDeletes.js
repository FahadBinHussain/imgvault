// Executor for permanent-delete gallery-copy cleanup (audit P0 #3): deletes
// the Filemoon / uDrop / TeraBox copies of a trashed row BEFORE the row is
// dropped, so a permanent delete stops orphaning them. Called thinly from
// background.js permanentlyDeleteItem, between the Telegram posts and the row
// delete. The WHAT is the shared plan (packages/shared/galleryHostDeletes.js);
// this module is only the HOW, per platform.
//
// Host functions are injectable via `deps` so node:test drives the
// orchestration with fakes (no network, no chrome); defaults are the real
// implementations. The host functions themselves are covered by their own
// suites (utils-filemoon / utils-udrop / utils-terabox).
//
// Rules (pinned by test/utils-gallery-host-deletes.test.mjs):
//   - no copy on a host → skip silently
//   - copy WITH an id but missing credentials → THROW, row stays (the
//     credential is fixable in Settings, the ids die with the row)
//   - copy with NO identifiable id → loud warning, proceed (the copy cannot
//     be located, and trapping the row forever helps nobody — mirrors
//     Android 1.0.44; differs deliberately from the vault-blob rule, where
//     the blob is the only copy of encrypted data)
//   - TeraBox: root resolve → recursive search (throws on listing failure,
//     never reads as "already gone") → verifiably absent = warn + release
//   - TeraBox delete is ONE path per call — a batch containing an already-gone
//     path fails everything (errno 12, measured live on Android)
//   - a host API failure throws with host context, row stays, retryable
import { planGalleryHostDeletes } from 'imgvault-shared/galleryHostDeletes.js';
import { deleteFilemoonFile } from './filemoonApi.js';
import { authorizeUdrop, deleteUdropFile } from './udropApi.js';
import {
  deleteTeraBoxFiles,
  listAllTeraBoxFiles,
  resolveTeraBoxFilePath,
} from './teraBoxApi.js';

/**
 * @param {Object} item - trashed media_items row
 * @param {Object} settings - { filemoonApiKey, udropKey1, udropKey2, teraboxCookie }
 * @param {Object} [deps] - injectable host functions (tests only)
 * @returns {Promise<{deleted:Array<{host:string,detail:string}>,released:Array<{host:string,detail:string}>,warnings:Array<{host:string,detail:string}>}>}
 */
export async function deleteGalleryHostCopies(item, settings = {}, deps = {}) {
  const {
    deleteFilemoonFile: doDeleteFilemoon = deleteFilemoonFile,
    authorizeUdrop: doAuthorizeUdrop = authorizeUdrop,
    deleteUdropFile: doDeleteUdrop = deleteUdropFile,
    resolveTeraBoxFilePath: doResolveTeraBoxPath = resolveTeraBoxFilePath,
    listAllTeraBoxFiles: doListAllTeraBoxFiles = listAllTeraBoxFiles,
    deleteTeraBoxFiles: doDeleteTeraBoxFiles = deleteTeraBoxFiles,
  } = deps;

  const plans = planGalleryHostDeletes(item);
  const deleted = [];
  const released = [];
  const warnings = [];

  for (const plan of plans) {
    if (plan.host === 'filemoon') {
      if (!plan.hasId) {
        warnings.push({
          host: 'filemoon',
          detail: `Filemoon copy (${plan.fileName || 'unnamed'}) has no filecode stored — delete it manually from the Filemoon dashboard.`,
        });
        continue;
      }
      const apiKey = String(settings?.filemoonApiKey || '').trim();
      if (!apiKey) {
        throw new Error(
          'Filemoon API key not configured (Settings) — item kept in trash so the filecode is not lost.'
        );
      }
      try {
        await doDeleteFilemoon(apiKey, plan.filecode);
      } catch (err) {
        throw new Error(
          `Gallery host delete failed on filemoon: ${err?.message || err}. Item kept in trash — fix the host issue and retry.`
        );
      }
      deleted.push({ host: 'filemoon', detail: `Filemoon file ${plan.filecode} deleted` });
    } else if (plan.host === 'udrop') {
      if (!plan.hasId) {
        warnings.push({
          host: 'udrop',
          detail: `U Drop copy (${plan.fileName || 'unnamed'}) has no file id stored — delete it manually from the uDrop dashboard.`,
        });
        continue;
      }
      const key1 = String(settings?.udropKey1 || '').trim();
      const key2 = String(settings?.udropKey2 || '').trim();
      if (!key1 || !key2) {
        throw new Error(
          'UDrop API keys not configured (Settings) — item kept in trash so the file id is not lost.'
        );
      }
      try {
        const auth = await doAuthorizeUdrop(key1, key2);
        await doDeleteUdrop(auth.access_token, auth.account_id, plan.fileId);
      } catch (err) {
        throw new Error(
          `Gallery host delete failed on udrop: ${err?.message || err}. Item kept in trash — fix the host issue and retry.`
        );
      }
      deleted.push({ host: 'udrop', detail: `U Drop file ${plan.fileId} deleted` });
    } else if (plan.host === 'terabox') {
      if (!plan.hasId) {
        warnings.push({
          host: 'terabox',
          detail: `TeraBox copy (${plan.fileName || 'unnamed'}) has no fs_id stored — delete it manually from TeraBox.`,
        });
        continue;
      }
      const cookie = String(settings?.teraboxCookie || '').trim();
      if (!cookie) {
        throw new Error(
          'No TeraBox cookie. Log in to TeraBox or set the cookie in Settings — item kept in trash so the fs_id is not lost.'
        );
      }
      try {
        // Fast path: most gallery uploads land in the root folder.
        let path = await doResolveTeraBoxPath(cookie, plan.fsId, plan.fileName);
        if (!path) {
          // Root miss: search RECURSIVELY — it throws on a real listing
          // failure, so a broken listing can never masquerade as "file
          // already gone" (same rule as the vault-blob delete).
          const all = await doListAllTeraBoxFiles(cookie);
          const hit =
            all.find((f) => String(f.fs_id) === String(plan.fsId)) ||
            (plan.fileName ? all.find((f) => f.server_filename === plan.fileName) : null);
          path = String(hit?.path || '');
        }
        if (!path) {
          // The listing is complete and the file is nowhere on the account:
          // already deleted (recycle bin cleared, manual delete, or an
          // upload that never finished). Release loudly instead of trapping
          // the row forever on a file that no longer exists.
          released.push({
            host: 'terabox',
            detail: `TeraBox fs_id ${plan.fsId} (${plan.fileName || 'unnamed'}) absent from the account listing — already deleted, no host cleanup needed`,
          });
          continue;
        }
        await doDeleteTeraBoxFiles(cookie, [path]);
        deleted.push({ host: 'terabox', detail: `TeraBox file ${path} deleted (moved to recycle bin)` });
      } catch (err) {
        throw new Error(
          `Gallery host delete failed on terabox: ${err?.message || err}. Item kept in trash — fix the host issue and retry.`
        );
      }
    }
  }

  return { deleted, released, warnings };
}
