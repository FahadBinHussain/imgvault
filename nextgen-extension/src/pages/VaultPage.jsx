/**
 * @fileoverview Secret Vault Page
 * @version 2.0.0
 */

import React, { useEffect, useMemo, useRef, useState, useCallback } from 'react';
import { useNavigate } from 'react-router-dom';
import { AnimatePresence, motion } from 'framer-motion';
import {
  EyeOff,
  KeyRound,
  LockKeyhole,
  UnlockKeyhole,
  RotateCcw,
  Link2,
  Image as ImageIcon,
  Video,
  Film,
  Trash2,
  Loader2,
  AlertTriangle,
} from 'lucide-react';
import { Button, Spinner, Toast, Modal } from '../components/UI';
import GalleryNavbar from '../components/GalleryNavbar';
import PremiumBackground from '../components/PremiumBackground';
import { useChromeMessage, useTrash, useCollections, useChromeStorage } from '../hooks/useChromeExtension';
import { useKeyboardShortcuts, SHORTCUTS } from '../hooks/useKeyboardShortcuts';
import UploadHostSelector, { reconcileSelectedHostKeys } from '../components/UploadHostSelector';
import {
  getStrictVideoProviderLink,
} from '../utils/videoProviderLinks';
import { getPreferredImageProviderLink } from '../utils/imageProviderLinks';
import { pickLinkPreviewImage, addFailedPreviewId, hasFailedPreviewId, removeFailedPreviewId } from '../utils/linkPreview';
import { LINK_PREVIEW_CACHE_RECHECK_MS, dispatchLinkPreviewRefresh, linkPreviewThumbKey, withLinkPreviewRetryGate, withLinkPreviewUrl } from '../utils/linkPreviewRefresh';
import {
  getMediaItemKind,
  getOverviewEntries,
  getTechnicalMetadataEntries,
  getVaultDisplayItem,
} from '@shared/mediaFieldRegistry.js';
import {
  IMAGE_UPLOAD_SERVICES,
  getConfiguredImageUploadServices,
  getConfiguredVideoUploadServices,
} from '../config/providerCatalog';
import MediaDetailModal from '../components/MediaDetailModal';
import {
  createVaultConfig,
  unwrapMasterKey,
  rewrapMasterKey,
  decryptMetadata,
} from '../utils/vaultCrypto.js';
import {
  getVaultMasterKey,
  setVaultMasterKey,
  clearVaultMasterKey,
  importMasterKeyFromB64,
} from '../utils/vaultSession.js';
import { requestVaultPreview, requestVaultImagePreview, getCachedVaultPreview, setVaultPreviewPaused, resolvePreviewCopies, decryptLegacyVaultBlob } from '../utils/vaultPreview.js';
import { deleteCachedThumb, getCachedThumb } from '../utils/thumbCache.js';
import { CachedImg } from '../components/CachedThumb';

const VAULT_CONFIG_KEY = 'secretVaultConfig';
const VAULT_SESSION_KEY = 'imgvault-vault-unlocked';

const bytesToHex = (bytes) =>
  Array.from(bytes).map((byte) => byte.toString(16).padStart(2, '0')).join('');

const hashVaultPasscode = async (passcode, salt) => {
  const data = new TextEncoder().encode(`${salt}:${passcode}`);
  const digest = await crypto.subtle.digest('SHA-256', data);
  return bytesToHex(new Uint8Array(digest));
};

const getLocalVaultConfig = () => new Promise((resolve) => {
  chrome.storage.local.get([VAULT_CONFIG_KEY], (result) => {
    resolve(result[VAULT_CONFIG_KEY] || null);
  });
});

const saveLocalVaultConfig = (config) => chrome.storage.local.set({ [VAULT_CONFIG_KEY]: config });

// Encrypted vault videos have no stored thumbnail — this card derives one via
// the vaultPreview util (streams the decrypted head through vault-range,
// middle-seek + black-frame retry) the first time it scrolls into view after
// unlock, then serves it from the IndexedDB thumb cache forever. Failed or
// still-deriving previews show the spinner / lock tile — never a fake frame.
// `paused` must be true while the detail modal is open: a derivation hammering
// vault-stream ranges competes with the player for terabox's fragile
// single-use dlink resolves and starves playback (2.12.75 regression fix).
function VaultEncryptedVideoThumb({ item, getStreamUrl, sendMessage, paused }) {
  const holderRef = useRef(null);
  const [visible, setVisible] = useState(false);
  const [url, setUrl] = useState(null);
  const [pending, setPending] = useState(false);
  const [failed, setFailed] = useState(false);

  useEffect(() => {
    const el = holderRef.current;
    if (!el || typeof IntersectionObserver === 'undefined') {
      setVisible(true);
      return undefined;
    }
    const io = new IntersectionObserver((entries) => {
      if (entries.some((entry) => entry.isIntersecting)) {
        setVisible(true);
        io.disconnect();
      }
    }, { rootMargin: '200px' });
    io.observe(el);
    return () => io.disconnect();
  }, []);

  useEffect(() => {
    if (!visible || paused) return undefined;
    let cancelled = false;
    (async () => {
      const cached = await getCachedVaultPreview(item, sendMessage);
      if (cancelled) return;
      if (cached) { setUrl(cached); return; }
      setPending(true);
      try {
        const next = await requestVaultPreview(item, { getStreamUrl, sendMessage });
        if (!cancelled) setUrl(next);
      } catch {
        if (!cancelled) setFailed(true);
      } finally {
        if (!cancelled) setPending(false);
      }
    })();
    return () => { cancelled = true; };
    // eslint-disable-next-line react-hooks/exhaustive-deps -- intentionally keyed on item.id + visibility; getStreamUrl/item are recreated per parent render and re-running would re-derive the preview
  }, [visible, paused, item.id]);

  if (url) {
    return (
      <div ref={holderRef} className="relative w-full aspect-video overflow-hidden" style={{ background: 'var(--color-base-200)' }}>
        <img src={url} alt={item.fileName || 'Vault video preview'} className="absolute inset-0 w-full h-full object-cover" />
        <div className="absolute inset-0 flex items-center justify-center pointer-events-none">
          <div style={{ background: 'oklch(from var(--color-base-100) l c h / 0.7)', backdropFilter: 'blur(8px)', borderRadius: '50%', padding: 12 }}>
            <svg width="36" height="36" viewBox="0 0 24 24" fill="oklch(from var(--color-base-content) l c h / 0.7)"><path d="M8 5v14l11-7z"/></svg>
          </div>
        </div>
        <LockKeyhole className="absolute top-2 right-2 h-4 w-4 opacity-80" style={{ color: 'var(--color-base-100)', filter: 'drop-shadow(0 1px 2px rgba(0,0,0,0.6))' }} />
      </div>
    );
  }

  if (pending) {
    return (
      <div ref={holderRef} className="w-full aspect-video flex flex-col items-center justify-center gap-2" style={{ background: 'var(--color-base-200)', color: 'oklch(from var(--color-base-content) l c h / 0.45)' }}>
        <Loader2 className="h-5 w-5 animate-spin" />
        <span className="text-[9px] uppercase tracking-wide">deriving preview</span>
      </div>
    );
  }

  return (
    <div ref={holderRef} className="relative w-full aspect-video flex items-center justify-center" style={{ background: 'var(--color-base-200)', color: 'oklch(from var(--color-base-content) l c h / 0.4)' }}>
      <LockKeyhole className="h-10 w-10" />
      {failed && (
        <span className="absolute bottom-1.5 left-0 right-0 text-center text-[9px] uppercase tracking-wide opacity-60" title="Preview failed — see console for the exact reason">
          preview unavailable
        </span>
      )}
    </div>
  );
}

// Encrypted vault IMAGES had no preview path at all until 2.19.33 — the grid
// showed a static lock for every non-video encrypted item. This card mirrors
// VaultEncryptedVideoThumb exactly (same states, same strings, same lazy
// IntersectionObserver start, same cache-first read) but derives through
// requestVaultImagePreview: whole-plaintext decrypt + canvas downscale. The
// thumbnail is object-contain, not object-cover — a photo must not be
// cropped to fit the card (the gallery image branch renders contain too).
function VaultEncryptedImageThumb({ item, sendMessage, paused }) {
  const holderRef = useRef(null);
  const [visible, setVisible] = useState(false);
  const [url, setUrl] = useState(null);
  const [pending, setPending] = useState(false);
  const [failed, setFailed] = useState(false);

  useEffect(() => {
    const el = holderRef.current;
    if (!el || typeof IntersectionObserver === 'undefined') {
      setVisible(true);
      return undefined;
    }
    const io = new IntersectionObserver((entries) => {
      if (entries.some((entry) => entry.isIntersecting)) {
        setVisible(true);
        io.disconnect();
      }
    }, { rootMargin: '200px' });
    io.observe(el);
    return () => io.disconnect();
  }, []);

  useEffect(() => {
    if (!visible || paused) return undefined;
    let cancelled = false;
    (async () => {
      const cached = await getCachedVaultPreview(item, sendMessage);
      if (cancelled) return;
      if (cached) { setUrl(cached); return; }
      setPending(true);
      try {
        const next = await requestVaultImagePreview(item, { sendMessage });
        if (!cancelled) setUrl(next);
      } catch {
        if (!cancelled) setFailed(true);
      } finally {
        if (!cancelled) setPending(false);
      }
    })();
    return () => { cancelled = true; };
    // eslint-disable-next-line react-hooks/exhaustive-deps -- intentionally keyed on item.id + visibility; item is recreated per parent render and re-running would re-derive the preview
  }, [visible, paused, item.id]);

  if (url) {
    return (
      <div ref={holderRef} className="relative w-full aspect-video overflow-hidden" style={{ background: 'var(--color-base-200)' }}>
        <img src={url} alt={item.fileName || 'Vault image preview'} className="absolute inset-0 w-full h-full object-contain" />
        <LockKeyhole className="absolute top-2 right-2 h-4 w-4 opacity-80" style={{ color: 'var(--color-base-100)', filter: 'drop-shadow(0 1px 2px rgba(0,0,0,0.6))' }} />
      </div>
    );
  }

  if (pending) {
    return (
      <div ref={holderRef} className="w-full aspect-video flex flex-col items-center justify-center gap-2" style={{ background: 'var(--color-base-200)', color: 'oklch(from var(--color-base-content) l c h / 0.45)' }}>
        <Loader2 className="h-5 w-5 animate-spin" />
        <span className="text-[9px] uppercase tracking-wide">deriving preview</span>
      </div>
    );
  }

  return (
    <div ref={holderRef} className="relative w-full aspect-video flex items-center justify-center" style={{ background: 'var(--color-base-200)', color: 'oklch(from var(--color-base-content) l c h / 0.4)' }}>
      <LockKeyhole className="h-10 w-10" />
      {failed && (
        <span className="absolute bottom-1.5 left-0 right-0 text-center text-[9px] uppercase tracking-wide opacity-60" title="Preview failed — see console for the exact reason">
          preview unavailable
        </span>
      )}
    </div>
  );
}

export default function VaultPage() {
  const navigate = useNavigate();
  const sendMessage = useChromeMessage();
  const { trashedImages, loading: trashLoading } = useTrash();
  const { collections, loading: collectionsLoading } = useCollections();
  const [defaultVideoSource] = useChromeStorage('defaultVideoSource', 'filemoon', 'sync');
  const [navbarHeight, setNavbarHeight] = useState(0);
  const [vaultConfig, setVaultConfig] = useState(null);
  const [configLoading, setConfigLoading] = useState(true);
  const [unlocked, setUnlocked] = useState(false);
  const [passcode, setPasscode] = useState('');
  const [confirmPasscode, setConfirmPasscode] = useState('');
  const [showChangePassword, setShowChangePassword] = useState(false);
  const [currentPassword, setCurrentPassword] = useState('');
  const [newPassword, setNewPassword] = useState('');
  const [confirmNewPassword, setConfirmNewPassword] = useState('');
  const [changePasswordError, setChangePasswordError] = useState('');
  const [changingPassword, setChangingPassword] = useState(false);
  const [authError, setAuthError] = useState('');
  const [vaultItems, setVaultItems] = useState([]);
  const [loading, setLoading] = useState(false);
  const [searchQuery, setSearchQuery] = useState('');
  const [selectedItem, setSelectedItem] = useState(null);
  const [activeTab, setActiveTab] = useState('noobs');
  const [loadedImages, setLoadedImages] = useState(new Set());
  // Link ids whose preview <img> errored this session — a dead hotlinked
  // og:image renders the clean Link2 placeholder instead of the browser's
  // broken-image icon. Session-only: the URL can come back, so failures
  // are never persisted.
  const [failedLinkPreviews, setFailedLinkPreviews] = useState(new Set());
  const [toast, setToast] = useState(null);
  const [readFallbacks, setReadFallbacks] = useState({}); // itemId -> {host, primaryHost, failures}
  const [isDraggingFiles, setIsDraggingFiles] = useState(false);
  const [restoringId, setRestoringId] = useState('');
  const [deletingId, setDeletingId] = useState('');
  const [showDeleteConfirm, setShowDeleteConfirm] = useState(false);
  const [showRestorePicker, setShowRestorePicker] = useState(false);
  const [restoreTargetHostKeysByKind, setRestoreTargetHostKeysByKind] = useChromeStorage('selectedRestoreHostKeysByKind', {}, 'local');
  const [legacyRestoreTargetHostKeys, setLegacyRestoreTargetHostKeys] = useChromeStorage('selectedRestoreHostKeys', [], 'local');
  const [hostSettings, setHostSettings] = useState(null);
  const [decryptedUrls, setDecryptedUrls] = useState({});
  const [streamFormat, setStreamFormat] = useState({}); // itemId -> { chunked, error? }
  const [streamResolving, setStreamResolving] = useState({}); // itemId -> bool (pre-resolving fresh dlinks)
  const [freshStreamCopies, setFreshStreamCopies] = useState({}); // itemId -> fresh copies with fresh:true

  // Vault media kind for LABELS (2.19.35): video and audio genuinely stream
  // (the SW serves decrypted bytes to a <video>/<audio> element), images do
  // not — an <img> just loads. The modal's loading/error labels must match
  // the element that will render: never say "stream" for an image. Same
  // classification renderVaultMedia uses to pick the element, factored here
  // so the label and the element can never disagree.
  const getVaultMediaKind = (item) => {
    const isAudio = Boolean(item?.isAudio || item?._decryptedMeta?.isAudio || item?._decryptedMeta?.kind === 'audio' || String(item?.encryptedMimeType || '').startsWith('audio/'));
    if (isAudio) return 'audio';
    const isVideo = Boolean(item?.isVideo || item?._decryptedMeta?.isVideo || String(item?.encryptedMimeType || '').startsWith('video/'));
    return isVideo ? 'video' : 'image';
  };

  // Pre-resolve fresh signed download URLs for a chunked item BEFORE the video
  // element mounts. TeraBox's dlink resolve (hidden-tab jsToken + full root
  // folder list + filemetas) can take 30s+ — it must NEVER run inside the SW's
  // per-Range hot path (8s budget → "fresh URL resolve timed out" → 502 →
  // MEDIA_ELEMENT_ERROR). Runs once here with a visible state, and the fresh
  // URLs ride along in the stream query so the SW skips resolving entirely.
  const ensureStreamResolved = async (item) => {
    if (!item?.encryptedBlobUrl || !item?.id) return null;
    if (streamResolving[item.id] || freshStreamCopies[item.id]) return freshStreamCopies[item.id] || null;
    setStreamResolving((prev) => ({ ...prev, [item.id]: true }));
    try {
      const copies = Array.isArray(item.encryptedBlobHosts) && item.encryptedBlobHosts.length > 0
        ? item.encryptedBlobHosts
        : [{ host: item.vaultHost || 'udrop', encryptedBlobUrl: item.encryptedBlobUrl, encryptedBlobFileId: item.encryptedBlobFileId || '' }];
      const res = await sendMessage('vaultResolveStreamUrls', {
        id: item.id,
        copies,
        fileName: item.encryptedFileName || '',
      });
      if (!res?.copies || !Array.isArray(res.copies) || res.copies.length === 0) {
        // This message surfaces as the detail text under the modal error
        // heading — an image must never read "stream link" (2.19.35).
        throw new Error(getVaultMediaKind(item) === 'image' ? 'Failed to resolve image link' : 'Failed to resolve stream link');
      }
      setFreshStreamCopies((prev) => ({ ...prev, [item.id]: res.copies }));
      return res.copies;
    } catch (e) {
      console.warn('[Vault] stream resolve failed:', e.message);
      setStreamFormat((prev) => ({ ...prev, [item.id]: { chunked: true, error: e.message } }));
      return null;
    } finally {
      setStreamResolving((prev) => ({ ...prev, [item.id]: false }));
    }
  };

  // Build the streaming URL for an encrypted item. The SW serves the DECRYPTED
  // media over HTTP Range requests (decrypts only the chunks covering the
  // requested byte range), so playback/seek never needs the full blob.
  //
  // Everything the SW needs (host copies, mime, file id) is embedded in the
  // query string so the stream handler does NOT hit the Neon DB on every video
  // Range request (a DB round-trip per request is what made it "load forever").
  const getVaultStreamUrl = (item, copiesOverride) => {
    if (!item?.encryptedBlobUrl || !item?.id) return '';
    const fresh = Array.isArray(copiesOverride) && copiesOverride.length > 0 ? copiesOverride : freshStreamCopies[item.id];
    const copies = Array.isArray(fresh) && fresh.length > 0
      ? fresh
      : (Array.isArray(item.encryptedBlobHosts) && item.encryptedBlobHosts.length > 0
        ? item.encryptedBlobHosts
        : [{ host: item.vaultHost || 'udrop', encryptedBlobUrl: item.encryptedBlobUrl, encryptedBlobFileId: item.encryptedBlobFileId || '' }]);
    const q = new URLSearchParams({
      mime: item.encryptedMimeType || 'application/octet-stream',
      name: item.encryptedFileName || '',
      copies: JSON.stringify(copies),
    });
    return chrome.runtime.getURL(`vault-stream/${encodeURIComponent(item.id)}?${q.toString()}`);
  };

  const isEncryptedVideoItem = (item) => Boolean(item?.encryptedBlobUrl) && getMediaItemKind(item) === 'video';
  const isEncryptedImageItem = (item) => Boolean(item?.encryptedBlobUrl) && getMediaItemKind(item) === 'image';

  // Stream URL for grid previews: resolve fresh host URLs first (terabox
  // resolve is slow — page-side, once per item), then build the same
  // vault-stream URL the detail player uses. State lags, so the resolve's
  // return value is passed straight through instead of reading state.
  // The IVG1 chunked layout is PROBED first: a legacy single-shot blob served
  // through vault-stream triggers a FULL decrypt of the whole blob in the SW
  // (background.js legacy branch) — that memory blow-up kills the worker,
  // wipes vaultMasterKey, and 403s every vault stream (2.12.75 fix).
  const getPreviewStreamUrl = async (item) => {
    // Resolve ONLY the copies the preview will read (udrop when present —
    // seconds not minutes). Deliberately NOT ensureStreamResolved: that
    // resolves every copy (slow terabox dlink for reads we skip) and caches
    // consumed dlinks into the modal's state.
    const copies = await resolvePreviewCopies(item, sendMessage);
    if (!copies) return '';
    const probe = await sendMessage('vaultProbeBlobFormat', {
      id: item.id,
      url: copies[0]?.encryptedBlobUrl || item.encryptedBlobUrl,
      fileId: copies[0]?.encryptedBlobFileId || item.encryptedBlobFileId || '',
      chunks: item.encryptedBlobChunks || [],
      vaultHost: copies[0]?.host || item.vaultHost || 'udrop',
      hostCopies: copies,
    });
    if (!probe?.chunked) {
      throw new Error('legacy (non-chunked) blob — grid preview skipped to avoid full-blob decrypt');
    }
    return getVaultStreamUrl(item, copies);
  };

  const [warmProgress, setWarmProgress] = useState(null); // { done, total, failed } | null
  const warmAbortRef = useRef(false);
  // Warm loop must yield while the detail modal plays a video (2.12.75): the
  // loop closure can't see fresh state, so mirror selectedItem in a ref.
  const modalOpenRef = useRef(false);
  useEffect(() => {
    modalOpenRef.current = Boolean(selectedItem);
    setVaultPreviewPaused(Boolean(selectedItem));
  }, [selectedItem]);

  const warmAllPreviews = async () => {
    if (warmProgress) {
      warmAbortRef.current = true;
      return;
    }
    const targets = filteredItems.filter((item) => isEncryptedVideoItem(item) || isEncryptedImageItem(item));
    const uncached = [];
    for (const item of targets) {
      if (!(await getCachedVaultPreview(item, sendMessage))) uncached.push(item);
    }
    if (uncached.length === 0) {
      showToast('All previews are already cached.', 'info');
      return;
    }
    setWarmProgress({ done: 0, total: uncached.length, failed: 0 });
    let failed = 0;
    for (const item of uncached) {
      if (warmAbortRef.current) break;
      while (modalOpenRef.current && !warmAbortRef.current) {
        await new Promise((r) => setTimeout(r, 500));
      }
      if (warmAbortRef.current) break;
      try {
        if (isEncryptedImageItem(item)) {
          await requestVaultImagePreview(item, { sendMessage });
        } else {
          await requestVaultPreview(item, { getStreamUrl: getPreviewStreamUrl, sendMessage });
        }
      } catch {
        failed += 1;
      }
      setWarmProgress((prev) => (prev ? { ...prev, done: prev.done + 1, failed } : prev));
    }
    warmAbortRef.current = false;
    setWarmProgress(null);
  };

  // Decrypt blob on demand when an encrypted item is selected. Legacy
  // single-shot (non-IVG1) blobs need a full decrypt; chunked IVG1 blobs are
  // streamed by the SW endpoint instead.
  useEffect(() => {
    setDecryptedUrls((prev) => { Object.values(prev).forEach(URL.revokeObjectURL); return {}; });
    if (!selectedItem?.encryptedBlobUrl || !selectedItem?.id) return;
    const masterKey = getVaultMasterKey();
    if (!masterKey) return;
    let cancelled = false;
    (async () => {
      try {
        // Pre-resolve fresh signed dlinks FIRST so both the blob-format probe
        // and every stream Range read use a valid URL. terabox's resolve is slow
        // (hidden-tab jsToken + full root folder list + filemetas, up to 30s+)
        // — it must run here once with a visible state, never in the SW hot path.
        setStreamFormat((prev) => ({ ...prev, [selectedItem.id]: { chunked: true } }));
        const freshCopies = await ensureStreamResolved(selectedItem);
        if (cancelled) return;
        // Chunked (IVG1) blobs stream via the SW endpoint — no full decrypt
        // needed here. Only legacy single-shot blobs require full decryption.
        const probeCopies = Array.isArray(freshCopies) && freshCopies.length > 0 ? freshCopies : null;
        const probe = await sendMessage('vaultProbeBlobFormat', {
          id: selectedItem.id,
          url: (freshCopies?.[0]?.encryptedBlobUrl) || selectedItem.encryptedBlobUrl,
          fileId: (freshCopies?.[0]?.encryptedBlobFileId) || selectedItem.encryptedBlobFileId || '',
          chunks: selectedItem.encryptedBlobChunks || [],
          vaultHost: (freshCopies?.[0]?.host) || selectedItem.vaultHost || 'udrop',
          hostCopies: probeCopies,
        });
        if (cancelled) return;
        if (probe?.chunked) {
          // streamed via chrome-extension://vault-stream URL — no full decrypt
          setStreamFormat((prev) => ({ ...prev, [selectedItem.id]: { chunked: true } }));
          return;
        }
        setStreamFormat((prev) => ({ ...prev, [selectedItem.id]: { chunked: false } }));
        const blob = await decryptLegacyVaultBlob(sendMessage, {
          id: selectedItem.id,
          url: (freshCopies?.[0]?.encryptedBlobUrl) || selectedItem.encryptedBlobUrl,
          fileId: (freshCopies?.[0]?.encryptedBlobFileId) || selectedItem.encryptedBlobFileId || '',
          chunks: selectedItem.encryptedBlobChunks || [],
          mimeType: selectedItem.encryptedMimeType || 'application/octet-stream',
          vaultHost: (freshCopies?.[0]?.host) || selectedItem.vaultHost || 'udrop',
          hostCopies: probeCopies,
        });
        if (cancelled) return;
        const url = URL.createObjectURL(blob);
        if (!cancelled) setDecryptedUrls((prev) => ({ ...prev, [selectedItem.id]: url }));
      } catch (e) {
        console.warn('[Vault] decrypt blob failed:', e.message);
      }
    })();
    return () => { cancelled = true; };
    // eslint-disable-next-line react-hooks/exhaustive-deps -- intentionally keyed on selected item id/url; ensureStreamResolved is recreated every render and selectedItem identity changes on vault reloads, either would re-run the expensive probe/decrypt
  }, [selectedItem?.id, selectedItem?.encryptedBlobUrl]);

  // Revoke object URLs on lock.
  useEffect(() => {
    return () => { Object.values(decryptedUrls).forEach(URL.revokeObjectURL); };
    // eslint-disable-next-line react-hooks/exhaustive-deps -- unmount-only cleanup; adding decryptedUrls would revoke live object URLs on every change
  }, []);

  const showToast = (message, type = 'info', duration = 3000) => {
    setToast({ message, type });
    if (duration > 0) {
      setTimeout(() => setToast(null), duration);
    }
  };

  // The SW broadcasts once per item+host when a read had to roll off the
  // primary encrypted copy. That is a fallback, so it gets a toast plus a
  // persistent banner on the item — never a silent normal-looking read.
  const readToastRef = useRef(showToast);
  readToastRef.current = showToast;
  useEffect(() => {
    const onMessage = (message) => {
      if (message?.type !== 'vaultReadFallback' || !message.itemId) return;
      setReadFallbacks((prev) => ({ ...prev, [message.itemId]: message }));
      readToastRef.current(
        `Served from ${String(message.host || '').toUpperCase()} — the primary ${String(message.primaryHost || '').toUpperCase()} copy failed`,
        'warning',
        8000
      );
    };
    chrome.runtime.onMessage.addListener(onMessage);
    return () => chrome.runtime.onMessage.removeListener(onMessage);
  }, []);

  // Dropping files on the vault page hands them to the gallery upload modal
  // with "Upload to Secret Vault" already on; the modal owns the passcode gate.
  // Refs keep the window listeners from re-registering on every drag render.
  const dropToastRef = useRef(showToast);
  dropToastRef.current = showToast;
  const dropVaultConfigRef = useRef({ loading: configLoading, config: vaultConfig });
  dropVaultConfigRef.current = { loading: configLoading, config: vaultConfig };

  useEffect(() => {
    let dragDepth = 0;
    const hasFiles = (event) => Array.from(event.dataTransfer?.types || []).includes('Files');
    const isSupportedDropFile = (file) => {
      if (!file) return false;
      if (file.type?.startsWith('image/') || file.type?.startsWith('video/')) return true;
      return /\.(png|jpe?g|gif|webp|avif|bmp|svg|mp4|webm|avi|mov|mkv|m4v)$/i.test(file.name || '');
    };

    const handleDragEnter = (event) => {
      if (!hasFiles(event)) return;
      event.preventDefault();
      dragDepth += 1;
      setIsDraggingFiles(true);
    };

    const handleDragOver = (event) => {
      if (!hasFiles(event)) return;
      event.preventDefault();
    };

    const handleDragLeave = () => {
      dragDepth = Math.max(0, dragDepth - 1);
      if (dragDepth === 0) setIsDraggingFiles(false);
    };

    const handleDrop = (event) => {
      if (!hasFiles(event)) return;
      event.preventDefault();
      dragDepth = 0;
      setIsDraggingFiles(false);

      const files = Array.from(event.dataTransfer?.files || []).filter(isSupportedDropFile);
      if (files.length === 0) {
        dropToastRef.current('Drop image or video files to add them to the Secret Vault.', 'error', 3500);
        return;
      }
      const { loading: configLoadingNow, config: vaultConfigNow } = dropVaultConfigRef.current;
      if (!configLoadingNow && !vaultConfigNow) {
        dropToastRef.current('Create the Secret Vault before uploading into it.', 'warning', 4000);
        return;
      }

      navigate('/gallery', {
        state: { autoOpenUpload: true, uploadToVault: true, droppedUploadFiles: files },
      });
    };

    window.addEventListener('dragenter', handleDragEnter);
    window.addEventListener('dragover', handleDragOver);
    window.addEventListener('dragleave', handleDragLeave);
    window.addEventListener('drop', handleDrop);

    return () => {
      window.removeEventListener('dragenter', handleDragEnter);
      window.removeEventListener('dragover', handleDragOver);
      window.removeEventListener('dragleave', handleDragLeave);
      window.removeEventListener('drop', handleDrop);
    };
  }, [navigate]);

  // eslint-disable-next-line react-hooks/exhaustive-deps -- loadVaultItems is intentionally recreated per render; the unlock effect runs only on unlock state and the storage listener reads it via loadVaultItemsRef
  const loadVaultItems = async () => {
    if (!unlocked) return;
    setLoading(true);
    try {
      const items = await sendMessage('getVaultImages');
      // Decrypt metadata for encrypted items so the grid can show titles/tags.
      // Blob content stays encrypted until the detail view decrypts on demand.
      const masterKey = getVaultMasterKey();
      const enriched = await Promise.all(
        (items || []).map(async (item) => {
          if (item.encryptedMetadata && masterKey) {
            try {
              const meta = await decryptMetadata(masterKey, item.encryptedMetadata);
              return { ...item, _decryptedMeta: meta };
            } catch (e) {
              console.warn('[Vault] metadata decrypt failed for', item.id, e.message);
              return item;
            }
          }
          return item;
        })
      );
      setVaultItems(enriched);
    } catch (error) {
      showToast(`Failed to load Secret Vault: ${error.message || String(error)}`, 'error', 5000);
      setVaultItems([]);
    } finally {
      setLoading(false);
    }
  };

  useEffect(() => {
    let cancelled = false;

    const loadVaultConfig = async () => {
      setConfigLoading(true);
      const localConfig = await getLocalVaultConfig();
      let remoteConfig = null;

      try {
        remoteConfig = await sendMessage('getVaultConfig');
      } catch (error) {
        console.warn('Could not load synced vault config:', error);
      }

      const config = remoteConfig || localConfig || null;

      if (remoteConfig && localConfig?.passHash !== remoteConfig.passHash) {
        await saveLocalVaultConfig(remoteConfig);
      } else if (!remoteConfig && localConfig) {
        try {
          await sendMessage('saveVaultConfig', { config: localConfig });
        } catch (error) {
          console.warn('Could not migrate local vault config to backend:', error);
        }
      }

      if (!cancelled) {
        setVaultConfig(config);
      }

      if (config && !cancelled) {
        try {
          const session = JSON.parse(sessionStorage.getItem(VAULT_SESSION_KEY) || '{}');
          let unlocked = session?.passHash === config.passHash;
          if (unlocked) {
            // Rehydrate the master key so encrypted operations (decrypt preview,
            // restore, move-to-vault) actually work. The SW and page both lose
            // their in-memory key on an MV3 idle restart; without this the page
            // looked "unlocked" but restore silently ran the legacy flag-only
            // path (no real re-upload) — a real data-availability bug.
            if (session.keyB64) {
              try {
                await importMasterKeyFromB64(session.keyB64);
                await sendMessage('vaultSetMasterKey', { keyB64: session.keyB64 });
              } catch (err) {
                console.warn('[Vault] Could not rehydrate master key from session:', err.message);
              }
            }
          } else {
            // No valid session in THIS tab (fresh tab, closed tab, or an unlock
            // done elsewhere — the upload dialog's lock screen lives in
            // gallery.html, a separate document, and sessionStorage never crosses
            // tabs). The service worker is the ONLY unlock state shared by every
            // page, so trust it: if the SW already holds the master key this page
            // is unlocked too. Same hydration as the session branch, and the
            // entry is written so this tab's later reloads stay instant.
            try {
              const status = await sendMessage('getVaultStatus');
              if (status?.unlocked) {
                const res = await sendMessage('vaultGetMasterKey');
                if (res?.keyB64) {
                  await importMasterKeyFromB64(res.keyB64);
                  await sendMessage('vaultSetMasterKey', { keyB64: res.keyB64 });
                  sessionStorage.setItem(
                    VAULT_SESSION_KEY,
                    JSON.stringify({ passHash: config.passHash, unlockedAt: Date.now(), keyB64: res.keyB64 })
                  );
                  unlocked = true;
                }
              }
            } catch (err) {
              console.warn('[Vault] Could not hydrate unlock from the service worker:', err.message);
            }
          }
          setUnlocked(unlocked);
        } catch (_) {
          setUnlocked(false);
        }
      }

      if (!cancelled) {
        setConfigLoading(false);
      }
    };

    loadVaultConfig();

    return () => {
      cancelled = true;
    };
  }, [sendMessage]);

  const loadVaultItemsRef = useRef(loadVaultItems);

  useEffect(() => {
    loadVaultItemsRef.current = loadVaultItems;
  }, [loadVaultItems]);

  useEffect(() => {
    loadVaultItems();
    // eslint-disable-next-line react-hooks/exhaustive-deps -- intentionally runs only when unlock state changes; loadVaultItems is recreated every render so listing it would reload on every render
  }, [unlocked]);

  useEffect(() => {
    if (!unlocked || !chrome.storage.session) return undefined;

    const handler = (changes, areaName) => {
      if (areaName === 'session' && changes.imgvaultVaultMembershipChangedAt) {
        loadVaultItemsRef.current();
      }
    };

    chrome.storage.session.onChanged.addListener(handler);
    return () => chrome.storage.session.onChanged.removeListener(handler);
  }, [unlocked]);

  const filteredItems = useMemo(() => {
    const query = searchQuery.trim().toLowerCase();
    if (!query) return vaultItems;
    return vaultItems.filter((item) => {
      const meta = item._decryptedMeta || {};
      return (
        (item.pageTitle || meta.pageTitle || '').toLowerCase().includes(query) ||
        (item.description || meta.description || '').toLowerCase().includes(query) ||
        (item.fileName || meta.fileName || item.encryptedFileName || '').toLowerCase().includes(query) ||
        (item.sourcePageUrl || meta.sourcePageUrl || '').toLowerCase().includes(query) ||
        (item.linkUrl || meta.linkUrl || '').toLowerCase().includes(query) ||
        (item.tags || meta.tags || []).some((tag) => String(tag).toLowerCase().includes(query))
      );
    });
  }, [searchQuery, vaultItems]);

  const isLinkItem = (item) => getMediaItemKind(item) === 'link';

  const getPreviewUrl = (item) => (
    item?.linkPreviewImageUrl ||
    getPreferredImageProviderLink(item, 'imgbb', 'url') ||
    getPreferredImageProviderLink(item, 'imgbb', 'thumbnailUrl') ||
    item?.sourceImageUrl ||
    item?.imgbbThumbUrl ||
    ''
  );

  const getVideoDirectUrl = (item) => (
    getStrictVideoProviderLink(item, defaultVideoSource, 'directUrl')
  );

  const getVideoWatchUrl = (item) => (
    getStrictVideoProviderLink(item, defaultVideoSource, 'watchUrl')
  );

  // The preview chain lives in utils/linkPreview.js: a stored og:image is a
  // hotlink that rots, and a 16px favicon is never a full-card preview.
  const getLinkPreviewImage = (item) => pickLinkPreviewImage(item);

  const getVideoPosterUrl = (item) => {
    const isLikelyVideoUrl = (url) => typeof url === 'string' && /\.(mp4|webm|mov|m4v|mkv|avi|ogv)(?:[?#].*)?$/i.test(url.trim());
    const videoThumb = getStrictVideoProviderLink(item, defaultVideoSource, 'thumbnailUrl');
    return isLikelyVideoUrl(videoThumb) ? '' : videoThumb;
  };

  const getKind = (item) => {
    const kind = getMediaItemKind(item);
    if (kind === 'link') return 'Link';
    if (kind === 'audio') return 'Song';
    if (kind === 'video') return 'Video';
    return 'Image';
  };

  const closeItemModal = () => {
    setSelectedItem(null);
    setActiveTab('noobs');
  };

  const closeChangePasswordModal = () => {
    if (changingPassword) return;
    setShowChangePassword(false);
    setCurrentPassword('');
    setNewPassword('');
    setConfirmNewPassword('');
    setChangePasswordError('');
  };

  const openItemModal = (item) => {
    setSelectedItem(item);
    setActiveTab('noobs');
  };

  // Keyboard navigation for the detail modal (mirrors gallery)
  const navigateToNextItem = () => {
    if (!selectedItem || filteredItems.length === 0) return;
    const currentIndex = filteredItems.findIndex((item) => item.id === selectedItem.id);
    if (currentIndex === -1 || currentIndex === filteredItems.length - 1) return;
    openItemModal(filteredItems[currentIndex + 1]);
  };

  const navigateToPreviousItem = () => {
    if (!selectedItem || filteredItems.length === 0) return;
    const currentIndex = filteredItems.findIndex((item) => item.id === selectedItem.id);
    if (currentIndex <= 0) return;
    openItemModal(filteredItems[currentIndex - 1]);
  };

  useKeyboardShortcuts({
    [SHORTCUTS.ARROW_RIGHT]: navigateToNextItem,
    [SHORTCUTS.ARROW_LEFT]: navigateToPreviousItem,
    [SHORTCUTS.ESCAPE]: () => {
      if (selectedItem) closeItemModal();
    },
    [SHORTCUTS.DELETE]: () => {
      if (selectedItem && !showDeleteConfirm) setShowDeleteConfirm(true);
    },
  });

  const handleMediaLoad = (id) => {
    setLoadedImages((prev) => {
      const next = new Set(prev);
      next.add(id);
      return next;
    });
  };

  // Apply a healed preview to local state (grid + open modal) so the card
  // shows the fresh URL immediately, no reload needed. The worker already
  // stored it and deleted the retry gate; this mirrors both locally.
  const applyLinkPreviewUpdate = (id, freshUrl) => {
    setVaultItems((prev) => prev.map((x) => (x.id === id ? withLinkPreviewUrl(x, freshUrl) : x)));
    setSelectedItem((prev) => (prev?.id === id ? withLinkPreviewUrl(prev, freshUrl) : prev));
  };

  const applyLinkPreviewRetryGate = (id, retryAt) => {
    setVaultItems((prev) => prev.map((x) => (x.id === id ? withLinkPreviewRetryGate(x, retryAt) : x)));
    setSelectedItem((prev) => (prev?.id === id ? withLinkPreviewRetryGate(prev, retryAt) : prev));
  };

  // Self-healing link preview (2.19.38). A preview img errored — but the
  // error alone does not mean the preview is gone:
  //   - the failed src is a blob: URL -> the CACHED copy itself is
  //     undecodable: prune it (or the next mount re-serves the same bad
  //     blob), mark failed, dispatch the refresh.
  //   - the failed src is remote and a cached copy exists -> CachedImg
  //     starts on the remote URL and swaps to the blob once its lookup
  //     lands, so the error may have fired before the swap: wait, then
  //     re-check — if the blob was corrupt, getThumbUrl pruned it by
  //     then and the card is genuinely without a preview.
  //   - otherwise -> mark failed (the 2.19.37 placeholder) and dispatch
  //     ONE background refresh for the item. The dispatch helper enforces
  //     the once-per-session claim and the stored retry gate.
  const handleLinkPreviewError = async (item, failedSrc = '') => {
    if (!item?.id) return;
    const thumbKey = linkPreviewThumbKey(item.id);
    const failedUrl = getLinkPreviewImage(item);
    const markFailedAndRefresh = async () => {
      setFailedLinkPreviews((prev) => addFailedPreviewId(prev, item.id));
      await dispatchLinkPreviewRefresh({
        item,
        failedUrl,
        sendMessage,
        onUpdated: (freshUrl) => {
          applyLinkPreviewUpdate(item.id, freshUrl);
          setFailedLinkPreviews((prev) => removeFailedPreviewId(prev, item.id));
        },
        onGated: (retryAt) => applyLinkPreviewRetryGate(item.id, retryAt),
      });
    };
    if (typeof failedSrc === 'string' && failedSrc.startsWith('blob:')) {
      deleteCachedThumb(thumbKey).catch(() => {});
      await markFailedAndRefresh();
      return;
    }
    let cached = null;
    try { cached = await getCachedThumb(thumbKey); } catch { cached = null; }
    if (cached) {
      setTimeout(async () => {
        let still = null;
        try { still = await getCachedThumb(thumbKey); } catch { still = null; }
        if (!still) await markFailedAndRefresh();
      }, LINK_PREVIEW_CACHE_RECHECK_MS);
      return;
    }
    await markFailedAndRefresh();
  };

  const groupItemsByDate = (items) => {
    const groups = {};
    items.forEach((item) => {
      const rawDate = item.vaultedAt || item.internalAddedTimestamp || item.creationDate || item.createdAt;
      const date = rawDate ? new Date(rawDate) : new Date();
      const today = new Date();
      const yesterday = new Date(today);
      yesterday.setDate(yesterday.getDate() - 1);

      let dateKey;
      if (date.toDateString() === today.toDateString()) {
        dateKey = 'Today';
      } else if (date.toDateString() === yesterday.toDateString()) {
        dateKey = 'Yesterday';
      } else {
        dateKey = date.toLocaleDateString();
      }

      if (!groups[dateKey]) groups[dateKey] = [];
      groups[dateKey].push(item);
    });
    return groups;
  };

  const groupedItems = useMemo(() => groupItemsByDate(filteredItems), [filteredItems]);

  const createVault = async (event) => {
    event.preventDefault();
    setAuthError('');

    if (passcode.length < 4) {
      setAuthError('Use at least 4 characters.');
      return;
    }
    if (passcode !== confirmPasscode) {
      setAuthError('Passcodes do not match.');
      return;
    }

    const config = await createVaultConfig(passcode);

    await saveLocalVaultConfig(config);
    try {
      await sendMessage('saveVaultConfig', { config });
    } catch (error) {
      console.warn('Could not sync vault config to backend:', error);
      showToast('Vault created locally, but backend sync failed. Check your database settings.', 'warning', 6000);
    }
    // Push the master key to the SW so encrypted uploads work from this session.
    await unlockWithPasscode(passcode, config);
    setVaultConfig(config);
    setUnlocked(true);
    setPasscode('');
    setConfirmPasscode('');
  };

  const unlockWithPasscode = async (passcode, config) => {
    try {
      let effectiveConfig = config;
      let masterKey;
      try {
        masterKey = await unwrapMasterKey(config, passcode);
      } catch (e) {
        // Legacy vault (salt+passHash only, no wrapped key) → upgrade by
        // generating a master key + wrapper under the same passcode.
        const upgraded = await createVaultConfig(passcode);
        effectiveConfig = {
          ...config,
          kdfSalt: upgraded.kdfSalt,
          kdfIterations: upgraded.kdfIterations,
          wrappedMasterKey: upgraded.wrappedMasterKey,
          vaultVersion: upgraded.vaultVersion,
        };
        masterKey = await unwrapMasterKey(effectiveConfig, passcode);
        try {
          await sendMessage('saveVaultConfig', { config: effectiveConfig });
        } catch (_) {}
        await saveLocalVaultConfig(effectiveConfig);
      }
      setVaultMasterKey(masterKey);
      const raw = new Uint8Array(await crypto.subtle.exportKey('raw', masterKey));
      const keyB64 = btoa(String.fromCharCode(...raw));
      await sendMessage('vaultSetMasterKey', { keyB64 });
      // Persist the raw key alongside the pass hash so a page reload or MV3
      // service-worker restart (which wipes both in-memory keys) can rehydrate
      // them from this tab's sessionStorage on the next visit. tab-scoped,
      // cleared on tab close.
      sessionStorage.setItem(
        VAULT_SESSION_KEY,
        JSON.stringify({ passHash: effectiveConfig.passHash, unlockedAt: Date.now(), keyB64 })
      );
      return true;
    } catch (error) {
      console.warn('Vault master key not available for encryption:', error.message);
      return false;
    }
  };

  const unlockVault = async (event) => {
    event.preventDefault();
    setAuthError('');

    if (!vaultConfig) return;
    const passHash = await hashVaultPasscode(passcode, vaultConfig.salt);
    if (passHash !== vaultConfig.passHash) {
      setAuthError('Wrong passcode.');
      return;
    }

    await unlockWithPasscode(passcode, vaultConfig);
    setUnlocked(true);
    setPasscode('');
  };

  const changeVaultPassword = async (event) => {
    event.preventDefault();
    setChangePasswordError('');

    if (!vaultConfig || changingPassword) return;

    const currentHash = await hashVaultPasscode(currentPassword, vaultConfig.salt);
    if (currentHash !== vaultConfig.passHash) {
      setChangePasswordError('Current password is wrong.');
      return;
    }

    if (newPassword.length < 4) {
      setChangePasswordError('Use at least 4 characters.');
      return;
    }

    if (newPassword !== confirmNewPassword) {
      setChangePasswordError('New passwords do not match.');
      return;
    }

    setChangingPassword(true);
    try {
      const config = await rewrapMasterKey(vaultConfig, currentPassword, newPassword);

      await sendMessage('saveVaultConfig', { config });
      await saveLocalVaultConfig(config);
      await unlockWithPasscode(newPassword, config);
      setVaultConfig(config);
      setShowChangePassword(false);
      setCurrentPassword('');
      setNewPassword('');
      setConfirmNewPassword('');
      showToast('Vault password changed.', 'success', 3000);
    } catch (error) {
      setChangePasswordError(error.message || 'Failed to change password. Check your database settings and try again.');
    } finally {
      setChangingPassword(false);
    }
  };

  const lockVault = () => {
    sessionStorage.removeItem(VAULT_SESSION_KEY);
    clearVaultMasterKey();
    sendMessage('vaultClearMasterKey').catch(() => {});
    Object.values(decryptedUrls).forEach(URL.revokeObjectURL);
    setDecryptedUrls({});
    setUnlocked(false);
    setSelectedItem(null);
    setVaultItems([]);
    setReadFallbacks({});
    closeChangePasswordModal();
  };

  const restoreItem = async (item) => {
    if (!item?.id || restoringId) return;
    // Load host settings for the picker (video + image keys from merged settings).
    try {
      const video = await sendMessage('getVideoHostSettings');
      const image = await chrome.storage.sync.get(IMAGE_UPLOAD_SERVICES.flatMap((service) => service.apiKeyFields || []));
      setHostSettings({ ...video, ...image });
    } catch (_) {
      // keep previous settings
    }
    // Show the host target picker first (like the upload modal), then confirm.
    setShowRestorePicker(true);
  };

  const handleRestoreConfirm = async () => {
    if (!selectedItem?.id || restoringId) return;
    setRestoringId(selectedItem.id);
    setShowRestorePicker(false);
    try {
      await sendMessage('restoreFromVault', {
        id: selectedItem.id,
        targetHostKeys: reconciledRestoreHostKeys,
      });
      // The item left the vault — its derived preview belongs to the vault
      // view, and the restored gallery card has its own provider thumbnail.
      // The server-side copy is dropped by the SW; clear the local one too.
      deleteCachedThumb(`vault-preview-${selectedItem.id}`).catch(() => {});
      setVaultItems((prev) => prev.filter((entry) => entry.id !== selectedItem.id));
      setSelectedItem(null);
      showToast('Restored to Gallery.', 'success', 3000);
    } catch (error) {
      showToast(`Restore failed: ${error.message || String(error)}`, 'error', 5000);
    } finally {
      setRestoringId('');
    }
  };

  // Configured restore target services for the selected item kind (video hosts
  // vs image hosts), reconciled so the picker mirrors the upload modal.
  // songs ride the video hosts, so they restore into the video hosts too.
  const restoreItemIsVideo = Boolean(
    selectedItem?.isVideo ||
    selectedItem?.isAudio ||
    selectedItem?._decryptedMeta?.isVideo ||
    selectedItem?._decryptedMeta?.isAudio ||
    String(selectedItem?.encryptedMimeType || selectedItem?.fileType || '').startsWith('video/') ||
    String(selectedItem?.encryptedMimeType || selectedItem?.fileType || '').startsWith('audio/')
  );
  // eslint-disable-next-line react-hooks/exhaustive-deps -- restoreConfiguredServices is intentionally recomputed per render from hostSettings/kind; its consumers already list it as a dep
  const restoreConfiguredServices = hostSettings
    ? (restoreItemIsVideo
        ? getConfiguredVideoUploadServices(hostSettings)
        : getConfiguredImageUploadServices(hostSettings))
    : [];

  const rawRestoreTargetKeys = useMemo(() => {
    const kind = restoreItemIsVideo ? 'video' : 'image';
    const fromKind = restoreTargetHostKeysByKind?.[kind];
    if (Array.isArray(fromKind) && fromKind.length > 0) {
      return fromKind;
    }
    if (Array.isArray(legacyRestoreTargetHostKeys) && legacyRestoreTargetHostKeys.length > 0) {
      const matched = reconcileSelectedHostKeys(legacyRestoreTargetHostKeys, restoreConfiguredServices, false);
      if (matched.length > 0) return matched;
    }
    return [];
  }, [restoreItemIsVideo, restoreTargetHostKeysByKind, legacyRestoreTargetHostKeys, restoreConfiguredServices]);

  const reconciledRestoreHostKeys = useMemo(() => {
    return reconcileSelectedHostKeys(rawRestoreTargetKeys, restoreConfiguredServices);
  }, [rawRestoreTargetKeys, restoreConfiguredServices]);

  const handleRestoreTargetHostKeysChange = useCallback((nextKeys) => {
    const kind = restoreItemIsVideo ? 'video' : 'image';
    const reconciled = reconcileSelectedHostKeys(nextKeys, restoreConfiguredServices);
    setRestoreTargetHostKeysByKind((prev) => ({
      ...(prev && typeof prev === 'object' ? prev : {}),
      [kind]: reconciled,
    }));
    setLegacyRestoreTargetHostKeys(reconciled);
  }, [restoreItemIsVideo, restoreConfiguredServices, setRestoreTargetHostKeysByKind, setLegacyRestoreTargetHostKeys]);

  const deleteVaultItem = async () => {
    if (!selectedItem?.id || deletingId) return;
    setDeletingId(selectedItem.id);
    try {
      await sendMessage('deleteFromVault', { id: selectedItem.id });
      setVaultItems((prev) => prev.filter((entry) => entry.id !== selectedItem.id));
      setShowDeleteConfirm(false);
      setSelectedItem(null);
      showToast('Moved to Trash.', 'success', 3000);
    } catch (error) {
      showToast(`Move to Trash failed: ${error.message || String(error)}`, 'error', 5000);
    } finally {
      setDeletingId('');
    }
  };

  const renderLockedState = () => (
    <div className="mx-auto flex min-h-[60vh] max-w-md flex-col justify-center px-4">
      <motion.div
        initial={{ opacity: 0, y: 16 }}
        animate={{ opacity: 1, y: 0 }}
        className="rounded-[var(--radius-box)] border border-base-300 bg-base-100 p-6 shadow-xl"
      >
        <div className="mb-5 flex items-center gap-3">
          <div className="flex h-12 w-12 items-center justify-center rounded-[var(--radius-box)] bg-primary/10 text-primary">
            <LockKeyhole className="h-6 w-6" />
          </div>
          <div>
            <h1 className="text-xl font-bold text-base-content">
              {vaultConfig ? 'Unlock Secret Vault' : 'Create Secret Vault'}
            </h1>
            <p className="text-sm text-base-content/60">
              Hidden items stay out of the normal gallery until unlocked. The vault passcode check syncs through your configured backend.
            </p>
          </div>
        </div>

        <form onSubmit={vaultConfig ? unlockVault : createVault} className="space-y-4">
          <input
            type="password"
            value={passcode}
            onChange={(event) => setPasscode(event.target.value)}
            placeholder={vaultConfig ? 'Vault passcode' : 'Create passcode'}
            className="w-full rounded-[var(--radius-box)] border border-base-300 bg-base-200 px-4 py-3 text-base-content outline-none focus:border-primary"
            autoFocus
          />
          {!vaultConfig && (
            <input
              type="password"
              value={confirmPasscode}
              onChange={(event) => setConfirmPasscode(event.target.value)}
              placeholder="Confirm passcode"
              className="w-full rounded-[var(--radius-box)] border border-base-300 bg-base-200 px-4 py-3 text-base-content outline-none focus:border-primary"
            />
          )}
          {authError && (
            <p className="rounded-[var(--radius-box)] border border-error/20 bg-error/10 px-3 py-2 text-sm text-error">
              {authError}
            </p>
          )}
          <Button type="submit" className="w-full">
            {vaultConfig ? (
              <>
                <UnlockKeyhole className="mr-2 h-4 w-4" />
                Unlock Vault
              </>
            ) : (
              <>
                <LockKeyhole className="mr-2 h-4 w-4" />
                Create Vault
              </>
            )}
          </Button>
        </form>

        <p className="mt-4 text-xs leading-5 text-base-content/50">
          Phase 1 hides items from the regular UI. It does not encrypt hosted files or database fields yet.
        </p>
      </motion.div>
    </div>
  );

  const vaultGalleryCSS = `
    .g-page{font-family:'Outfit',system-ui,sans-serif;position:relative}
    .g-grid-bg{position:fixed;inset:0;pointer-events:none;background-image:radial-gradient(circle,oklch(from var(--color-base-content) l c h / 0.025) 1px,transparent 1px);background-size:28px 28px;z-index:0}
    .g-orb{position:fixed;border-radius:50%;filter:blur(90px);pointer-events:none;will-change:transform;z-index:0}
    .g-orb-a{width:480px;height:480px;background:oklch(from var(--color-primary) l c h / 0.06);top:-10%;right:-6%;animation:g-drift-a 26s ease-in-out infinite}
    .g-orb-b{width:380px;height:380px;background:oklch(from var(--color-secondary) l c h / 0.05);bottom:-12%;left:-5%;animation:g-drift-b 32s ease-in-out infinite}
    @keyframes g-drift-a{0%,100%{transform:translate(0,0) scale(1)}25%{transform:translate(-40px,30px) scale(1.04)}50%{transform:translate(20px,-45px) scale(.96)}75%{transform:translate(30px,20px) scale(1.02)}}
    @keyframes g-drift-b{0%,100%{transform:translate(0,0) scale(1)}25%{transform:translate(35px,-25px) scale(1.03)}50%{transform:translate(-25px,40px) scale(.97)}75%{transform:translate(-35px,-10px) scale(1.01)}}
    .g-card{position:relative;background:oklch(from var(--color-base-100) l c h / 0.5);backdrop-filter:blur(16px);-webkit-backdrop-filter:blur(16px);border:1px solid oklch(from var(--color-base-content) l c h / 0.06);border-radius:12px;overflow:hidden;transition:all .3s ease}
    .g-card:hover{border-color:oklch(from var(--color-base-content) l c h / 0.1);box-shadow:0 8px 32px oklch(from var(--color-base-content) l c h / 0.06)}
    .g-date{display:flex;align-items:center;gap:10px;margin-bottom:20px}
    .g-date-line{width:3px;height:20px;border-radius:2px;background:linear-gradient(180deg,var(--color-primary),var(--color-secondary))}
    .g-date-text{font-size:16px;font-weight:600;color:oklch(from var(--color-base-content) l c h / 0.7);letter-spacing:-.01em}
    .g-modal-close{position:sticky;top:16px;z-index:80;width:40px;height:40px;margin:16px 16px -56px auto;border-radius:10px;background:oklch(from var(--color-error) l c h / 0.1);border:1px solid oklch(from var(--color-error) l c h / 0.2);display:flex;align-items:center;justify-content:center;cursor:pointer;transition:all .2s ease;color:var(--color-error)}
    .g-modal-close:hover{background:oklch(from var(--color-error) l c h / 0.18);border-color:oklch(from var(--color-error) l c h / 0.35);transform:scale(1.08) rotate(90deg)}
    .g-tab{padding:8px 16px;font-size:13px;font-weight:600;font-family:'Outfit',system-ui,sans-serif;cursor:pointer;transition:all .15s ease;border:none;background:none;border-bottom:2px solid transparent;color:oklch(from var(--color-base-content) l c h / 0.4)}
    .g-tab:hover{color:oklch(from var(--color-base-content) l c h / 0.7)}
    .g-tab-on{color:var(--color-primary)!important;border-bottom-color:var(--color-primary)!important}
    .g-tab-succ{color:var(--color-success)!important;border-bottom-color:var(--color-success)!important}
    .g-field{padding:8px 10px;border-radius:8px;background:oklch(from var(--color-base-100) l c h / 0.4);border:1px solid oklch(from var(--color-base-content) l c h / 0.04)}
    .g-action{display:inline-flex;align-items:center;gap:4px;padding:4px 10px;border-radius:7px;font-size:11px;font-weight:500;font-family:'Outfit',system-ui,sans-serif;cursor:pointer;transition:all .15s ease;border:1px solid oklch(from var(--color-base-content) l c h / 0.08);background:oklch(from var(--color-base-content) l c h / 0.03);color:oklch(from var(--color-base-content) l c h / 0.6)}
    .g-action:hover{color:var(--color-primary);border-color:oklch(from var(--color-primary) l c h / 0.2);background:oklch(from var(--color-primary) l c h / 0.05)}
    .g-action-warn{color:var(--color-warning);background:oklch(from var(--color-warning) l c h / 0.07);border-color:oklch(from var(--color-warning) l c h / 0.12)}
    .g-action-warn:hover{background:oklch(from var(--color-warning) l c h / 0.12);border-color:oklch(from var(--color-warning) l c h / 0.2)}
    .g-action-danger{color:var(--color-error);background:oklch(from var(--color-error) l c h / 0.07);border-color:oklch(from var(--color-error) l c h / 0.12)}
    .g-action-danger:hover{background:oklch(from var(--color-error) l c h / 0.12);border-color:oklch(from var(--color-error) l c h / 0.2)}
    .g-action-prim{color:var(--color-primary-content);background:linear-gradient(135deg,var(--color-primary),var(--color-secondary));border:none;box-shadow:0 2px 10px oklch(from var(--color-primary) l c h / 0.2)}
    .g-action-prim:hover{filter:brightness(1.1);transform:translateY(-1px)}
  `;

  const renderVaultMedia = (item, { isModalAnimating }) => {
    const animCls = isModalAnimating ? 'opacity-0 scale-50' : 'opacity-100 scale-100';
    const encryptedUrl = item?.id ? decryptedUrls[item.id] : null;
    const isEncrypted = Boolean(item?.encryptedBlobUrl);
    if (isEncrypted) {
      // songs were vaulted with kind 'audio' - they play in an <audio> element
      const mediaKind = getVaultMediaKind(item);
      const isAudio = mediaKind === 'audio';
      const isVideo = mediaKind === 'video';
      // Chunked (IVG1) blobs stream through the SW endpoint; legacy
      // single-shot blobs use the fully-decrypted object URL.
      const fmt = streamFormat[item.id];
      // Pre-resolving fresh signed dlinks (terabox can take 30s+) — show a
      // visible state instead of mounting the video on a dead/expired URL.
      const resolving = Boolean(fmt?.chunked && streamResolving[item.id] && !freshStreamCopies[item.id]);
      const streamUrl = fmt?.chunked ? getVaultStreamUrl(item) : '';
      const mediaUrl = streamUrl || encryptedUrl;
      if (resolving) {
        return (
          <div className={`w-full h-full rounded-[var(--radius-box)] shadow-2xl relative z-10 flex items-center justify-center bg-base-200 transition-all duration-700 ease-out ${animCls}`}>
            <div className="text-center text-base-content/50">
              <Loader2 className="mx-auto mb-3 h-12 w-12 animate-spin" />
              <p className="text-sm">{mediaKind === 'image' ? 'Loading image...' : 'Resolving stream link...'}</p>
            </div>
          </div>
        );
      }
      if (fmt?.error) {
        return (
          <div className={`w-full h-full rounded-[var(--radius-box)] shadow-2xl relative z-10 flex items-center justify-center bg-base-200 transition-all duration-700 ease-out ${animCls}`}>
            <div className="text-center text-base-content/70 max-w-sm px-4">
              <AlertTriangle className="mx-auto mb-3 h-12 w-12 text-warning" />
              <p className="text-sm font-medium mb-1">{mediaKind === 'image' ? 'Image unavailable' : 'Stream unavailable'}</p>
              <p className="text-xs break-words">{fmt.error}</p>
            </div>
          </div>
        );
      }
      if (mediaUrl) {
        return isAudio ? (
          <div className={`w-full h-full rounded-[var(--radius-box)] shadow-2xl relative z-10 bg-black/90 flex flex-col items-center justify-center gap-4 p-6 transition-all duration-700 ease-out ${animCls}`}>
            <audio
              key={item.id}
              src={mediaUrl}
              className="w-full max-w-[560px]"
              controls
              autoPlay
              preload="metadata"
              onError={(e) => console.warn('[Vault] audio error:', e.target?.error?.message)}
            />
            <p className="text-xs text-white/60">{item._decryptedMeta?.pageTitle || item.fileName || 'Song'}</p>
          </div>
        ) : isVideo ? (
          <video
            key={item.id}
            src={mediaUrl}
            className={`w-full h-full rounded-[var(--radius-box)] shadow-2xl relative z-10 bg-black object-contain transition-all duration-700 ease-out ${animCls}`}
            controls
            autoPlay
            preload="metadata"
            playsInline
            onError={(e) => console.warn('[Vault] video error:', e.target?.error?.message)}
          />
        ) : (
          <img
            src={mediaUrl}
            alt={item._decryptedMeta?.pageTitle || item.fileName || 'Vault item'}
            className={`max-w-full max-h-full object-contain rounded-[var(--radius-box)] shadow-2xl relative z-10 transition-all duration-700 ease-out hover:scale-[1.02] hover:shadow-primary/30 ${animCls}`}
            onError={() => console.warn('[Vault] image error:', mediaUrl)}
          />
        );
      }
      return (
        <div className={`w-full h-full rounded-[var(--radius-box)] shadow-2xl relative z-10 flex items-center justify-center bg-base-200 transition-all duration-700 ease-out ${animCls}`}>
          <div className="text-center text-base-content/50">
            <LockKeyhole className="mx-auto mb-3 h-12 w-12" />
            <p className="text-sm">Decrypting item...</p>
          </div>
        </div>
      );
    }
    if (isLinkItem(item)) {
      return (
        <div className={`w-full h-full rounded-[var(--radius-box)] shadow-2xl relative z-10 overflow-hidden border border-base-300 bg-base-100 transition-all duration-700 ease-out ${animCls}`}>
          <div className="h-full p-4 sm:p-6">
            <div className="h-full rounded-[var(--radius-box)] border border-base-300 bg-base-100 overflow-hidden">
              <div className="h-full flex flex-col md:flex-row">
                <div className="flex-1 p-4 sm:p-6 flex flex-col justify-between min-w-0">
                  <div className="space-y-3">
                    <div className="flex items-center gap-2 text-base-content/70">
                      <Link2 className="w-4 h-4" />
                      <span className="text-xs font-semibold uppercase tracking-wide">Saved Link</span>
                    </div>
                    <h3 className="text-xl font-bold text-base-content leading-snug">
                      {item.pageTitle || 'Untitled Link'}
                    </h3>
                    <p className="text-base-content/70 text-sm leading-relaxed whitespace-pre-wrap">
                      {item.description || 'Saved page bookmark'}
                    </p>
                  </div>
                  <a href={item.linkUrl || item.sourcePageUrl || '#'} target="_blank" rel="noopener noreferrer" className="text-info text-sm break-all hover:underline mt-4">
                    {item.linkUrl || item.sourcePageUrl || 'N/A'}
                  </a>
                </div>
                <div className="md:w-[42%] lg:w-[40%] h-48 md:h-auto bg-base-200 border-t md:border-t-0 md:border-l border-base-300">
                  {getLinkPreviewImage(item) && !hasFailedPreviewId(failedLinkPreviews, item.id) ? (
                    <CachedImg thumbKey={linkPreviewThumbKey(item.id)} src={getLinkPreviewImage(item)} alt={item.pageTitle || 'Link preview'} className="w-full h-full object-contain" loading="lazy" onError={(e) => handleLinkPreviewError(item, e.currentTarget?.src || '')} />
                  ) : (
                    <div className="w-full h-full flex items-center justify-center text-base-content/45">
                      <Link2 className="w-12 h-12" />
                    </div>
                  )}
                </div>
              </div>
            </div>
          </div>
        </div>
      );
    }
    if (getKind(item) === 'Video' && getVideoDirectUrl(item)) {
      return (
        <video
          key={item.id}
          src={getVideoDirectUrl(item)}
          className={`w-full h-full rounded-[var(--radius-box)] shadow-2xl relative z-10 bg-black object-contain transition-all duration-700 ease-out ${animCls}`}
          controls
          autoPlay
          preload="metadata"
          playsInline
        />
      );
    }
    if (getKind(item) === 'Video' && getVideoWatchUrl(item)) {
      return (
        <iframe
          src={getVideoWatchUrl(item)}
          className={`w-full h-full rounded-[var(--radius-box)] shadow-2xl relative z-10 transition-all duration-700 ease-out ${animCls}`}
          frameBorder="0"
          allowFullScreen
          allow="accelerometer; autoplay; clipboard-write; encrypted-media; gyroscope; picture-in-picture"
          title={item.pageTitle || 'Vault video'}
        />
      );
    }
    if (getPreviewUrl(item)) {
      return (
        <img
          src={getPreviewUrl(item)}
          alt={item.pageTitle || item.fileName || 'Vault item'}
          className={`max-w-full max-h-full object-contain rounded-[var(--radius-box)] shadow-2xl relative z-10 transition-all duration-700 ease-out hover:scale-[1.02] hover:shadow-primary/30 ${animCls}`}
        />
      );
    }
    return (
      <div className={`w-full h-full rounded-[var(--radius-box)] shadow-2xl relative z-10 flex items-center justify-center bg-base-200 transition-all duration-700 ease-out ${animCls}`}>
        <ImageIcon className="h-16 w-16 text-base-content/30" />
      </div>
    );
  };

  const renderVaultActions = (
    <>
      <button onClick={() => restoreItem(selectedItem)} disabled={restoringId === selectedItem?.id} className="g-action g-action-prim" style={{ height: 32, padding: '0 14px' }}>
        <RotateCcw style={{ width: 13, height: 13 }} />
        <span>{restoringId === selectedItem?.id ? 'Restoring...' : 'Restore'}</span>
      </button>
      <button onClick={() => setShowDeleteConfirm(true)} disabled={deletingId === selectedItem?.id} className="g-action g-action-danger" style={{ height: 32, padding: '0 14px' }}>
        <Trash2 style={{ width: 13, height: 13 }} />
        <span>{deletingId === selectedItem?.id ? 'Moving...' : 'Trash'}</span>
      </button>
      <button onClick={lockVault} className="g-action g-action-warn" style={{ height: 32, padding: '0 14px' }}>
        <LockKeyhole style={{ width: 13, height: 13 }} />
        <span>Lock</span>
      </button>
    </>
  );

  // Vault rows only carry the encrypted placeholder fields (opaque .bin name,
  // blanked source/page metadata); loadVaultItems decrypts the real info into
  // _decryptedMeta after unlock. Overlay it for the detail modal so it shows
  // the same real info the cards/search already use instead of N/A + blob name.
  const detailItem = getVaultDisplayItem(selectedItem);
  const selectedReadFallback = selectedItem ? readFallbacks[selectedItem.id] : null;

  return (
    <div className="min-h-screen bg-base-200 text-base-content g-page">
      <style>{vaultGalleryCSS}</style>
      <PremiumBackground />
      <div className="g-grid-bg" />
      <div className="g-orb g-orb-a" />
      <div className="g-orb g-orb-b" />
      <AnimatePresence>
        {isDraggingFiles && (
          <motion.div
            initial={{ opacity: 0 }}
            animate={{ opacity: 1 }}
            exit={{ opacity: 0 }}
            transition={{ duration: 0.2 }}
            className="fixed inset-0 z-[60] pointer-events-none"
          >
            <div className="absolute inset-0 bg-gradient-to-br from-primary-500/20 via-secondary-500/20 to-primary-500/20 backdrop-blur-sm" />
            <motion.div
              initial={{ scale: 0.95, opacity: 0 }}
              animate={{ scale: 1, opacity: 1 }}
              exit={{ scale: 0.95, opacity: 0 }}
              transition={{ duration: 0.3, ease: 'easeOut' }}
              className="absolute inset-8"
            >
              <motion.div
                animate={{
                  boxShadow: [
                    '0 0 0 4px rgba(139, 92, 246, 0.3), 0 0 40px rgba(139, 92, 246, 0.4)',
                    '0 0 0 4px rgba(236, 72, 153, 0.3), 0 0 60px rgba(236, 72, 153, 0.4)',
                    '0 0 0 4px rgba(139, 92, 246, 0.3), 0 0 40px rgba(139, 92, 246, 0.4)',
                  ],
                }}
                transition={{ duration: 2, repeat: Infinity, ease: 'easeInOut' }}
                className="h-full w-full rounded-[var(--radius-box)] border-4 border-dashed border-base-content/40"
              />
              <div className="absolute inset-0 flex flex-col items-center justify-center text-center">
                <motion.div
                  initial={{ scale: 0, rotate: -180 }}
                  animate={{ scale: 1, rotate: 0 }}
                  transition={{ type: 'spring', stiffness: 200, damping: 15, delay: 0.1 }}
                  className="relative mb-6"
                >
                  <motion.div
                    animate={{ scale: [1, 1.2, 1], opacity: [0.5, 0.8, 0.5] }}
                    transition={{ duration: 2, repeat: Infinity, ease: 'easeInOut' }}
                    className="absolute inset-0 rounded-full bg-gradient-to-r from-primary-500 to-secondary-500 blur-3xl"
                  />
                  <div className="relative z-10 rounded-full bg-base-100 p-8 shadow-2xl">
                    <motion.div
                      animate={{ y: [0, -8, 0], rotate: [0, -4, 4, 0] }}
                      transition={{ duration: 2.4, repeat: Infinity, ease: 'easeInOut' }}
                    >
                      <LockKeyhole className="h-20 w-20 text-primary-600" />
                    </motion.div>
                  </div>
                </motion.div>
                <motion.div
                  initial={{ opacity: 0, y: 20 }}
                  animate={{ opacity: 1, y: 0 }}
                  transition={{ delay: 0.2 }}
                >
                  <h3 className="mb-3 text-4xl font-bold text-base-content drop-shadow-2xl">
                    Drop to lock in the vault
                  </h3>
                  <p className="text-xl text-base-content/80 drop-shadow-lg">
                    Release to encrypt and upload into the Secret Vault
                  </p>
                </motion.div>
              </div>
            </motion.div>
          </motion.div>
        )}
      </AnimatePresence>
      <GalleryNavbar
        navigate={navigate}
        images={vaultItems}
        filteredImages={filteredItems}
        displayCount={filteredItems.length}
        reload={loadVaultItems}
        collections={collections}
        collectionsLoading={collectionsLoading}
        trashedImages={trashedImages}
        trashLoading={trashLoading}
        searchQuery={searchQuery}
        setSearchQuery={setSearchQuery}
        selectedImages={new Set()}
        selectAll={() => {}}
        deselectAll={() => {}}
        toggleSelectionMode={() => {}}
        selectionMode={false}
        setShowBulkDeleteConfirm={() => {}}
        openUploadModal={() => navigate('/gallery')}
        isDeleting={false}
        onHeightChange={setNavbarHeight}
        isVaultPage
      />
      <div style={{ height: navbarHeight ? `${navbarHeight + 8}px` : '90px' }} />

      {configLoading ? (
        <div className="flex min-h-[50vh] items-center justify-center">
          <Spinner size="lg" />
        </div>
      ) : !unlocked ? (
        renderLockedState()
      ) : (
        <main className="relative z-10 px-4 sm:px-6 pb-24">
          {filteredItems.some(isEncryptedVideoItem) && (
            <div className="flex items-center justify-end gap-3 mb-4">
              {warmProgress && (
                <span className="text-xs" style={{ color: 'oklch(from var(--color-base-content) l c h / 0.6)' }}>
                  previews {warmProgress.done}/{warmProgress.total}{warmProgress.failed > 0 ? ` · ${warmProgress.failed} failed` : ''}
                </span>
              )}
              <button type="button" onClick={warmAllPreviews} className="g-action" style={{ height: 34, padding: '0 12px', fontSize: 12 }}>
                {warmProgress
                  ? <Loader2 className="h-3.5 w-3.5 animate-spin" />
                  : <Film className="h-3.5 w-3.5 transition-transform duration-300 hover:rotate-6 hover:scale-110" />}
                {warmProgress ? 'Stop warming' : 'Warm previews'}
              </button>
            </div>
          )}
          {loading ? (
            <div className="flex min-h-[40vh] items-center justify-center">
              <Spinner size="lg" />
            </div>
          ) : filteredItems.length === 0 ? (
            <div className="rounded-[var(--radius-box)] border border-base-300 bg-base-100 p-12 text-center">
              <EyeOff className="mx-auto mb-4 h-12 w-12 text-base-content/30" />
              <h2 className="text-xl font-bold">Nothing hidden yet</h2>
              <p className="mt-2 text-base-content/60">
                Move items into the vault from a gallery detail modal or selected bulk actions.
              </p>
            </div>
          ) : (
            Object.keys(groupedItems).map((date) => (
              <div key={date} className="mb-10 relative z-10">
                <div className="g-date">
                  <span className="g-date-line" />
                  <span className="g-date-text">{date}</span>
                </div>

                <div className="grid grid-cols-2 sm:grid-cols-3 md:grid-cols-4 lg:grid-cols-5 xl:grid-cols-6 gap-3 sm:gap-4 items-start">
                  {groupedItems[date].map((item, index) => {
                    const kind = getKind(item);
                    // A vaulted link's plaintext title/preview are blanked —
                    // read them from the decrypted metadata overlay, the same
                    // overlay the detail modal uses. Non-link tiles are
                    // untouched (tileItem === item for them).
                    const tileItem = kind === 'Link' ? getVaultDisplayItem(item) : item;
                    const linkPreviewImage = getLinkPreviewImage(tileItem);
                    const videoWatchUrl = getVideoWatchUrl(item);
                    const imageUrl = getPreviewUrl(item);

                    return (
                      <motion.div
                        key={item.id}
                        initial={{ opacity: 0, y: 8 }}
                        animate={{ opacity: 1, y: 0 }}
                        transition={{
                          duration: 0.3,
                          delay: Math.min(index * 0.02, 1.0),
                          ease: 'easeOut',
                        }}
                        whileHover={{ scale: 1.02, y: -2 }}
                        className="group relative cursor-pointer"
                        onClick={() => openItemModal(item)}
                      >
                        <div
                          className="absolute -inset-1 rounded-2xl opacity-0 group-hover:opacity-100 blur-xl transition-all duration-500"
                          style={{ background: 'linear-gradient(135deg, oklch(from var(--color-primary) l c h / 0.2), oklch(from var(--color-secondary) l c h / 0.15))' }}
                        />

                        <div className="g-card">
                          {item.encryptedBlobUrl ? (
                            kind === 'Video' ? (
                              <VaultEncryptedVideoThumb item={item} getStreamUrl={getPreviewStreamUrl} sendMessage={sendMessage} paused={Boolean(selectedItem)} />
                            ) : kind === 'Image' ? (
                              <VaultEncryptedImageThumb item={item} sendMessage={sendMessage} paused={Boolean(selectedItem)} />
                            ) : (
                              <div className="relative w-full aspect-video flex items-center justify-center" style={{ background: 'var(--color-base-200)', color: 'oklch(from var(--color-base-content) l c h / 0.4)' }}>
                                <LockKeyhole className="h-10 w-10" />
                              </div>
                            )
                          ) : (
                          <>
                          {!loadedImages.has(item.id) && kind === 'Image' && (
                            <div className="absolute inset-0 overflow-hidden" style={{ background: 'var(--color-base-300)' }}>
                              <div className="absolute inset-0 shimmer" />
                            </div>
                          )}

                          {kind === 'Link' ? (
                            <div className="relative w-full aspect-video" style={{ background: 'var(--color-base-200)' }}>
                              {linkPreviewImage && !hasFailedPreviewId(failedLinkPreviews, item.id) ? (
                                <CachedImg thumbKey={linkPreviewThumbKey(item.id)} src={linkPreviewImage} alt={tileItem.pageTitle || 'Link preview'} className="w-full h-full object-contain" loading="lazy" onLoad={() => handleMediaLoad(item.id)} onError={(e) => handleLinkPreviewError(item, e.currentTarget?.src || '')} />
                              ) : (
                                <div className="w-full h-full flex items-center justify-center" style={{ color: 'oklch(from var(--color-base-content) l c h / 0.3)' }}>
                                  <Link2 style={{ width: 32, height: 32 }} />
                                </div>
                              )}
                            </div>
                          ) : kind === 'Video' ? (
                            (() => {
                              const poster = getVideoPosterUrl(item);
                              const videoDirectUrlItem = getVideoDirectUrl(item);
                              return videoDirectUrlItem ? (
                                <video
                                  src={videoDirectUrlItem}
                                  poster={poster || undefined}
                                  className="w-full h-auto object-cover"
                                  muted
                                  playsInline
                                  preload="metadata"
                                  onLoadedMetadata={(_e) => {
                                    handleMediaLoad(item.id);
                                  }}
                                  onCanPlayThrough={() => handleMediaLoad(item.id)}
                                  onError={() => handleMediaLoad(item.id)}
                                />
                              ) : poster ? (
                                <div className="relative w-full overflow-hidden aspect-video bg-base-200">
                                  <img
                                    src={poster}
                                    alt={item.pageTitle || item.fileName || 'Video preview'}
                                    className="absolute inset-0 w-full h-full object-cover"
                                    loading="lazy"
                                    onLoad={() => handleMediaLoad(item.id)}
                                    onError={() => handleMediaLoad(item.id)}
                                  />
                                </div>
                              ) : (
                                <div className="relative w-full overflow-hidden aspect-video bg-base-200 flex items-center justify-center">
                                  <Video style={{ width: 32, height: 32, color: 'oklch(from var(--color-base-content) l c h / 0.3)' }} />
                                </div>
                              );
                            })()
                          ) : imageUrl ? (
                            <img
                              src={imageUrl}
                              alt={item.pageTitle || item.fileName || 'Vault item'}
                              onLoad={() => handleMediaLoad(item.id)}
                              className={`w-full h-auto object-contain transition-all duration-500 ease-out ${loadedImages.has(item.id) ? 'opacity-100' : 'opacity-0'}`}
                              loading="lazy"
                            />
                          ) : (
                            <div className="w-full h-auto flex items-center justify-center" style={{ background: 'var(--color-base-200)', color: 'oklch(from var(--color-base-content) l c h / 0.3)' }}>
                              {kind === 'Video' ? <Video style={{ width: 32, height: 32 }} /> : <ImageIcon style={{ width: 32, height: 32 }} />}
                            </div>
                          )}

                          {kind === 'Video' && videoWatchUrl && (
                            <div className="absolute inset-0 flex items-center justify-center pointer-events-none">
                              <div style={{ background: 'oklch(from var(--color-base-100) l c h / 0.7)', backdropFilter: 'blur(8px)', borderRadius: '50%', padding: 12 }}>
                                <svg width="36" height="36" viewBox="0 0 24 24" fill="oklch(from var(--color-base-content) l c h / 0.7)"><path d="M8 5v14l11-7z"/></svg>
                              </div>
                            </div>
                          )}

                          <div className="absolute top-2 left-2 z-20 rounded-md px-2 py-1 text-[10px] font-semibold uppercase tracking-wide" style={{ background: 'oklch(from var(--color-base-100) l c h / 0.78)', color: 'var(--color-primary)', backdropFilter: 'blur(8px)' }}>
                            {kind}
                          </div>

                          <div className="absolute inset-0 bg-gradient-to-t from-black/70 via-black/30 to-transparent opacity-0 group-hover:opacity-100 transition-all duration-400">
                            <div className="absolute bottom-0 left-0 right-0 p-3 space-y-1.5 transform translate-y-2 group-hover:translate-y-0 transition-transform duration-400">
                              <p className="text-white text-xs font-semibold truncate" style={{ textShadow: '0 1px 4px rgba(0,0,0,0.4)' }}>
                                {tileItem.pageTitle || tileItem.fileName || tileItem.linkUrl || 'Untitled'}
                              </p>
                              {tileItem.tags && tileItem.tags.length > 0 && (
                                <div className="flex gap-1 flex-wrap">
                                  {tileItem.tags.slice(0, 2).map((tag) => (
                                    <span
                                      key={tag}
                                      className="text-[10px] px-2 py-0.5 rounded-md font-medium"
                                      style={{ background: 'hsl(0 0% 100% / 0.15)', backdropFilter: 'blur(8px)', color: 'rgba(255,255,255,0.85)', border: '1px solid rgba(255,255,255,0.1)' }}
                                    >
                                      {tag}
                                    </span>
                                  ))}
                                  {tileItem.tags.length > 2 && (
                                    <span
                                      className="text-[10px] px-2 py-0.5 rounded-md font-medium"
                                      style={{ background: 'hsl(0 0% 100% / 0.15)', backdropFilter: 'blur(8px)', color: 'rgba(255,255,255,0.85)', border: '1px solid rgba(255,255,255,0.1)' }}
                                    >
                                      +{tileItem.tags.length - 2}
                                    </span>
                                  )}
                                </div>
                              )}
                            </div>
                          </div>
                          </>
                          )}
                        </div>
                      </motion.div>
                    );
                  })}
                </div>
              </div>
            ))
          )}

          <div className="fixed bottom-6 right-6 z-50 flex flex-wrap justify-end gap-2">
            <button
              type="button"
              onClick={() => setShowChangePassword(true)}
              className="g-action"
              style={{ height: 40, padding: '0 16px', boxShadow: '0 10px 30px oklch(from var(--color-base-content) l c h / 0.12)' }}
            >
              <KeyRound className="h-4 w-4" />
              Change Password
            </button>
            <button
              type="button"
              onClick={lockVault}
              className="g-action g-action-warn"
              style={{ height: 40, padding: '0 16px', boxShadow: '0 10px 30px oklch(from var(--color-base-content) l c h / 0.12)' }}
            >
              <LockKeyhole className="h-4 w-4" />
              Lock Vault
            </button>
          </div>
        </main>
      )}

      <MediaDetailModal
        isOpen={!!selectedItem}
        onClose={closeItemModal}
        item={detailItem}
        activeTab={activeTab}
        onTabChange={setActiveTab}
        isLink={isLinkItem(selectedItem)}
        overviewEntries={getOverviewEntries(detailItem, { extraKeys: ['vaultedAt'] })}
        technicalEntries={getTechnicalMetadataEntries(detailItem)}
        technicalLoading={false}
        renderMedia={renderVaultMedia}
        actions={renderVaultActions}
        technicalEmptyText="No extra technical fields on this vault item."
        overviewNotice={
          (selectedReadFallback || (selectedItem?.encryptedMetadata && !selectedItem?._decryptedMeta)) ? (
            <>
              {selectedReadFallback && (
                <div className="rounded-[var(--radius-box)] border border-amber-500/40 bg-amber-500/10 px-3 py-2 text-sm text-amber-500">
                  <span className="font-semibold">Served from {String(selectedReadFallback.host || '').toUpperCase()}.</span>{' '}
                  The primary {String(selectedReadFallback.primaryHost || '').toUpperCase()} copy failed
                  ({Array.isArray(selectedReadFallback.failures) && selectedReadFallback.failures.length > 0
                    ? selectedReadFallback.failures.join('; ')
                    : 'no reason reported'}), so this read used a secondary encrypted copy.
                </div>
              )}
              {selectedItem?.encryptedMetadata && !selectedItem?._decryptedMeta && (
                <div className="rounded-[var(--radius-box)] border border-amber-500/40 bg-amber-500/10 px-3 py-2 text-sm text-amber-500">
                  Metadata decryption failed for this item — showing the encrypted placeholder fields. Reload the vault page to retry.
                </div>
              )}
            </>
          ) : null
        }
      />

      <Modal
        isOpen={showChangePassword}
        onClose={closeChangePasswordModal}
        title="Change Vault Password"
      >
        <form onSubmit={changeVaultPassword} className="space-y-4">
          <p className="text-sm text-base-content/60">
            This updates the vault unlock password for both the extension and the web app.
          </p>
          <input
            type="password"
            value={currentPassword}
            onChange={(event) => setCurrentPassword(event.target.value)}
            placeholder="Current password"
            className="w-full rounded-[var(--radius-box)] border border-base-300 bg-base-200 px-4 py-3 text-base-content outline-none focus:border-primary"
            autoFocus
          />
          <input
            type="password"
            value={newPassword}
            onChange={(event) => setNewPassword(event.target.value)}
            placeholder="New password"
            className="w-full rounded-[var(--radius-box)] border border-base-300 bg-base-200 px-4 py-3 text-base-content outline-none focus:border-primary"
          />
          <input
            type="password"
            value={confirmNewPassword}
            onChange={(event) => setConfirmNewPassword(event.target.value)}
            placeholder="Confirm new password"
            className="w-full rounded-[var(--radius-box)] border border-base-300 bg-base-200 px-4 py-3 text-base-content outline-none focus:border-primary"
          />
          {changePasswordError && (
            <p className="rounded-[var(--radius-box)] border border-error/20 bg-error/10 px-3 py-2 text-sm text-error">
              {changePasswordError}
            </p>
          )}
          <div className="flex flex-col-reverse gap-2 sm:flex-row sm:justify-end">
            <Button type="button" variant="outline" onClick={closeChangePasswordModal} disabled={changingPassword}>
              Cancel
            </Button>
            <Button type="submit" disabled={changingPassword}>
              {changingPassword ? (
                <>
                  <Spinner size="sm" className="mr-2" />
                  Saving...
                </>
              ) : (
                <>
                  <KeyRound className="mr-2 h-4 w-4" />
                  Change Password
                </>
              )}
            </Button>
          </div>
        </form>
      </Modal>

      {/* Restore target host picker (mirrors the upload modal) */}
      <Modal
        isOpen={showRestorePicker}
        onClose={() => !restoringId && setShowRestorePicker(false)}
        title={`Restore to ${restoreItemIsVideo ? 'Video' : 'Gallery'} hosts`}
      >
        <div className="space-y-4">
          <p className="text-sm text-base-content/60">
            The encrypted blob is decrypted and re-uploaded to the hosts below.
            Pick where to restore this item.
          </p>
          <UploadHostSelector
            services={restoreConfiguredServices}
            selectedKeys={reconciledRestoreHostKeys}
            onChange={handleRestoreTargetHostKeysChange}
            disabled={!!restoringId}
            emptyMessage={
              restoreItemIsVideo
                ? 'No video hosts are configured. Add Filemoon, UDrop, or TeraBox keys in Settings.'
                : 'No image hosts are configured. Add Pixvid or ImgBB API keys in Settings.'
            }
          />
          <div className="flex flex-col-reverse gap-2 sm:flex-row sm:justify-end">
            <Button type="button" variant="outline" onClick={() => setShowRestorePicker(false)} disabled={!!restoringId}>
              Cancel
            </Button>
            <Button
              type="button"
              variant="primary"
              onClick={handleRestoreConfirm}
              disabled={!!restoringId || restoreConfiguredServices.length === 0 || reconciledRestoreHostKeys.length === 0}
            >
              {restoringId ? (
                <>
                  <Spinner size="sm" className="mr-2" />
                  Restoring...
                </>
              ) : (
                <>
                  <RotateCcw className="mr-2 h-4 w-4" />
                  Restore
                </>
              )}
            </Button>
          </div>
        </div>
      </Modal>

      <Modal
        isOpen={showDeleteConfirm}
        onClose={() => setShowDeleteConfirm(false)}
        title="Move to Trash?"
      >
        <div className="space-y-4">
          <p className="text-sm text-base-content/60">
            This removes the item from the vault and moves it to Trash. Hosted
            files stay intact and the item can be restored from Trash later.
          </p>
          <div className="flex flex-col-reverse gap-2 sm:flex-row sm:justify-end">
            <Button type="button" variant="outline" onClick={() => setShowDeleteConfirm(false)} disabled={!!deletingId}>
              Cancel
            </Button>
            <Button type="button" variant="danger" onClick={deleteVaultItem} disabled={!!deletingId}>
              {deletingId ? (
                <>
                  <Spinner size="sm" className="mr-2" />
                  Moving...
                </>
              ) : (
                <>
                  <Trash2 className="mr-2 h-4 w-4" />
                  Move to Trash
                </>
              )}
            </Button>
          </div>
        </div>
      </Modal>

      {toast && (
        <Toast
          message={toast.message}
          type={toast.type}
          onClose={() => setToast(null)}
        />
      )}
    </div>
  );
}
