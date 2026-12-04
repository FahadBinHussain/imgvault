/**
 * @fileoverview Next-Gen Service Worker for ImgVault Extension
 * @description Handles context menu, image uploads, and storage with modern ES6+ patterns
 * @version 2.0.0
 */

import { StorageManager } from '../utils/storage.js';
import { DuplicateDetector } from '../utils/duplicate-detector.js';
import { PixvidUploader, ImgbbUploader, FilemoonUploader, UDropUploader, TeraBoxUploader, TelegramUploader } from '../utils/uploaders.js';
import { TELEGRAM_GETFILE_MAX_BYTES, downloadTelegramFileNative, fetchTelegramFile, deleteTelegramMessage, isNativeTelegramFileId, isTelegramPostGoneNative, nativeTelegramMessageId, telegramPostPageUrl } from '../utils/telegramApi.js';
import { sitesConfig, isWarningSite, isGoodQualitySite, getSiteDisplayName } from '../config/sitesConfig.js';
import {
  IMAGE_UPLOAD_SERVICES,
  filterUploadServicesByKeys,
  getConfiguredImageUploadServices,
  getMissingRequiredImageUploadServices,
  getVaultBlobHostServices,
  normalizeVaultBlobHostKeys,
  assertVaultBlobHostSizes,
  buildVaultBlobCopy,
  DEFAULT_VAULT_BLOB_HOST,
} from '../config/providerCatalog.js';
import {
  getImageProviderLinks,
  getImageRetrySourceCandidates,
  getImageUploadService,
  getStrictImageProviderLink,
  mergeImageProviderResult,
} from '../utils/imageProviderLinks.js';
import { extractFilemoonFilecode, getFilemoonDirectLink, getFilemoonHlsLink } from '../utils/filemoonApi.js';
import { getFilemoonStreamSource } from '../utils/filemoonSpa.js';
import { FILEMOON_TOO_LONG_REASON, findFilemoonTooLongError, formatVideoDuration, getHostUnsupportedFlag, isFilemoonTooLongError, withHostUnsupportedFlag } from '../utils/hostUnsupported.js';
import { resolveTeraBoxThumbnail, resolveTeraBoxPlaybackUrl, resolveTeraBoxFilePath, deleteTeraBoxFiles, listAllTeraBoxFiles, teraBoxFsIdFromUrl, isTeraBoxUrl, isTeraBoxHost, resolveTeraBoxDownloadTarget } from '../utils/teraBoxApi.js';
import { isSunoHost, isSunoUrl, resolveSunoDownloadTarget, decryptSunoEncryptedClip, bytesToBase64 } from '../utils/sunoApi.js';
import { PENDING_UPLOAD_EXTRA_KEYS, withoutPendingUploadFlags } from '../utils/pendingUpload.js';
import { LINK_PREVIEW_RETRY_EXTRA_KEY, getLinkPreviewRetryAt, isLinkPreviewRefreshGated, planLinkPreviewRefresh } from '../utils/linkPreviewRefresh.js';
import { deleteUdropFile } from '../utils/udropApi.js';
import { deleteGalleryHostCopies } from '../utils/galleryHostDeletes.js';
import { flattenSceneConfig } from '../utils/sceneConfig.js';
import { getVaultUploadIntent, clearVaultUploadIntent, decideVaultUploadRecovery } from '../utils/vaultUploadIntent.js';
import {
  getConfiguredVideoUploadServices,
  getStrictVideoProviderLink,
  getVideoProviderLinks,
  getVideoRetrySourceCandidates,
  getVideoUploadService,
  mergeVideoProviderResult,
} from '../utils/videoProviderLinks.js';
import { getMediaItemKind } from '@shared/mediaFieldRegistry.js';
import {
  encryptBlob,
  encryptMetadata,
  decryptBlob,
  decryptMetadata,
  decryptEncryptedChunk,
  parseVaultBlobHeader,
  getVaultChunkLayout,
  hashVaultPasscode,
  unwrapMasterKey,
  createVaultConfig,
  parseSyncKey,
} from '../utils/vaultCrypto.js';
import {
  COOKIE_SYNC_ALARM_NAME,
  COOKIE_SYNC_DEBOUNCE_MS,
  COOKIE_SYNC_KEY_STORAGE_KEY,
  COOKIE_SYNC_LAST_PUSH_AT_KEY,
  COOKIE_SYNC_LAST_PUSH_COUNT_KEY,
  COOKIE_SYNC_LAST_PUSH_STATUS_KEY,
  COOKIE_SYNC_LAST_SKIP_KEY,
  COOKIE_SYNC_PUSHES_TODAY_KEY,
  isSyncCookieChange,
  pushCookieSync,
} from '../utils/cookieSync.js';
import {
  UPLOAD_OWNER,
  UPLOAD_OWNER_PORT,
  UPLOAD_RUN_KEY,
  UPLOAD_RUN_STATUS,
  UPLOAD_STALL_WINDOW_MS,
  archiveUploadRun,
  describeUploadProgress,
  describeUploadRun,
  describeSavedOutcome,
  ensureBrowserSessionId,
  finishUploadRun,
  getUploadRun,
  isTerminalUploadStatus,
  isUploadRunStalled,
  needsSavedOutcomeRepair,
  repairSavedOutcomeSummary,
  rotateBrowserSessionId,
  settleInterruptedUploadRun,
  startUploadRun,
  updateUploadRun,
} from '../utils/uploadRun.js';

const NATIVE_DOWNLOAD_TIMEOUT_MS = 2 * 60 * 60 * 1000;
const TAB_NOT_FOCUSED_NOTIFICATION_ID = 'imgvault-native-tab-not-focused';
const TAB_FOCUSED_NOTIFICATION_ID = 'imgvault-native-tab-focused';
const UPLOAD_INTERRUPTED_NOTIFICATION_ID = 'imgvault-upload-interrupted';
const ACTIVE_NATIVE_DOWNLOAD_KEY = 'activeNativeDownload';
// The master key, held for the lifetime of the browser session only.
// chrome.storage.session survives MV3 idle eviction and dies with the browser,
// so it is exactly as long-lived as the "unlocked" state the user perceives.
// Default access level (TRUSTED_CONTEXTS) keeps it out of content scripts.
const VAULT_MASTER_KEY_SESSION_SLOT = 'vaultMasterKeyB64';

function joinNames(items = []) {
  const names = items.filter(Boolean)
  if (names.length <= 1) return names[0] || ''
  if (names.length === 2) return names.join(' and ')
  return `${names.slice(0, -1).join(', ')}, and ${names[names.length - 1]}`
}

// Helper function to sanitize data for Neon database
function sanitizeForNeon(data) {
  if (typeof data === 'string') {
    // Remove all Unicode characters that might cause issues
    return data
      // eslint-disable-next-line no-control-regex -- intentional: strips control + zero-width chars from stored data
      .replace(/[\u0000-\u001F\u007F-\u009F\u200B-\u200D\uFEFF]/g, '') // Control chars, zero-width chars
      .replace(/[\uD800-\uDFFF]/g, '') // Surrogate pairs
      .replace(/[\uFFF0-\uFFFF]/g, '') // Special Unicode
      .substring(0, 1000); // Limit length
  }
  if (Array.isArray(data)) {
    return data.map(item => sanitizeForNeon(item));
  }
  if (typeof data === 'object' && data !== null) {
    const sanitized = {};
    for (const [key, value] of Object.entries(data)) {
      sanitized[key] = sanitizeForNeon(value);
    }
    return sanitized;
  }
  return data;
}

/**
 * @typedef {Object} ImageData
 * @property {string} imageUrl - The image URL or data URL
 * @property {string} pageUrl - The source page URL
 * @property {string} [pageTitle] - The page title
 * @property {string} [originalSourceUrl] - Original source URL before replacement
 * @property {string} [fileName] - The file name
 * @property {string[]} [tags] - Image tags
 * @property {string} [description] - Image description
 * @property {boolean} [ignoreDuplicate] - Whether to skip duplicate check
 */

class ImgVaultServiceWorker {
  constructor() {
    this.storage = new StorageManager();
    this.duplicateDetector = new DuplicateDetector();
    this.pixvidUploader = new PixvidUploader();
    this.imgbbUploader = new ImgbbUploader();
    this.filemoonUploader = new FilemoonUploader();
    this.udropUploader = new UDropUploader();
    this.teraboxUploader = new TeraBoxUploader();
    this.telegramUploader = new TelegramUploader();
    this.activeUploadController = null;
    this.uploadHeartbeatTimer = null;
    this.activeNativeDownloadPorts = new Map();
    // Pages that own a running upload keep a runtime port open for its
    // lifetime. When the port drops while the worker is alive, the owner is
    // gone and the run has to be settled as interrupted instead of being
    // left showing "Uploading..." forever.
    this.uploadOwnerPorts = new Map();
    this.nativeVideoPorts = new Map();
    this.nativeFilePorts = new Map();
    this.cancellingNativeDownloads = new Set();
    this.vaultMasterKey = null;
    // Cookie sync (extension -> phone app, 2.19.57): debounce timer for the
    // chrome.cookies.onChanged listener — one login changes many cookies.
    this.cookieSyncDebounceTimer = null;
    this.vaultStreamUrlCache = new Map();
    // Link-preview refreshes in flight, by item id (2.19.38): at most one
    // re-scrape per item at a time, even when two pages dispatch for the
    // same dead preview at once. The UI also claims one dispatch per item
    // per session; this is the worker-side half of that guard.
    this.linkPreviewRefreshInFlight = new Set();
    // Small-blob plaintext cache (2.12.85). The media engine probes for the
    // MP4 moov atom by opening range requests and aborting them; every new
    // vault-stream request on a terabox-only item re-pays the serialized dlink
    // resolves (60s budget each), so the probe churn starves before
    // loadedmetadata ever fires. For blobs under the cap we decrypt the whole
    // thing ONCE and serve every range from memory — probes then cost nothing.
    // LRU-bounded; cleared on vault lock (plaintext must not outlive the key).
    this.vaultPlaintextCache = new Map();
    this.vaultPlaintextCacheBytes = 0;
    // Per-item DECRYPTED chunk cache for the streaming path (2.12.86). The
    // whole-blob cache only covers blobs <= 64MiB; a 143MiB blob still streams
    // chunk-by-chunk and dies on moov-probe churn like before. Caching each
    // decrypted 8MiB chunk granule (byte-capped, LRU) makes repeated probe
    // reads of the same chunks free for ANY blob size — the probe re-reads
    // chunk 0 and the tail, they land in memory, later probes cost nothing.
    this.vaultChunkCache = new Map(); // `${itemId}:${i}` -> plain Uint8Array
    this.vaultChunkCacheBytes = 0;
    // IVG1 blob layout per item (2.12.89). The 16-byte header was being re-read
    // on EVERY plaintext-range call — each read is a full terabox dlink resolve
    // + fetch for 16 bytes, and a single preview issued 4+ of them. The layout
    // is immutable per blob, so it is memoized per item and invalidated whenever
    // a new encrypted blob is written under the id (re-vault) or the vault locks.
    this.vaultBlobLayout = new Map(); // itemId -> {total, chunkSize}
    this.initialized = false;
    this.defaultActionIcon = {
      16: 'icons/1-16.png',
      32: 'icons/1-32.png',
      48: 'icons/1-48.png',
      128: 'icons/1-128.png',
    };
    this.supportedVideoActionIcon = {
      16: 'icons/2-16.png',
      32: 'icons/2-32.png',
      48: 'icons/2-48.png',
      128: 'icons/2-128.png',
    };
  }

  getAppUrl(route = '/gallery', { reload = false } = {}) {
    const normalizedRoute = route.startsWith('/') ? route : `/${route}`;
    const reloadToken = reload ? `?open=${Date.now()}` : '';
    return chrome.runtime.getURL(`index.html${reloadToken}#${normalizedRoute}`);
  }

  async findExistingAppTab() {
    const appBaseUrl = chrome.runtime.getURL('index.html');
    const tabs = await chrome.tabs.query({});
    return tabs.find((candidate) => (
      typeof candidate?.url === 'string' &&
      candidate.url.startsWith(appBaseUrl)
    )) || null;
  }

  async openOrFocusApp(route = '/gallery', { reload = false } = {}) {
    const targetUrl = this.getAppUrl(route, { reload });
    const routeFragment = `#${route.startsWith('/') ? route : `/${route}`}`;
    const existingTab = await this.findExistingAppTab();

    if (existingTab?.id) {
      const shouldNavigate = reload || !String(existingTab.url || '').includes(routeFragment);
      try {
        await chrome.tabs.update(existingTab.id, {
          active: true,
          ...(shouldNavigate ? { url: targetUrl } : {}),
        });

        if (existingTab.windowId) {
          await chrome.windows.update(existingTab.windowId, { focused: true });
        }

        return existingTab.id;
      } catch (error) {
        console.warn('[ImgVault] Existing app tab could not be focused. Opening a fresh gallery tab.', error);
      }
    }

    const tab = await chrome.tabs.create({ url: targetUrl, active: true });
    if (tab?.windowId) {
      try {
        await chrome.windows.update(tab.windowId, { focused: true });
      } catch (_) {}
    }
    return tab?.id || null;
  }

  isSupportedVideoPage(url = '') {
    try {
      const parsedUrl = new URL(url);
      const host = parsedUrl.hostname.toLowerCase();
      const path = parsedUrl.pathname || '';
      const isYouTubeHost =
        host === 'youtube.com' ||
        host === 'www.youtube.com' ||
        host === 'm.youtube.com';
      const isFacebookHost =
        host === 'facebook.com' ||
        host === 'www.facebook.com' ||
        host === 'm.facebook.com';

      if (host === 'youtu.be') {
        const videoId = parsedUrl.pathname.replace(/^\/+/, '').split('/')[0];
        return Boolean(videoId);
      }

      if (isYouTubeHost) {
        const isWatchPath = parsedUrl.pathname === '/watch';
        const videoId = parsedUrl.searchParams.get('v') || '';
        return isWatchPath && Boolean(videoId);
      }

      if (host === 'fb.watch') {
        const shortId = path.replace(/^\/+/, '').split('/')[0];
        return Boolean(shortId);
      }

      if (isFacebookHost) {
        const watchVideoId = parsedUrl.searchParams.get('v') || '';
        const isWatchPath = path === '/watch' || path === '/watch/';
        const isReelPath = path.startsWith('/reel/');
        const isVideosPath = path.includes('/videos/');
        return (isWatchPath && Boolean(watchVideoId)) || isReelPath || isVideosPath;
      }

      if (parsedUrl.protocol !== 'http:' && parsedUrl.protocol !== 'https:') {
        return false;
      }

      if (!host || host === 'localhost' || host.endsWith('.local') || host.endsWith('.localhost')) {
        return false;
      }

      if (path === '/' || path === '') {
        return false;
      }

      return true;
    } catch (error) {
      return false;
    }
  }

  async updateActionIconForTab(tabId, url) {
    if (!tabId || tabId < 0) {
      return;
    }

    const isSupportedVideo = this.isSupportedVideoPage(url);

    await chrome.action.setIcon({
      tabId,
      path: isSupportedVideo ? this.supportedVideoActionIcon : this.defaultActionIcon,
    });

    await chrome.action.setTitle({
      tabId,
      title: isSupportedVideo
        ? 'ImgVault - Supported video page detected'
        : 'ImgVault - Open Gallery',
    });

    const hasSavedLink = await this.storage.hasSavedLinkByUrl(url);
    await chrome.action.setBadgeText({
      tabId,
      text: hasSavedLink ? 'L' : '',
    });
    if (hasSavedLink) {
      await chrome.action.setBadgeBackgroundColor({ tabId, color: '#16a34a' });
    }
  }

  async refreshActionIconForActiveTab() {
    const [activeTab] = await chrome.tabs.query({ active: true, currentWindow: true });

    if (!activeTab?.id) {
      return;
    }

    await this.updateActionIconForTab(activeTab.id, activeTab.url || '');
  }

  /**
   * Initialize the service worker
   */
  async init() {
    try {
      await this.storage.init();
      await this.setupDeclarativeNetRules();
      await this.setupCookieSyncAlarm();
      this.initialized = true;
      // console.log('✅ ImgVault Service Worker initialized');
    } catch (error) {
      console.error('❌ Failed to initialize storage or rules:', error);
    }
  }

  async setupDeclarativeNetRules() {
    try {
      if (!chrome.declarativeNetRequest) {
        console.warn('declarativeNetRequest API not available.');
        return;
      }
      
      const pximgRule = {
        id: 1,
        priority: 1,
        action: {
          type: 'modifyHeaders',
          requestHeaders: [
            { header: 'Referer', operation: 'set', value: 'https://www.pixiv.net/' }
          ]
        },
        condition: {
          urlFilter: '||pximg.net*',
          resourceTypes: ['xmlhttprequest', 'image', 'other']
        }
      };

      await chrome.declarativeNetRequest.updateDynamicRules({
        removeRuleIds: [1],
        addRules: [pximgRule]
      });
      // console.log('✅ DeclarativeNetRequest rules updated for Pixiv');
    } catch (e) {
      console.error('❌ Failed to update DNR rules:', e);
    }
  }

  /**
   * Create context menu
   */
  createContextMenu() {
    // Remove existing menu items first to avoid duplicates
    chrome.contextMenus.removeAll(() => {
      chrome.contextMenus.create({
        id: 'saveToImgVault',
        title: 'Save to ImgVault',
        contexts: ['image']
      }, () => {
        if (chrome.runtime.lastError) {
          // console.log('Context menu creation:', chrome.runtime.lastError.message);
        } else {
          // console.log('✅ Context menu created successfully');
        }
      });

      chrome.contextMenus.create({
        id: 'saveWrappedMediaToImgVault',
        title: 'Save to ImgVault',
        contexts: ['all'],
        documentUrlPatterns: [
          'https://www.behance.net/*',
          'https://behance.net/*',
          'https://www.instagram.com/*',
          'https://instagram.com/*',
          'https://www.skidrowreloaded.com/*',
          'https://skidrowreloaded.com/*'
        ]
      }, () => {
        if (chrome.runtime.lastError) {
          // console.log('Wrapped media context menu creation:', chrome.runtime.lastError.message);
        } else {
          // console.log('✅ Wrapped media context menu created successfully');
        }
      });
      


      chrome.contextMenus.create({
        id: 'saveLinkToImgVault',
        title: 'Save Link to ImgVault',
        contexts: ['page', 'link']
      }, () => {
        if (chrome.runtime.lastError) {
          // console.log('Save link context menu creation:', chrome.runtime.lastError.message);
        } else {
          // console.log('✅ Save link context menu created successfully');
        }
      });

      // Add menu item for paused YouTube video frame capture
      chrome.contextMenus.create({
        id: 'saveYouTubeFrameToImgVault',
        title: 'Save YouTube Frame to ImgVault',
        contexts: ['all'],
        documentUrlPatterns: [
          '*://*.youtube.com/*',
          '*://youtube.com/*',
          '*://youtu.be/*'
        ]
      }, () => {
        if (chrome.runtime.lastError) {
          // console.log('YouTube frame context menu creation:', chrome.runtime.lastError.message);
        } else {
          // console.log('✅ YouTube frame context menu created successfully');
        }
      });
    });
  }

  extractMetaImageFromHtml(html = '', baseUrl = '') {
    const patterns = [
      /<meta[^>]+property=["']og:image:secure_url["'][^>]+content=["']([^"']+)["'][^>]*>/i,
      /<meta[^>]+property=["']og:image:url["'][^>]+content=["']([^"']+)["'][^>]*>/i,
      /<meta[^>]+property=["']og:image["'][^>]+content=["']([^"']+)["'][^>]*>/i,
      /<meta[^>]+name=["']twitter:image:src["'][^>]+content=["']([^"']+)["'][^>]*>/i,
      /<meta[^>]+name=["']twitter:image["'][^>]+content=["']([^"']+)["'][^>]*>/i,
      /<meta[^>]+itemprop=["']image["'][^>]+content=["']([^"']+)["'][^>]*>/i,
      /<link[^>]+rel=["']image_src["'][^>]+href=["']([^"']+)["'][^>]*>/i,
    ];

    for (const pattern of patterns) {
      const match = html.match(pattern);
      const raw = (match?.[1] || '').trim();
      if (!raw) continue;
      try {
        return new URL(raw, baseUrl).toString();
      } catch (error) {
        continue;
      }
    }

    // Fallback: first meaningful image from HTML
    const imgMatches = [...html.matchAll(/<img[^>]+src=["']([^"']+)["'][^>]*>/gi)];
    for (const m of imgMatches) {
      const raw = String(m?.[1] || '').trim();
      if (!raw) continue;
      if (raw.startsWith('data:')) continue;
      if (/sprite|icon|logo|avatar|emoji/i.test(raw)) continue;
      try {
        return new URL(raw, baseUrl).toString();
      } catch (error) {
        continue;
      }
    }

    return '';
  }

  async getLinkPreviewFromTab(tabId, targetUrl = '') {
    if (!tabId) return '';
    try {
      const [{ result }] = await chrome.scripting.executeScript({
        target: { tabId },
        func: (url) => {
          try {
            const currentHref = window.location.href || '';
            if (url && currentHref && url !== currentHref) {
              // If link target differs from current page, this DOM may not match.
              // Still continue because some menu actions use page URL.
            }

            const fromMeta = (selector, attr = 'content') => {
              const el = document.querySelector(selector);
              const v = el?.getAttribute(attr)?.trim();
              return v || '';
            };

            const candidates = [
              fromMeta('meta[property="og:image:secure_url"]'),
              fromMeta('meta[property="og:image:url"]'),
              fromMeta('meta[property="og:image"]'),
              fromMeta('meta[name="twitter:image:src"]'),
              fromMeta('meta[name="twitter:image"]'),
              fromMeta('meta[itemprop="image"]'),
              fromMeta('link[rel="image_src"]', 'href'),
            ].filter(Boolean);

            // JSON-LD image fallback
            if (!candidates.length) {
              const ldScripts = Array.from(document.querySelectorAll('script[type="application/ld+json"]'));
              for (const s of ldScripts) {
                try {
                  const parsed = JSON.parse(s.textContent || '{}');
                  const entries = Array.isArray(parsed) ? parsed : [parsed];
                  for (const entry of entries) {
                    const image = entry?.image;
                    const imageUrl = Array.isArray(image) ? image[0] : image;
                    if (typeof imageUrl === 'string' && imageUrl.trim()) {
                      candidates.push(imageUrl.trim());
                      break;
                    }
                  }
                } catch {}
                if (candidates.length) break;
              }
            }

            if (candidates.length) {
              const resolved = new URL(candidates[0], document.baseURI).toString();
              return resolved;
            }

            // Last resort: biggest likely content image
            const imgs = Array.from(document.images || []);
            const ranked = imgs
              .map((img) => ({
                src: img.currentSrc || img.src || '',
                area: (img.naturalWidth || img.width || 0) * (img.naturalHeight || img.height || 0),
              }))
              .filter((x) => x.src && !x.src.startsWith('data:') && x.area > 15000)
              .sort((a, b) => b.area - a.area);

            if (ranked.length) {
              return new URL(ranked[0].src, document.baseURI).toString();
            }

            return '';
          } catch (e) {
            return '';
          }
        },
        args: [targetUrl]
      });

      return String(result || '');
    } catch (error) {
      return '';
    }
  }

  async fetchLinkPreviewImage(linkUrl = '', tabId = null) {
    const target = String(linkUrl || '').trim();
    if (!target) return '';

    // Best source: page DOM directly (works on JS-rendered pages).
    const tabPreview = await this.getLinkPreviewFromTab(tabId, target);
    if (tabPreview) {
      return tabPreview;
    }

    try {
      const response = await fetch(target, { redirect: 'follow' });
      if (!response.ok) return '';
      const finalUrl = response.url || target;
      const html = await response.text();
      return this.extractMetaImageFromHtml(html, finalUrl);
    } catch (error) {
      console.warn('⚠️ Failed to fetch link preview image:', error?.message || error);
      return '';
    }
  }

  /**
   * Self-healing link-preview refresh (2.19.38). Failure-triggered only:
   * the UI dispatches this when a link card's preview img errors and no
   * cached copy exists — never on vault/gallery open, never in bulk.
   *
   * Re-fetches the item's page and runs the SAME save-time extractor
   * (extractMetaImageFromHtml) — never a second parser. Then, per
   * planLinkPreviewRefresh: a fresh, different URL is stored (and the
   * retry gate is deleted via extraMetadataDeletes); a page with no
   * usable image, or one that still serves the dead URL, gets a retry
   * timestamp instead (7 days, no URL stored). A page FETCH failure is
   * not a no-image verdict — it throws, nothing is written and no gate is
   * set, so the item can re-scrape next session.
   *
   * @param {string} itemId
   * @param {string} [failedUrl] - the preview URL that just failed to load
   * @returns {Promise<{updated: boolean, linkPreviewImageUrl?: string, retryAt?: number, reason?: string}>}
   */
  async refreshLinkPreview(itemId = '', failedUrl = '') {
    const id = String(itemId || '').trim();
    if (!id) throw new Error('Item id is required');
    if (this.linkPreviewRefreshInFlight.has(id)) {
      return { updated: false, reason: 'in-flight' };
    }
    this.linkPreviewRefreshInFlight.add(id);
    try {
      const current = await this.storage.getImageById(id);
      if (!current) throw new Error('Item not found');
      const now = Date.now();
      if (isLinkPreviewRefreshGated(current, now)) {
        return { updated: false, reason: 'retry-gated', retryAt: getLinkPreviewRetryAt(current) };
      }
      const target = String(current.linkUrl || current.sourcePageUrl || '').trim();
      if (!target) throw new Error('Item has no link URL to re-scrape');

      let html = '';
      let finalUrl = target;
      try {
        const response = await fetch(target, { redirect: 'follow' });
        if (!response.ok) throw new Error(`page fetch failed: HTTP ${response.status}`);
        finalUrl = response.url || target;
        html = await response.text();
      } catch (error) {
        throw new Error(`Failed to fetch link page: ${error?.message || error}`);
      }

      const extracted = this.extractMetaImageFromHtml(html, finalUrl);
      const plan = planLinkPreviewRefresh({ item: current, extractedUrl: extracted, failedUrl, now });
      if (plan.action === 'update') {
        await this.storage.updateImage(id, {
          linkPreviewImageUrl: plan.url,
          extraMetadata: { ...(current.extraMetadata || {}) },
        }, { extraMetadataDeletes: [LINK_PREVIEW_RETRY_EXTRA_KEY] });
        return { updated: true, linkPreviewImageUrl: plan.url };
      }
      await this.storage.updateImage(id, {
        extraMetadata: { ...(current.extraMetadata || {}), [LINK_PREVIEW_RETRY_EXTRA_KEY]: plan.retryAt },
      });
      return { updated: false, reason: plan.reason, retryAt: plan.retryAt };
    } finally {
      this.linkPreviewRefreshInFlight.delete(id);
    }
  }

  /**
   * Handle context menu click
   * @param {chrome.contextMenus.OnClickData} info - Menu click info
   * @param {chrome.tabs.Tab} tab - Active tab
   */
  async handleContextMenuClick(info, tab) {
    console.log('[ImgVault][ContextMenu] Click received', {
      menuItemId: info?.menuItemId,
      srcUrl: info?.srcUrl || null,
      pageUrl: info?.pageUrl || null,
      linkUrl: info?.linkUrl || null,
      x: info?.x ?? null,
      y: info?.y ?? null,
      tabId: tab?.id ?? null,
      tabUrl: tab?.url || null,
    });

    if (info.menuItemId === 'saveLinkToImgVault') {
      console.log('[ImgVault][ContextMenu] Handling saveLinkToImgVault');
      const targetUrl = (info.linkUrl || info.pageUrl || tab?.url || '').trim();
      if (!targetUrl) {
        console.warn('[ImgVault][ContextMenu] No target URL for saveLinkToImgVault');
        return;
      }

      let faviconUrl = '';
      try {
        const parsed = new URL(targetUrl);
        faviconUrl = `${parsed.origin}/favicon.ico`;
      } catch (error) {
        faviconUrl = '';
      }

      const previewImageUrl = await this.fetchLinkPreviewImage(targetUrl, tab?.id || null);

      const alreadySaved = await this.storage.hasSavedLinkByUrl(targetUrl);
      if (alreadySaved) {
        if (tab?.id) {
          await this.updateActionIconForTab(tab.id, tab.url || targetUrl);
        }
        return;
      }

      await this.storage.saveImage({
        isLink: true,
        linkUrl: targetUrl,
        pageTitle: tab?.title || targetUrl,
        description: '',
        tags: [],
        collectionId: null,
        faviconUrl,
        linkPreviewImageUrl: previewImageUrl,
        lastVisitedAt: new Date().toISOString(),
      });

      if (tab?.id) {
        await this.updateActionIconForTab(tab.id, tab.url || targetUrl);
      }

      console.log('[ImgVault][ContextMenu] Link saved, opening gallery tab');
      await this.openOrFocusApp('/gallery', { reload: true });
      return;
    }

    if (info.menuItemId === 'saveToImgVault') {
      console.log('[ImgVault][ContextMenu] Handling saveToImgVault');
      // console.log('🎯 Context menu clicked!');
      // console.log('📸 info.srcUrl:', info.srcUrl);
      // console.log('📍 Page URL:', info.pageUrl || tab.url);

      const pageUrl = info.pageUrl || tab.url;
      let isWarning = isWarningSite(pageUrl);
      const warningSite = getSiteDisplayName(pageUrl, sitesConfig.warningSites);
      const isGood = isGoodQualitySite(pageUrl);
      const goodSite = getSiteDisplayName(pageUrl, sitesConfig.goodQualitySites);

      // Keep full media/data URLs intact. Truncating data URLs corrupts captured frames.
      const sanitizeText = (str, maxLength = 500) =>
        (str || '').replace(/[\u200B-\u200D\uFEFF]/g, '').substring(0, maxLength);
      const sanitizeUrl = (str) => {
        const cleaned = (str || '').replace(/[\u200B-\u200D\uFEFF]/g, '');
        return cleaned.startsWith('data:') ? cleaned : cleaned.substring(0, 4000);
      };

      const pendingData = {
        srcUrl: sanitizeUrl(info.srcUrl),
        originalSourceUrl: sanitizeUrl(info.srcUrl),
        pageUrl: sanitizeUrl(pageUrl),
        pageTitle: sanitizeText(tab.title),
        timestamp: Date.now(),
        isWarningSite: isWarning,
        warningSiteName: warningSite,
        isGoodQualitySite: isGood,
        goodQualitySiteName: goodSite
      };

      console.log('[ImgVault][ContextMenu] Prepared pending image data for saveToImgVault', {
        hasSrcUrl: Boolean(pendingData.srcUrl),
        srcUrlPreview: pendingData.srcUrl ? pendingData.srcUrl.substring(0, 200) : null,
        pageUrl: pendingData.pageUrl,
        pageTitle: pendingData.pageTitle,
      });

      // console.log('💾 Storing pending image data:', pendingData);

      await chrome.storage.local.set({
        pendingImage: pendingData
      });

      console.log('[ImgVault][ContextMenu] Stored pending image for saveToImgVault, opening gallery');

      // console.log('✅ Pending image stored!');
      
      // Open the gallery page instead of popup
      await this.openOrFocusApp('/gallery', { reload: true });
    } else if (info.menuItemId === 'saveWrappedMediaToImgVault') {
      console.log('[ImgVault][ContextMenu] Handling saveWrappedMediaToImgVault');
      let resolvedImageUrl = '';

      const storageData = await chrome.storage.local.get([
        'lastRightClickImageUrl',
        'lastRightClickTimestamp'
      ]);

      console.log('[ImgVault][ContextMenu] Stored right-click media lookup', {
        hasStoredUrl: Boolean(storageData.lastRightClickImageUrl),
        storedUrlPreview: storageData.lastRightClickImageUrl
          ? String(storageData.lastRightClickImageUrl).substring(0, 200)
          : null,
        ageMs: storageData.lastRightClickTimestamp
          ? Date.now() - storageData.lastRightClickTimestamp
          : null,
      });

      if (
        storageData.lastRightClickImageUrl &&
        storageData.lastRightClickTimestamp &&
        Date.now() - storageData.lastRightClickTimestamp < 5000
      ) {
        resolvedImageUrl = storageData.lastRightClickImageUrl;
        console.log('[ImgVault][ContextMenu] Using stored right-click media URL');
      }

      if (!resolvedImageUrl) {
        try {
          const response = await chrome.tabs.sendMessage(tab.id, {
            action: 'getClickedMedia',
            x: info.x || 0,
            y: info.y || 0
          });
          resolvedImageUrl = response?.imageUrl || '';
          console.log('[ImgVault][ContextMenu] Content script fallback response', {
            hasImageUrl: Boolean(resolvedImageUrl),
            imageUrlPreview: resolvedImageUrl ? resolvedImageUrl.substring(0, 200) : null,
          });
        } catch (error) {
          console.warn('[ImgVault][ContextMenu] Failed to resolve wrapped media from content script', error);
        }
      }

      if (!resolvedImageUrl) {
        try {
          const executionTarget = {
            tabId: tab.id,
            ...(typeof info.frameId === 'number' ? { frameIds: [info.frameId] } : {}),
          };

          const scriptResults = await chrome.scripting.executeScript({
            target: executionTarget,
            func: (pageHref) => {
              const getImageUrl = (img) =>
                img?.currentSrc || img?.src || img?.getAttribute?.('src') || '';

              const parseCarouselIndex = () => {
                try {
                  const parsedUrl = new URL(pageHref || window.location.href);
                  const rawIndex = parsedUrl.searchParams.get('img_index');
                  const numericIndex = Number.parseInt(rawIndex || '', 10);
                  return Number.isFinite(numericIndex) && numericIndex > 0 ? numericIndex - 1 : -1;
                } catch (_) {
                  return -1;
                }
              };

              const carouselIndex = parseCarouselIndex();

              const getVisibleArea = (element) => {
                const rect = element.getBoundingClientRect();
                return rect.width * rect.height;
              };

              const getInstagramCarouselCandidates = () =>
                Array.from(document.querySelectorAll('main article li[tabindex="-1"] ._aagv img, main article ._aagv img'))
                  .filter((img) => {
                    const rect = img.getBoundingClientRect();
                    return rect.width > 120 && rect.height > 120;
                  });

              const carouselCandidates = getInstagramCarouselCandidates();
              if (carouselIndex >= 0 && carouselCandidates[carouselIndex]) {
                const exactCarouselUrl = getImageUrl(carouselCandidates[carouselIndex]);
                if (exactCarouselUrl) {
                  return exactCarouselUrl;
                }
              }

              const selectors = [
                'main article li[tabindex="-1"] ._aagv img',
                'main article ._aagv img',
                'main article img[crossorigin="anonymous"]',
                'article ._aagv img',
                'img[crossorigin="anonymous"]',
              ];

              for (const selector of selectors) {
                const matches = Array.from(document.querySelectorAll(selector));
                const visibleMatch = matches.find((img) => {
                  const rect = img.getBoundingClientRect();
                  return rect.width > 120 && rect.height > 120;
                });
                const url = getImageUrl(visibleMatch || matches[0]);
                if (url) {
                  return url;
                }
              }

              const allImages = Array.from(document.images || [])
                .filter((img) => {
                  const rect = img.getBoundingClientRect();
                  return rect.width > 120 && rect.height > 120;
                })
                .sort((a, b) => getVisibleArea(b) - getVisibleArea(a));

              return getImageUrl(allImages[0]) || '';
            },
            args: [info.pageUrl || tab.url || ''],
          });

          resolvedImageUrl = scriptResults?.[0]?.result || '';
          console.log('[ImgVault][ContextMenu] Script injection fallback response', {
            hasImageUrl: Boolean(resolvedImageUrl),
            imageUrlPreview: resolvedImageUrl ? resolvedImageUrl.substring(0, 200) : null,
            frameId: typeof info.frameId === 'number' ? info.frameId : null,
          });
        } catch (error) {
          console.warn('[ImgVault][ContextMenu] Script injection fallback failed for wrapped media', error);
        }
      }

      if (!resolvedImageUrl) {
        console.warn('[ImgVault][ContextMenu] No wrapped media URL resolved, aborting');
        return;
      }

      const pageUrl = info.pageUrl || tab.url;
      const isWarning = isWarningSite(pageUrl);
      const warningSite = getSiteDisplayName(pageUrl, sitesConfig.warningSites);
      const isGood = isGoodQualitySite(pageUrl);
      const goodSite = getSiteDisplayName(pageUrl, sitesConfig.goodQualitySites);

      const sanitizeText = (str, maxLength = 500) =>
        (str || '').replace(/[\u200B-\u200D\uFEFF]/g, '').substring(0, maxLength);
      const sanitizeUrl = (str) =>
        (str || '').replace(/[\u200B-\u200D\uFEFF]/g, '').substring(0, 4000);

      const pendingData = {
        srcUrl: sanitizeUrl(resolvedImageUrl),
        originalSourceUrl: sanitizeUrl(resolvedImageUrl),
        pageUrl: sanitizeUrl(pageUrl),
        pageTitle: sanitizeText(tab.title),
        timestamp: Date.now(),
        isWarningSite: isWarning,
        warningSiteName: warningSite,
        isGoodQualitySite: isGood,
        goodQualitySiteName: goodSite
      };

      console.log('[ImgVault][ContextMenu] Prepared pending image data for saveWrappedMediaToImgVault', {
        hasSrcUrl: Boolean(pendingData.srcUrl),
        srcUrlPreview: pendingData.srcUrl ? pendingData.srcUrl.substring(0, 200) : null,
        pageUrl: pendingData.pageUrl,
        pageTitle: pendingData.pageTitle,
      });

      await chrome.storage.local.set({
        pendingImage: pendingData
      });

      console.log('[ImgVault][ContextMenu] Stored pending image for wrapped media');

      await chrome.storage.local.remove(['lastRightClickImageUrl', 'lastRightClickTimestamp']);
      console.log('[ImgVault][ContextMenu] Cleared right-click media cache, opening gallery');

      await this.openOrFocusApp('/gallery', { reload: true });
    } else if (info.menuItemId === 'saveBackgroundToImgVault') {
      console.log('[ImgVault][ContextMenu] Handling saveBackgroundToImgVault');
      // console.log('🎯 Background image context menu clicked!');

      // Try to get the image URL from storage (set by content script on right-click)
      const storageData = await chrome.storage.local.get(['lastRightClickImageUrl', 'lastRightClickTimestamp']);

      let imageUrl = null;

      // Check if we have a recent right-click image (within 2 seconds)
      if (storageData.lastRightClickImageUrl &&
          storageData.lastRightClickTimestamp &&
          Date.now() - storageData.lastRightClickTimestamp < 2000) {
        imageUrl = storageData.lastRightClickImageUrl;
        console.log('[ImgVault][ContextMenu] Using stored background image URL', {
          imageUrlPreview: String(imageUrl).substring(0, 200)
        });
        // console.log('🎨 Using stored right-click image URL:', imageUrl);
      }

      // If no stored URL, try content script
      if (!imageUrl) {
        try {
          const response = await chrome.tabs.sendMessage(tab.id, {
            action: 'getBackgroundImage',
            x: info.x || 0,
            y: info.y || 0
          });

          if (response && response.imageUrl) {
            imageUrl = response.imageUrl;
            console.log('[ImgVault][ContextMenu] Content script resolved background image URL', {
              imageUrlPreview: String(imageUrl).substring(0, 200)
            });
            // console.log('🎨 Got image from content script:', imageUrl);
          }
        } catch (error) {
          console.warn('[ImgVault][ContextMenu] Content script did not resolve background image', error);
          // console.log('⚠️ Content script not responding:', error.message);
        }
      }

      // If still no URL, try inline script as fallback
      if (!imageUrl) {
        // console.log('⚠️ No stored URL, using inline script fallback...');
        try {
          const results = await chrome.scripting.executeScript({
            target: { tabId: tab.id },
            func: () => {
              // Try to find elements with background images
              const elements = document.querySelectorAll('[data-cover-image-url-set], [style*="background-image"]');

              for (const el of elements) {
                const coverImageUrlSet = el.getAttribute('data-cover-image-url-set');
                if (coverImageUrlSet) {
                  const urls = coverImageUrlSet.split(',').map(s => s.trim().split(' ')[0]);
                  return urls[0];
                }

                const style = el.getAttribute('style');
                if (style && style.includes('background-image')) {
                  const match = style.match(/background-image:\s*url\(['"]?(.+?)['"]?\)/);
                  if (match) return match[1];
                }
              }

              return null;
            }
          });

          if (results && results[0] && results[0].result) {
            imageUrl = results[0].result;
            console.log('[ImgVault][ContextMenu] Inline script fallback resolved background image URL', {
              imageUrlPreview: String(imageUrl).substring(0, 200)
            });
            // console.log('🎨 Found image with inline script:', imageUrl);
          }
        } catch (error) {
          console.warn('[ImgVault][ContextMenu] Inline script fallback failed for background image', error);
          // console.error('❌ Inline script failed:', error);
        }
      }

      if (imageUrl) {
        const pageUrl = info.pageUrl || tab.url;
        const isWarning = isWarningSite(pageUrl);
        const warningSite = getSiteDisplayName(pageUrl, sitesConfig.warningSites);
        const isGood = isGoodQualitySite(pageUrl);
        const goodSite = getSiteDisplayName(pageUrl, sitesConfig.goodQualitySites);

        // Sanitize all string data to avoid Unicode issues
        const sanitizeString = (str) => (str || '').replace(/[\u200B-\u200D\uFEFF]/g, '').substring(0, 500);

        const pendingData = {
          srcUrl: sanitizeString(imageUrl),
          pageUrl: sanitizeString(pageUrl),
          pageTitle: sanitizeString(tab.title),
          timestamp: Date.now(),
          isBackgroundImage: true,
          isWarningSite: isWarning,
          warningSiteName: warningSite,
          isGoodQualitySite: isGood,
          goodQualitySiteName: goodSite
        };

        // console.log('💾 Storing background image data:', pendingData);

        await chrome.storage.local.set({
          pendingImage: pendingData
        });

        console.log('[ImgVault][ContextMenu] Stored pending image for background image, opening gallery', {
          hasSrcUrl: Boolean(pendingData.srcUrl),
          srcUrlPreview: pendingData.srcUrl ? pendingData.srcUrl.substring(0, 200) : null,
        });

        // Clear the stored right-click URL
        await chrome.storage.local.remove(['lastRightClickImageUrl', 'lastRightClickTimestamp']);

        // console.log('✅ Background image stored!');

        await this.openOrFocusApp('/gallery', { reload: true });
      } else {
        console.warn('[ImgVault][ContextMenu] No background image found after all fallbacks');
        // console.log('❌ No background image found');
      }
    } else if (info.menuItemId === 'saveYouTubeFrameToImgVault') {
      try {
        const frameId = Number.isInteger(info.frameId) ? info.frameId : undefined;
        let response = null;

        try {
          response = await chrome.tabs.sendMessage(
            tab.id,
            { action: 'getYouTubeCaptureImage' },
            frameId !== undefined ? { frameId } : undefined
          );
        } catch (messageError) {
          // console.log('⚠️ Content script message failed, trying script injection fallback:', messageError.message);
        }

        // Fallback when content script is unavailable in the clicked frame
        if (!response?.imageUrl) {
          const executionTarget = { tabId: tab.id };
          if (frameId !== undefined && frameId >= 0) {
            executionTarget.frameIds = [frameId];
          }

          const scriptResults = await chrome.scripting.executeScript({
            target: executionTarget,
            func: () => {
              const host = window.location.hostname;
              const isYouTubeMusic = host.includes('music.youtube.com');

              // Prefer a video that is actually decoded; YouTube can list an
              // empty ad/preview <video> ahead of the real player in DOM order,
              // and querySelector('video') used to grab that dead one.
              const usable = Array.from(document.querySelectorAll('video'))
                .filter((v) => v && v.readyState >= 2 && v.videoWidth && v.videoHeight)
                .sort((a, b) => (b.videoWidth * b.videoHeight) - (a.videoWidth * a.videoHeight));
              const video = usable[0] || null;

              if (video) {
                const width = video.videoWidth;
                const height = video.videoHeight;

                if (width && height) {
                  try {
                    const canvas = document.createElement('canvas');
                    canvas.width = width;
                    canvas.height = height;
                    const ctx = canvas.getContext('2d');
                    if (ctx) {
                      ctx.drawImage(video, 0, 0, width, height);
                      return { imageUrl: canvas.toDataURL('image/png') };
                    }
                    return { imageUrl: null, error: 'canvas 2D context unavailable' };
                  } catch (error) {
                    return {
                      imageUrl: null,
                      error: `canvas blocked (${error?.name || 'Error'}: ${error?.message || 'unknown'})`,
                    };
                  }
                }
                return { imageUrl: null, error: `video has no dimensions (readyState ${video.readyState})` };
              }

              const anyVideo = document.querySelector('video');
              if (anyVideo) {
                return { imageUrl: null, error: `video not ready (readyState ${anyVideo.readyState})` };
              }

              if (isYouTubeMusic) {
                const directArtwork = document.querySelector('yt-img-shadow#thumbnail img#img, ytmusic-player yt-img-shadow#thumbnail img, ytmusic-player-bar yt-img-shadow#thumbnail img, ytmusic-player #thumbnail img#img');
                if (directArtwork?.src) return { imageUrl: directArtwork.src };

                const ogImage = document.querySelector('meta[property="og:image"]')?.getAttribute('content');
                if (ogImage) return { imageUrl: ogImage };

                const candidates = Array.from(document.querySelectorAll('img[src*="ytimg.com"], img[src]'))
                  .filter((img) => (img.naturalWidth || 0) >= 120 && (img.naturalHeight || 0) >= 120 && !!img.src)
                  .sort((a, b) => ((b.naturalWidth || 0) * (b.naturalHeight || 0)) - ((a.naturalWidth || 0) * (a.naturalHeight || 0)));

                if (candidates.length > 0) {
                  return { imageUrl: candidates[0].src };
                }
              }

              return { imageUrl: null, error: 'No capture source found' };
            }
          });

          response = scriptResults?.[0]?.result || null;
        }

        if (!response?.imageUrl) {
          // The in-page capture failed (no video, video not decoded yet, or the
          // canvas was tainted by cross-origin media — YouTube toggles this per
          // surface). The frame the user wants is PAUSED and on screen, so a
          // compositor-level visible-tab capture gets it regardless. This is a
          // genuinely different capture engine, so label it loudly below.
          try {
            const visibleDataUrl = await chrome.tabs.captureVisibleTab(tab.windowId, { format: 'png' });
            if (visibleDataUrl) {
              console.warn(
                '[ImgVault][YouTubeFrame] In-page canvas capture failed (' +
                  (response?.error || 'unknown') +
                  ') — used visible-tab capture instead.'
              );
              response = { imageUrl: visibleDataUrl, viaVisibleTab: true, error: response?.error || null };
            }
          } catch (capError) {
            console.error('[ImgVault][YouTubeFrame] Visible-tab capture also failed:', capError?.message || capError);
          }
        }

        if (!response?.imageUrl) {
          // Never a silent no-op: tell the user exactly why the frame was not saved.
          const reason = response?.error || 'unknown reason';
          console.error('[ImgVault][YouTubeFrame] Frame capture failed:', reason);
          try {
            await chrome.notifications.create({
              type: 'basic',
              iconUrl: chrome.runtime.getURL('icons/1.png'),
              title: 'ImgVault — YouTube frame not saved',
              message: `Could not capture the frame: ${reason}. Pause the video and try again.`,
              priority: 2,
            });
          } catch (_) {}
          return;
        }

        if (response.viaVisibleTab) {
          // Loud label for the second capture method (no-fallback rule).
          try {
            await chrome.notifications.create({
              type: 'basic',
              iconUrl: chrome.runtime.getURL('icons/1.png'),
              title: 'ImgVault — frame saved via visible-tab capture',
              message: 'The in-page canvas was unavailable, so the frame was captured from the visible tab instead.',
              priority: 1,
            });
          } catch (_) {}
        }

        const pageUrl = info.pageUrl || tab.url;
        const isWarning = isWarningSite(pageUrl);
        const warningSite = getSiteDisplayName(pageUrl, sitesConfig.warningSites);
        const isGood = isGoodQualitySite(pageUrl);
        const goodSite = getSiteDisplayName(pageUrl, sitesConfig.goodQualitySites);

        // Keep full media/data URLs intact. Truncating data URLs corrupts captured frames.
        const sanitizeText = (str, maxLength = 500) =>
          (str || '').replace(/[\u200B-\u200D\uFEFF]/g, '').substring(0, maxLength);
        const sanitizeUrl = (str) => {
          const cleaned = (str || '').replace(/[\u200B-\u200D\uFEFF]/g, '');
          return cleaned.startsWith('data:') ? cleaned : cleaned.substring(0, 4000);
        };
        const inferredFileName = response.imageUrl?.startsWith('data:')
          ? 'youtube-frame.png'
          : '';

        const pendingData = {
          srcUrl: sanitizeUrl(response.imageUrl),
          originalSourceUrl: sanitizeUrl(info.srcUrl || pageUrl),
          pageUrl: sanitizeUrl(pageUrl),
          pageTitle: sanitizeText(tab.title),
          fileName: inferredFileName,
          timestamp: Date.now(),
          isYouTubeFrame: true,
          isWarningSite: isWarning,
          warningSiteName: warningSite,
          isGoodQualitySite: isGood,
          goodQualitySiteName: goodSite
        };

        // console.log('💾 Storing YouTube frame image data:', pendingData);
        try {
          await chrome.storage.local.set({ pendingImage: pendingData });
        } catch (storageError) {
          // The frame is a multi-MB PNG data URL; storage.local has a 10MB
          // default quota and accumulated upload logs can exhaust it. Surface
          // the real cause instead of the generic 'Failed to capture' below.
          throw new Error(
            `Could not stage the captured frame for upload (chrome.storage.local: ${storageError?.message || storageError}). ` +
            'Clear extension site data or restart the extension, then try again.'
          );
        }

        await this.openOrFocusApp('/gallery', { reload: true });
      } catch (error) {
        console.error('❌ Failed to capture YouTube frame:', error);
      }
    }
  }

  /**
   * Set the in-memory vault master key (imported from raw bytes sent by the page)
   * and mirror it into session storage. Only holds while the vault is unlocked;
   * cleared on vaultClearMasterKey.
   */
  async setVaultMasterKey(keyB64) {
    // A new (or cleared) session must be allowed to re-report fallbacks.
    this._vaultReadNotified = new Set();
    if (!keyB64) {
      await this.clearVaultMasterKey();
      return;
    }
    await this.importVaultMasterKey(keyB64);
    await chrome.storage.session.set({ [VAULT_MASTER_KEY_SESSION_SLOT]: keyB64 });
  }

  /**
   * Import raw key bytes into memory WITHOUT touching session storage or the
   * notification dedupe. Self-heal uses this so a worker that napped does not
   * re-report every fallback it already told the user about.
   */
  async importVaultMasterKey(keyB64) {
    const raw = Uint8Array.from(atob(keyB64), (c) => c.charCodeAt(0));
    this.vaultMasterKey = await crypto.subtle.importKey(
      'raw',
      raw,
      { name: 'AES-GCM', length: 256 },
      true,
      ['encrypt', 'decrypt']
    );
  }

  /**
   * Lock from the service worker side: memory, session copy and every plaintext
   * artifact derived from the key all go together (2.12.85).
   */
  async clearVaultMasterKey() {
    this.vaultMasterKey = null;
    this._vaultReadNotified = new Set();
    await chrome.storage.session.remove(VAULT_MASTER_KEY_SESSION_SLOT).catch(() => {});
    // Cached plaintext must never outlive the key (2.12.85).
    this.clearPlaintextCache();
  }

  /**
   * Rehydrate the master key after an MV3 idle restart.
   * The key used to live only in worker memory, so ~30s of idle made every vault
   * action report 'locked' until the page reloaded and re-sent it. Session
   * storage outlives the eviction, so any gate can heal itself first.
   * Returns whether the vault is unlocked afterwards.
   */
  async ensureVaultMasterKey() {
    if (this.vaultMasterKey) return true;
    let keyB64 = null;
    try {
      const stored = await chrome.storage.session.get(VAULT_MASTER_KEY_SESSION_SLOT);
      keyB64 = stored?.[VAULT_MASTER_KEY_SESSION_SLOT];
    } catch (error) {
      // no session copy readable = no way to heal; the gates still fail loudly
      // with "vault is locked", which is the action the user has to take.
      console.error('[Vault] Could not read the session master key:', error?.message || error);
      return false;
    }
    if (!keyB64) return false;
    try {
      await this.importVaultMasterKey(keyB64);
    } catch (error) {
      // An unimportable slot means the session copy is garbage; the vault really
      // is locked, so drop it and let the gates say so instead of retrying it.
      console.error('[Vault] Session master key could not be imported:', error?.message || error);
      await this.clearVaultMasterKey();
      return false;
    }
    console.log('[Vault] Master key rehydrated from session storage after worker restart');
    return true;
  }

  /**
   * Export the raw master key bytes (base64) so any extension page can hydrate
   * its own in-memory session. The key only lives here while the vault is
   * unlocked, so this is a no-op (null) when locked.
   */
  async getVaultMasterKeyB64() {
    await this.ensureVaultMasterKey();
    if (!this.vaultMasterKey) return null;
    const raw = new Uint8Array(await crypto.subtle.exportKey('raw', this.vaultMasterKey));
    let binary = '';
    for (let i = 0; i < raw.length; i += 1) binary += String.fromCharCode(raw[i]);
    return btoa(binary);
  }

  /**
   * Vault status for the UI: configured? currently unlocked?
   */
  async getVaultStatus() {
    await this.ensureVaultMasterKey();
    const config = await this.storage.getVaultConfig().catch(() => null);
    return {
      configured: Boolean(config?.wrappedMasterKey || config?.passHash),
      encryptionCapable: Boolean(config?.wrappedMasterKey),
      unlocked: Boolean(this.vaultMasterKey),
    };
  }

  /**
   * Unlock the vault from a passcode (used by the gallery upload flow when the
   * user turns on "Upload to Secret Vault" while the vault is locked).
   * Verifies the passcode, unwraps the master key, holds it in memory.
   * Returns true on success, throws a clear error otherwise.
   */
  async unlockVaultWithPasscode(passcode) {
    const config = await this.storage.getVaultConfig().catch(() => null);
    if (!config) {
      throw new Error('Secret Vault is not set up yet. Open the Vault page to create a passcode first.');
    }

    if (config.wrappedMasterKey) {
      const passHash = await hashVaultPasscode(passcode, config.salt);
      if (passHash !== config.passHash) {
        throw new Error('Wrong passcode.');
      }
      const masterKey = await unwrapMasterKey(config, passcode);
      const raw = new Uint8Array(await crypto.subtle.exportKey('raw', masterKey));
      const keyB64 = btoa(String.fromCharCode(...raw));
      await this.setVaultMasterKey(keyB64);
      return { keyB64 };
    }

    // Legacy vault (no wrapped key yet): verify passcode and upgrade it in place.
    const passHash = await hashVaultPasscode(passcode, config.salt);
    if (passHash !== config.passHash) {
      throw new Error('Wrong passcode.');
    }
    const upgraded = await createVaultConfig(passcode);
    const newConfig = {
      ...config,
      kdfSalt: upgraded.kdfSalt,
      kdfIterations: upgraded.kdfIterations,
      wrappedMasterKey: upgraded.wrappedMasterKey,
      vaultVersion: upgraded.vaultVersion,
    };
    const masterKey = await unwrapMasterKey(newConfig, passcode);
    const raw = new Uint8Array(await crypto.subtle.exportKey('raw', masterKey));
    const keyB64 = btoa(String.fromCharCode(...raw));
    await this.setVaultMasterKey(keyB64);
    await this.storage.saveVaultConfig(newConfig);
    return { keyB64 };
  }

  /**
   * Encrypt a media blob for a vaulted item and upload it to the selected vault
   * blob hosts (any vaultBlobHost service from the catalog) as a flat opaque
   * blob. Uploads a copy to EVERY selected host so the item survives a single
   * host losing the file. Requires the vault to be unlocked (master key in
   * memory).
   * @param {string|string[]} [vaultHosts=DEFAULT_VAULT_BLOB_HOST] - host(s) that store the encrypted .bin
   * @returns {Promise<{encryptedBlobUrl:string, encryptedBlobFileId:string, encryptedMetadata:string, encryptedMimeType:string, encryptedFileName:string, vaultHost:string, vaultHosts:string[], encryptedBlobHosts:Array}>}
   */
  async encryptAndUploadVaultedBlob(blob, metadata = {}, onProgress, vaultHosts = DEFAULT_VAULT_BLOB_HOST) {
    await this.ensureVaultMasterKey();
    if (!this.vaultMasterKey) {
      throw new Error('Secret Vault is locked. Unlock it before saving encrypted items.');
    }

    if (typeof onProgress === 'function') {
      onProgress({ loaded: 0, total: 1, percent: 0, stage: 'encrypt' });
    }

    const encryptedBlob = await encryptBlob(this.vaultMasterKey, blob, (p) => {
      if (typeof onProgress === 'function') {
        onProgress({ ...p, stage: 'encrypt' });
      }
    });
    const encryptedMetadata = await encryptMetadata(this.vaultMasterKey, metadata);

    const targetHosts = normalizeVaultBlobHostKeys(vaultHosts);
    // Telegram's getFile read-back caps its vault copies at 20 MB — checked on the
    // ENCRYPTED size, before any host is touched, so an over-cap selection can
    // never leave half the copies sitting on the other accounts. Over 20 MB the
    // copy goes through the native host (MTProto) instead — upload AND read both,
    // because a Telethon-uploaded file has no Bot API file_id — so probe the host
    // first (directly: the worker IS the native-host command route, no
    // self-messaging needed): the answer decides whether Telegram can take it.
    let hasNativeHost = false;
    let nativeProbeError = '';
    if (targetHosts.includes('telegram') && encryptedBlob.size > TELEGRAM_GETFILE_MAX_BYTES) {
      try {
        await this.handleNativeHostCommand('ping', {});
        hasNativeHost = true;
        console.log(`[VAULT] Native host reachable — the Telegram vault copy (${this.formatBytes(encryptedBlob.size)}) goes via MTProto; the Bot API only reads files back up to 20 MB.`);
      } catch (probeError) {
        nativeProbeError = probeError?.message || String(probeError);
      }
    }
    assertVaultBlobHostSizes(targetHosts, encryptedBlob.size, undefined, { hasNativeHost, nativeProbeError });

    if (typeof onProgress === 'function') {
      onProgress({ loaded: 0, total: 1, percent: 50, stage: 'upload' });
    }

    const opaqueName = `${Array.from(crypto.getRandomValues(new Uint8Array(16)))
      .map((b) => b.toString(16).padStart(2, '0')).join('')}.bin`;

    const settings = await this.getMergedVideoHostSettings();
    const copies = [];
    for (const targetHost of targetHosts) {
      const service = getVaultBlobHostServices().find((s) => s.key === targetHost);
      if (!service) {
        throw new Error(`Vault blob host "${targetHost}" is not supported.`);
      }
      if (service.isConfigured && !service.isConfigured(settings)) {
        throw new Error(`${service.label} is not configured. Encrypted vault items need a ${service.label} account.`);
      }
      const uploader = this[service.uploaderKey];
      if (!uploader) {
        throw new Error(`Vault blob uploader for "${service.label}" is not wired.`);
      }
      // NOTE: must use the fetch-based upload() here — XHR is not available in
      // the MV3 service worker context (uploadWithProgress uses XMLHttpRequest).
      // Telegram vault blobs are documents: the Bot API ceiling is the 20 MB
      // getFile read-back cap, not the 50 MB sendVideo cap — so the native
      // route kicks in above 20 MB for telegram only.
      const result = await service.upload({
        uploader,
        blob: encryptedBlob,
        settings,
        data: targetHost === 'telegram'
          ? { fileName: opaqueName, nativeAboveBytes: TELEGRAM_GETFILE_MAX_BYTES }
          : { fileName: opaqueName },
      });
      copies.push(buildVaultBlobCopy(targetHost, result));
    }

    if (typeof onProgress === 'function') {
      onProgress({ loaded: 1, total: 1, percent: 95, stage: 'saving' });
    }

    const primary = copies[0] || {};
    return {
      // Durable URL as the primary blob URL: udrop/terabox store the watch page
      // (their signed download_url expires, so every read regenerates it from
      // encryptedBlobFileId); telegram stores its platform-local byte route.
      encryptedBlobUrl: primary.encryptedBlobUrl || '',
      encryptedBlobWatchUrl: primary.encryptedBlobWatchUrl || '',
      encryptedBlobFileId: primary.encryptedBlobFileId || '',
      // telegram deletes its copy by post id; mirrored top-level so a legacy
      // single-copy row (no encryptedBlobHosts) is still deletable.
      encryptedBlobMessageId: primary.encryptedBlobMessageId || '',
      encryptedBlobHosts: copies,
      encryptedMetadata,
      encryptedMimeType: blob.type || 'application/octet-stream',
      encryptedFileName: opaqueName,
      vaultHost: primary.host || DEFAULT_VAULT_BLOB_HOST,
      vaultHosts: copies.map((c) => c.host),
    };
  }

  /**
   * Resolve a fresh, unexpired download URL for a vaulted blob file id,
   * dispatching to the host the encrypted blob is stored on.
   * @param {string} url - stored blob URL (fallback if regeneration fails)
   * @param {string} fileId
   * @param {string} [vaultHost=DEFAULT_VAULT_BLOB_HOST] - host the encrypted blob lives on
   * @param {string} [fileName=''] - opaque file name (used by terabox lookup)
   */
  async resolveVaultDownloadUrl(url, fileId, vaultHost = DEFAULT_VAULT_BLOB_HOST, fileName = '') {
    const host = String(vaultHost || DEFAULT_VAULT_BLOB_HOST).toLowerCase();
    const service = getVaultBlobHostServices().find((s) => s.key === host);
    if (!service?.vaultDownloadUrl) return url;
    try {
      const settings = await this.getMergedVideoHostSettings();
      const fresh = await service.vaultDownloadUrl({ url, fileId, fileName, settings });
      if (fresh && fresh !== url) return fresh;
    } catch (err) {
      console.warn(`[Vault] ${service.label} download URL regeneration failed:`, err.message);
    }
    return url;
  }

  /**
   * Decrypt a vaulted blob (fetched from the encrypted blob URL) and return the
   * plaintext Blob. Requires unlocked vault. Regenerates the host's download URL
   * (udrop or terabox) if the stored one is stale.
   * @param {string} url - primary encrypted blob URL (first chunk)
   * @param {string} mimeType
   * @param {string} fileId
   * @param {Array<{url:string,fileId:string,size:number}>} [chunks] - optional
   *   full chunk list; when present, fetch all chunks in parallel and join.
   * @param {string} [vaultHost=DEFAULT_VAULT_BLOB_HOST] - host the encrypted blob lives on
   * @param {string} [fileName=''] - opaque file name (terabox dlink lookup)
   * @param {Function} [onProgress] - ({loaded,total,stage}) stage: 'download'|'decrypt'
   * @param {Array} [hostCopies] - optional per-host copies
   *   [{host, encryptedBlobUrl, encryptedBlobFileId}]; when present, each chunk
   *   fetch tries every copy (redundancy across vault blob hosts).
   */
  async decryptVaultBlob(url, mimeType = 'application/octet-stream', fileId = '', chunks = [], vaultHost = DEFAULT_VAULT_BLOB_HOST, fileName = '', onProgress = null, hostCopies = null, itemId = '') {
    await this.ensureVaultMasterKey();
    if (!this.vaultMasterKey) {
      throw new Error('Secret Vault is locked. Unlock it before viewing encrypted items.');
    }
    if (!url && !Array.isArray(hostCopies)) {
      throw new Error('Encrypted item has no blob URL.');
    }

    const effectiveChunks = Array.isArray(chunks) && chunks.length > 0
      ? chunks
      : [{ url, fileId, size: 0 }];

    const emit = (loaded, total, stage) => {
      if (typeof onProgress === 'function') {
        onProgress({ loaded, total, percent: total ? Math.round((loaded / total) * 100) : null, stage });
      }
    };

    const candidatesFor = (chunk) => {
      const base = [{ url: chunk.url, fileId: chunk.fileId, host: vaultHost }];
      if (Array.isArray(hostCopies) && hostCopies.length > 0) {
        return hostCopies.map((c) => ({
          url: c.encryptedBlobUrl || c.url || '',
          fileId: c.encryptedBlobFileId || c.fileId || '',
          host: c.host || vaultHost,
        }));
      }
      return base;
    };

    const streamToBlob = async (resp, chunkSize) => {
      const expected = Number(chunkSize) || Number(resp.headers?.get('content-length')) || 0;
      if (resp.body && resp.body.getReader) {
        const reader = resp.body.getReader();
        const received = [];
        let loaded = 0;
        for (;;) {
          const { done, value } = await reader.read();
          if (done) break;
          received.push(value);
          loaded += value.byteLength;
          emit(loaded, expected, 'download');
        }
        const bytes = new Uint8Array(loaded);
        let off = 0;
        for (const part of received) {
          bytes.set(part, off);
          off += part.byteLength;
        }
        return new Blob([bytes], { type: 'application/octet-stream' });
      }
      return resp.blob();
    };

    const fetchOne = async (chunk, index) => {
      const candidates = candidatesFor(chunk);
      const primaryHost = String(candidates[0]?.host || '').toLowerCase();
      const failures = [];
      let lastErr;
      for (let ci = 0; ci < candidates.length; ci += 1) {
        const candidate = candidates[ci];
        const served = () => {
          if (ci > 0) {
            this._noteVaultReadFallback(itemId, {
              host: String(candidate.host || '').toLowerCase(),
              primaryHost,
              failures,
            });
          }
        };
        // A Telethon-uploaded Telegram copy stores `native-<messageId>` — the
        // Bot API has no file_id for it, so the stored URL (a t.me post page)
        // would fetch HTML, not bytes. The whole blob comes through the
        // native host instead, BEFORE any URL is touched; a failure here
        // falls through to the next copy like any other host failure.
        if (String(candidate.host || '').toLowerCase() === 'telegram' && isNativeTelegramFileId(candidate.fileId)) {
          try {
            const messageId = nativeTelegramMessageId(candidate.fileId);
            if (!messageId) throw new Error(`malformed native file id (${candidate.fileId}) — no message id to read`);
            const settings = await this.getMergedVideoHostSettings();
            const channel = String(settings?.telegramChannel || '').trim();
            if (!channel) throw new Error('telegram vault read needs the channel in Settings → API Keys');
            const bytes = await downloadTelegramFileNative({ messageId, channel, offset: 0, length: 0 });
            emit(bytes.length, bytes.length, 'download');
            served();
            return new Blob([bytes], { type: 'application/octet-stream' });
          } catch (err) {
            lastErr = err;
            failures.push(`telegram: ${err?.message || err}`);
            continue;
          }
        }
        if (!candidate.url) continue;
        // 1) stored URL first
        try {
          const resp = await fetch(candidate.url);
          if (!resp.ok) throw new Error(`HTTP ${resp.status}`);
          const blob = await streamToBlob(resp, chunk.size);
          served();
          return blob;
        } catch (_) {
          lastErr = _;
          failures.push(`${candidate.host}: ${_?.message || _}`);
        }
        // 2) try a regenerated fresh URL for this copy (signed URLs expire)
        try {
          const fresh = await this.resolveVaultDownloadUrl(candidate.url, candidate.fileId, candidate.host, fileName);
          if (fresh && fresh !== candidate.url) {
            const resp = await fetch(fresh);
            if (resp.ok) {
              const blob = await streamToBlob(resp, chunk.size);
              served();
              return blob;
            }
          }
        } catch (_2) {
          lastErr = _2;
        }
      }
      throw new Error(`Failed to fetch encrypted chunk ${index} from ${candidates.map((c) => c.host).join(', ')}${lastErr ? ` (${lastErr.message})` : ''}`);
    };

    let encryptedBlob;
    if (effectiveChunks.length === 1) {
      encryptedBlob = await fetchOne(effectiveChunks[0], 0);
    } else {
      const blobs = await Promise.all(effectiveChunks.map((c, i) => fetchOne(c, i)));
      const total = blobs.reduce((n, b) => n + b.size, 0);
      encryptedBlob = new Blob(blobs, { type: 'application/octet-stream' });
      void total;
    }

    emit(encryptedBlob.size, encryptedBlob.size, 'decrypt');
    const plain = await decryptBlob(this.vaultMasterKey, encryptedBlob, mimeType, (p) => {
      emit(p.loaded || 0, p.total || encryptedBlob.size, 'decrypt');
    });
    emit(plain.size, plain.size, 'decrypt');
    return plain;
  }

  /**
   * Probe whether a vaulted blob is chunked (IVG1) — streamable — or legacy
   * single-shot (needs full decrypt).
   * @returns {Promise<{chunked:boolean,total?:number,chunkSize?:number}>}
   */
  /**
   * Fetch a PLAINTEXT byte range of a vault blob, downloading and decrypting
   * only the encrypted chunks that cover it (2.12.88). A preview needs moov +
   * one frame, not the movie — this is the "spec of a moment" path: ~16MiB of
   * host reads for a 143MiB file instead of the whole blob.
   * @returns {Promise<Uint8Array>} plaintext bytes for [start, end]
   */
  async fetchVaultPlaintextRange({ id = '', copies = [], fileName = '', start = 0, end = 0 } = {}) {
    await this.ensureVaultMasterKey();
    if (!this.vaultMasterKey) {
      throw new Error('Vault is locked. Unlock the vault first.');
    }
    if (!id || !Array.isArray(copies) || copies.length === 0) {
      throw new Error('fetchVaultPlaintextRange: id and copies are required');
    }
    const item = { id, encryptedBlobUrl: copies[0]?.encryptedBlobUrl || '' };
    const layout = await this._resolveBlobLayout(item, copies, fileName);
    if (!layout) {
      throw new Error('Legacy (non-chunked) vault blob — plaintext ranges are unavailable');
    }
    const { total, chunkSize } = layout;
    const rangeLayout = getVaultChunkLayout(total, chunkSize);
    const s = Math.max(0, Math.min(start, total - 1));
    const e = Math.max(s, Math.min(end, total - 1));
    // chrome.runtime.sendMessage caps a response at 64MiB. A legit preview read
    // is at most a 32MiB moov window (the growth loop), a head/tail chunk
    // (8MiB), or one frame (well under 4MiB); a request for more means the
    // locator computed a bogus range. Fail loudly here rather than blowing the
    // channel with a 67MiB allocation.
    const MAX_RANGE_BYTES = 40 * 1024 * 1024;
    if (e - s + 1 > MAX_RANGE_BYTES) {
      throw new Error(
        `plaintext range ${s}-${e} is ${Math.round((e - s + 1) / 1048576)}MiB — exceeds the ` +
        `${MAX_RANGE_BYTES / 1048576}MiB message cap; the frame locator returned a bogus range`
      );
    }
    const firstChunk = Math.floor(s / chunkSize);
    const lastChunk = Math.floor(e / chunkSize);
    console.log(`[Vault] fetchPlaintextRange ${id} ${s}-${e} (${e - s + 1}B) chunks ${firstChunk}..${lastChunk} total=${total} chunkSize=${chunkSize}`);
    const out = new Uint8Array(e - s + 1);
    let writeAt = 0;
    for (let i = firstChunk; i <= lastChunk; i++) {
      // The head read and the chosen frame often share a chunk; the tail read
      // and the frame can too. Serve a repeat chunk from the granule cache
      // instead of paying another dlink resolve + 8MiB fetch for it.
      let plain = this._getCachedChunk(id, i, total, chunkSize);
      if (!plain) {
        const encStart = rangeLayout.encryptedChunkOffset(i);
        const encLen = rangeLayout.encryptedChunkLength(i);
        console.log(`[Vault] fetchPlaintextRange ${id} chunk ${i} enc ${encStart}-${encStart + encLen - 1} (${encLen}B)`);
        const encChunk = await this.fetchVaultBlobRange(item, copies, fileName, encStart, encStart + encLen - 1);
        console.log(`[Vault] fetchPlaintextRange ${id} chunk ${i} fetched ${encChunk?.length || 0}B, decrypting`);
        plain = await decryptEncryptedChunk(this.vaultMasterKey, encChunk);
        console.log(`[Vault] fetchPlaintextRange ${id} chunk ${i} decrypted ${plain?.length || 0}B`);
        this._setCachedChunk(id, i, plain, total, chunkSize);
      } else {
        console.log(`[Vault] fetchPlaintextRange ${id} chunk ${i} cache hit ${plain.length}B`);
      }
      const chunkStart = rangeLayout.plainChunkStart(i);
      const chunkLen = rangeLayout.plainChunkLength(i);
      const sliceStart = Math.max(0, s - chunkStart);
      const sliceEnd = Math.min(chunkLen, e - chunkStart + 1);
      console.log(`[Vault] fetchPlaintextRange ${id} chunk ${i} slice ${sliceStart}-${sliceEnd} (${sliceEnd - sliceStart}B) plainLen=${plain?.length || 0}`);
      if (sliceEnd > sliceStart) {
        out.set(plain.subarray(sliceStart, sliceEnd), writeAt);
        writeAt += sliceEnd - sliceStart;
      }
    }
    console.log(`[Vault] fetchPlaintextRange ${id} returning ${writeAt}B for ${s}-${e}`);
    return out.subarray(0, writeAt);
  }

  async probeVaultBlobFormat({ id = '', url, fileId = '', vaultHost = DEFAULT_VAULT_BLOB_HOST, hostCopies = null, fileName = '' } = {}) {
    await this.ensureVaultMasterKey();
    if (!this.vaultMasterKey) {
      throw new Error('Vault is locked. Unlock the vault first.');
    }
    const copies = Array.isArray(hostCopies) && hostCopies.length > 0
      ? hostCopies
      : [{ host: vaultHost, encryptedBlobUrl: url, encryptedBlobFileId: fileId || '' }];
    const item = { id, encryptedBlobUrl: url };
    try {
      const layout = await this._resolveBlobLayout(item, copies, fileName);
      if (!layout) return { chunked: false };
      return { chunked: true, total: layout.total, chunkSize: layout.chunkSize };
    } catch (err) {
      console.warn('[Vault] blob format probe failed:', err.message);
      // Unknown — treat as legacy so the caller falls back to full decrypt.
      return { chunked: false };
    }
  }

  /**
   * Small-blob plaintext cache (2.12.85). Terabox-only items die on the media
   * engine's moov-atom probe churn: each aborted probe starts a new
   * vault-stream request and re-pays the serialized dlink resolves (60s budget
   * each, one mutex), so loadedmetadata times out. Blobs under the cap are
   * decrypted once and served whole from memory, so probing is free.
   * Multi-GB blobs keep the chunk-streaming path — a full decrypt of those
   * killed the worker before (2.12.75).
   */
  static PLAINTEXT_CACHE_MAX_ENTRY = 192 * 1024 * 1024; // biggest blob worth caching whole
  // Total-byte budget (2.12.87): a fixed item count let a 64MiB cap exclude a
  // 143MiB video entirely. Byte-aware eviction keeps at most one large entry
  // (or several small ones) and never lets the worker hold more than this.
  static PLAINTEXT_CACHE_MAX_BYTES = 192 * 1024 * 1024;
  // Chunk-granule cache cap for the streaming path (2.12.86). ~16 decrypted
  // 8MiB chunks — enough to cover a moov probe's working set (chunk 0 + tail
  // + a mid-file probe) without letting a huge blob's chunks accumulate.
  static CHUNK_CACHE_MAX_BYTES = 128 * 1024 * 1024;

  _getPlaintextCache(itemId) {
    const entry = this.vaultPlaintextCache.get(itemId);
    if (!entry) return null;
    // refresh LRU order (Map preserves insertion order)
    this.vaultPlaintextCache.delete(itemId);
    this.vaultPlaintextCache.set(itemId, entry);
    return entry;
  }

  _setPlaintextCache(itemId, entry) {
    const size = entry?.plain?.byteLength || 0;
    if (this.vaultPlaintextCache.has(itemId)) {
      const old = this.vaultPlaintextCache.get(itemId);
      this.vaultPlaintextCache.delete(itemId);
      this.vaultPlaintextCacheBytes -= old?.plain?.byteLength || 0;
    }
    this.vaultPlaintextCache.set(itemId, entry);
    this.vaultPlaintextCacheBytes += size;
    // Evict oldest until under the byte budget, but never evict the entry just
    // added (a single big entry is exactly the case the budget permits).
    while (
      this.vaultPlaintextCacheBytes > ImgVaultServiceWorker.PLAINTEXT_CACHE_MAX_BYTES
      && this.vaultPlaintextCache.size > 1
    ) {
      const oldest = this.vaultPlaintextCache.keys().next().value;
      const evicted = this.vaultPlaintextCache.get(oldest);
      this.vaultPlaintextCache.delete(oldest);
      this.vaultPlaintextCacheBytes -= evicted?.plain?.byteLength || 0;
    }
  }

  clearPlaintextCache() {
    this.vaultPlaintextCache.clear();
    this.vaultChunkCache.clear();
    this.vaultChunkCacheBytes = 0;
    this.vaultBlobLayout.clear();
  }

  /**
   * Drop every cached artifact tied to an item's encrypted blob. Called when a
   * NEW encrypted blob is written under the same id (move-to-vault, direct
   * vaulted upload, restore): the layout changes, cached chunks become wrong
   * plaintext, and the resolved URL is stale.
   */
  _invalidateVaultBlobCaches(itemId) {
    if (!itemId) return;
    this.vaultBlobLayout.delete(itemId);
    this.vaultPlaintextCache.delete(itemId);
    for (const key of this.vaultChunkCache.keys()) {
      if (key.startsWith(`${itemId}:`)) this.vaultChunkCache.delete(key);
    }
    for (const key of this.vaultStreamUrlCache?.keys() || []) {
      if (key.startsWith(`${itemId}:`)) this.vaultStreamUrlCache.delete(key);
    }
  }

  /**
   * Resolve the IVG1 chunk layout for an item, memoized per blob (2.12.89).
   * The 16-byte header is the ONLY thing that needs a host round-trip to learn
   * the layout, and it never changes for a given blob — so it is read ONCE per
   * item per unlock instead of once per range request. Returns null for legacy
   * single-shot blobs (loud: the caller rejects rather than guessing).
   */
  async _resolveBlobLayout(item, copies, fileName) {
    const cached = this.vaultBlobLayout.get(item.id);
    if (cached) return cached;
    const headerBuf = await this.fetchVaultBlobRange(item, copies, fileName, 0, 15);
    const layout = parseVaultBlobHeader(headerBuf);
    if (!layout) return null;
    const entry = { total: layout.total, chunkSize: layout.chunkSize };
    this.vaultBlobLayout.set(item.id, entry);
    return entry;
  }

  /**
   * Decrypted-chunk granule cache for the streaming path (2.12.86). Probes
   * re-read the same chunks (chunk 0, the tail for moov); serving them from
   * memory removes the terabox resolve cost from the churn. LRU by insertion
   * order with a global byte cap. Entries carry the blob layout (total +
   * chunkSize): re-vaulting an item replaces its blob under the SAME id, and a
   * stale chunk would serve wrong plaintext — the signature must match.
   */
  _getCachedChunk(itemId, chunkIndex, total, chunkSize) {
    const key = `${itemId}:${chunkIndex}`;
    const entry = this.vaultChunkCache.get(key);
    if (!entry || entry.total !== total || entry.chunkSize !== chunkSize) return null;
    this.vaultChunkCache.delete(key);
    this.vaultChunkCache.set(key, entry); // refresh LRU order
    return entry.plain;
  }

  _setCachedChunk(itemId, chunkIndex, plain, total, chunkSize) {
    const key = `${itemId}:${chunkIndex}`;
    const existing = this.vaultChunkCache.get(key);
    if (existing) {
      this.vaultChunkCache.delete(key);
      this.vaultChunkCacheBytes -= existing.plain?.byteLength || 0;
    }
    this.vaultChunkCache.set(key, { total, chunkSize, plain });
    this.vaultChunkCacheBytes += plain.byteLength;
    while (this.vaultChunkCacheBytes > ImgVaultServiceWorker.CHUNK_CACHE_MAX_BYTES
      && this.vaultChunkCache.size > 0) {
      const oldest = this.vaultChunkCache.keys().next().value;
      const evicted = this.vaultChunkCache.get(oldest);
      this.vaultChunkCache.delete(oldest);
      this.vaultChunkCacheBytes -= evicted?.plain?.byteLength || 0;
    }
  }

  /**
   * Decrypt an entire small IVG1 blob into one plaintext buffer. Chunks are
   * fetched in PARALLEL batches: terabox throttles each dlink to ~0.68MB/s but
   * the cap is PER CONNECTION (2.12.76), so 3 concurrent chunk reads give ~3x
   * the aggregate rate. A 143MiB blob costs ~210s on one link — over the 180s
   * metadata budget — but ~70s batched, overlapping each resolve with the
   * previous batch's transfer. @returns {Promise<Uint8Array|null>}
   */
  async _decryptFullVaultBlob(item, copies, fileName, layout, rangeLayout) {
    const { total } = layout;
    const n = rangeLayout.chunkCount;
    const host = String(copies[0]?.host || '').toLowerCase();
    const batchSize = host === 'terabox' ? 3 : 6;
    const out = new Uint8Array(total);
    for (let b = 0; b < n; b += batchSize) {
      const jobs = [];
      for (let i = b; i < Math.min(b + batchSize, n); i++) {
        jobs.push((async () => {
          const encStart = rangeLayout.encryptedChunkOffset(i);
          const encLen = rangeLayout.encryptedChunkLength(i);
          const enc = await this.fetchVaultBlobRange(item, copies, fileName, encStart, encStart + encLen - 1);
          const plain = await decryptEncryptedChunk(this.vaultMasterKey, enc);
          out.set(plain.subarray(0, rangeLayout.plainChunkLength(i)), rangeLayout.plainChunkStart(i));
        })());
      }
      const results = await Promise.allSettled(jobs);
      const failed = results.find((r) => r.status === 'rejected');
      if (failed) {
        console.error('[Vault-stream] full-blob chunk decrypt failed:', failed.reason?.message || failed.reason);
        return null;
      }
    }
    return out;
  }

  /**
   * HTTP streaming endpoint for vaulted items.
   *
   * Serves the DECRYPTED media over HTTP Range requests by decrypting only the
   * encrypted chunks that cover the requested plaintext byte range — same seek
   * model as rclone crypt. The video/audio element plays as it downloads and
   * can seek without ever downloading the full encrypted blob.
   *
   * URL shape: `chrome-extension://<id>/vault-stream/<itemId>`
   * Returns 206 Partial Content with Content-Range when a Range header is sent.
   *
   * @param {Request} request
   * @param {string} itemId
   * @returns {Promise<Response>}
   */
  async handleVaultStreamRequest(request, itemId) {
    const url = new URL(request.url);
    console.log('[Vault-stream] request for', itemId, 'range:', request.headers.get('range'));

    // Build the item-ish context straight from the URL query — NO Neon DB read
    // per Range request (that DB round-trip is what stalled the player forever).
    let copies = [];
    try {
      const parsed = url.searchParams.get('copies');
      if (parsed) {
        const arr = JSON.parse(parsed);
        if (Array.isArray(arr)) {
          copies = arr.map((c) => ({
            host: c.host || DEFAULT_VAULT_BLOB_HOST,
            encryptedBlobUrl: c.encryptedBlobUrl || c.url || '',
            encryptedBlobFileId: c.encryptedBlobFileId || c.fileId || '',
            fresh: !!c.fresh,
          }));
        }
      }
    } catch (_) { /* fall through */ }

    if (copies.length === 0) {
      // legacy URL without query params → fall back to the DB item
      const item = await this.storage.getImageById(itemId);
      if (!item || !item.encryptedBlobUrl) {
        return new Response('Vault item not found', { status: 404 });
      }
      copies = [{
        host: item.vaultHost || DEFAULT_VAULT_BLOB_HOST,
        encryptedBlobUrl: item.encryptedBlobUrl,
        encryptedBlobFileId: item.encryptedBlobFileId || '',
      }];
    }

    await this.ensureVaultMasterKey();
    if (!this.vaultMasterKey) {
      return new Response('Vault is locked. Unlock the vault to stream this item.', { status: 403 });
    }

    const mimeType = url.searchParams.get('mime') || 'application/octet-stream';
    const fileName = url.searchParams.get('name') || '';
    const item = { id: itemId, encryptedBlobUrl: copies[0]?.encryptedBlobUrl || '' };

    // 1) read the 16-byte IVG1 header to learn the plaintext size + chunk size
    let headerBuf;
    try {
      headerBuf = await this.fetchVaultBlobRange(item, copies, fileName, 0, 15);
    } catch (err) {
      console.error('[Vault-stream] header fetch failed:', err.message);
      return new Response('Vault blob unreachable: ' + err.message, { status: 502 });
    }
    const layout = parseVaultBlobHeader(headerBuf);
    if (!layout) {
      // legacy single-shot blob (pre-IVG1): decrypt fully and return as one body
      const blob = await this.decryptVaultBlob(
        copies[0]?.encryptedBlobUrl || '',
        mimeType,
        copies[0]?.encryptedBlobFileId || '',
        [],
        copies[0]?.host || DEFAULT_VAULT_BLOB_HOST,
        fileName
      );
      return new Response(blob, { headers: { 'Content-Type': mimeType } });
    }
    const { total, chunkSize } = layout;
    const rangeLayout = getVaultChunkLayout(total, chunkSize);

    // Small-blob fast path (2.12.85): decrypt once, serve every range from
    // memory. The media engine aborts range requests while probing for the
    // moov atom; on a terabox-only item each probe re-pays the serialized
    // dlink resolves and loadedmetadata times out. Cached plaintext makes the
    // probe churn free. Large blobs stream chunk-by-chunk as before.
    let plainAll = null;
    if (total <= ImgVaultServiceWorker.PLAINTEXT_CACHE_MAX_ENTRY) {
      const cached = this._getPlaintextCache(itemId);
      if (cached && cached.total === total) {
        plainAll = cached.plain;
      } else {
        plainAll = await this._decryptFullVaultBlob(item, copies, fileName, layout, rangeLayout);
        if (plainAll) this._setPlaintextCache(itemId, { plain: plainAll, total });
      }
    }
    console.log('[Vault-stream] layout ok', { total, chunkSize, hosts: copies.map((c) => c.host), fresh: copies.map((c) => !!c.fresh) });

    // terabox dm-d dlinks are CDN-throttled ~30KB/s, so an 8MiB encrypted chunk
    // takes ~280s. the per-chunk timeout must be generous for terabox to avoid
    // killing a working-but-slow stream. udrop is fast (~3MB/s) so 30s is fine.
    const isTeraBox = copies.some((c) => (c.host || '').toLowerCase() === 'terabox');
    const chunkTimeoutMs = isTeraBox ? 15 * 60 * 1000 : 30000;

    // 2) parse the Range header
    const rangeHeader = request.headers.get('range');
    let start = 0;
    let end = total - 1;
    let partial = false;
    if (rangeHeader) {
      const m = /^bytes=(\d*)-(\d*)$/.exec(rangeHeader.trim());
      if (m && (m[1] !== '' || m[2] !== '')) {
        partial = true;
        if (m[1] !== '') start = parseInt(m[1], 10);
        if (m[2] !== '') end = parseInt(m[2], 10);
        if (m[1] === '' && m[2] !== '') {
          // suffix range: last N bytes
          const suffix = parseInt(m[2], 10);
          start = Math.max(0, total - suffix);
        }
        if (start >= total || start > end) {
          return new Response(null, {
            status: 416,
            headers: { 'Content-Range': `bytes */${total}` },
          });
        }
        end = Math.min(end, total - 1);
      }
    }

    // 3) stream the decrypted range, chunk by chunk
    const stream = new ReadableStream({
      start: async (controller) => {
        const alive = () => controller.desiredSize !== null;
        try {
          if (plainAll) {
            // whole plaintext already in memory — slice and done, no host reads
            console.log('[Vault-stream] serving from plaintext cache', { total, start, end });
            if (alive()) controller.enqueue(plainAll.subarray(start, end + 1));
            if (alive()) controller.close();
            return;
          }
          const firstChunk = Math.floor(start / chunkSize);
          const lastChunk = Math.floor(end / chunkSize);
          for (let i = firstChunk; i <= lastChunk; i++) {
            if (!alive()) return; // client aborted (probe churn) — stop cleanly
            const chunkStart = rangeLayout.plainChunkStart(i);
            const chunkLen = rangeLayout.plainChunkLength(i);
            const sliceStart = Math.max(0, start - chunkStart);
            const sliceEnd = Math.min(chunkLen, end - chunkStart + 1);
            // moov probes re-read the same chunks (chunk 0, the tail); a cached
            // decrypt makes the repeat free — this is what unblocks blobs too
            // big for the whole-blob cache (2.12.86).
            const cachedPlain = this._getCachedChunk(itemId, i, total, chunkSize);
            if (cachedPlain) {
              if (sliceEnd > sliceStart && alive()) controller.enqueue(cachedPlain.subarray(sliceStart, sliceEnd));
              continue;
            }
            const encStart = rangeLayout.encryptedChunkOffset(i);
            const encLen = rangeLayout.encryptedChunkLength(i);
            console.log('[Vault-stream] chunk', i, 'fetch', encStart, encLen);
            let encChunk;
            try {
              const chunkTimeout = new Promise((_, reject) => setTimeout(() => reject(new Error(`chunk ${i} fetch timed out`)), chunkTimeoutMs));
              encChunk = await Promise.race([
                this.fetchVaultBlobRange(item, copies, fileName, encStart, encStart + encLen - 1),
                chunkTimeout,
              ]);
            } catch (err) {
              if (alive()) controller.error(new Error(`Failed to fetch encrypted chunk ${i}: ${err.message}`));
              return;
            }
            const plain = await decryptEncryptedChunk(this.vaultMasterKey, encChunk);
            this._setCachedChunk(itemId, i, plain, total, chunkSize);
            if (sliceEnd > sliceStart) {
              // the client may have aborted this response mid-flight (the media
              // engine closes the stream when it moves on to another probe
              // range); enqueueing into a closed controller THREW and left a
              // broken response behind (2.12.85). desiredSize === null once the
              // stream is closed/errored — drop the chunk and stop cleanly.
              if (alive()) controller.enqueue(plain.slice(sliceStart, sliceEnd));
            }
          }
          if (alive()) controller.close();
        } catch (err) {
          console.error('[Vault-stream] stream error:', err);
          if (alive()) controller.error(err);
        }
      },
      cancel() {},
    });

    const headers = {
      'Content-Type': mimeType,
      'Accept-Ranges': 'bytes',
      'Content-Length': String(end - start + 1),
      'Cache-Control': 'no-store',
    };
    if (partial) {
      headers['Content-Range'] = `bytes ${start}-${end}/${total}`;
    }
    return new Response(stream, {
      status: partial ? 206 : 200,
      headers,
    });
  }

  /**
   * Resolve + cache a fresh signed download URL for a vault blob host copy.
   * The stored `encryptedBlobUrl` is the durable watch URL (serves HTML), so the
   * signed download URL must be regenerated from fileId before byte-range reads.
   * Bound with a hard timeout so a slow/hanging host resolve can't stall the
   * player (the outer fetch-listener race fires, but the video may retry
   * indefinitely — a faster per-resolve ledge is safer).
   *
   * terabox dm-d dlinks are SINGLE-USE: a signed dlna URL is consumed by the
   * first byte-range read (the header read eats copy[0]'s dlink), so every
   * subsequent chunk read of the SAME URL 403s. the vault-stream handler
   * therefore calls this with `forceResolve: true` for terabox copies so each
   * range read gets a genuinely fresh signed URL from /api/filemetas.
   * @param {Object} item
   * @param {{host:string,encryptedBlobUrl:string,encryptedBlobFileId:string}} copy
   * @param {string} fileName
   * @param {{forceResolve?:boolean,timeoutMs?:number}} [opts]
   * @returns {Promise<string>} fresh URL (falls back to the stored URL after
   *   timeout, which will 403 → the caller gets a loud 502).
   */
  /**
   * Serialize terabox dlink resolves through a single promise chain.
   * resolveTeraBoxPlaybackUrl scrapes a jsToken from a hidden tab and hits
   * /api/filemetas; concurrent runs trip the token/captcha gate and every
   * caller then falls back to the consumed single-use dlink → 403 cascade.
   * @param {() => Promise<*>} task
   * @returns {Promise<*>}
   */
  _enqueueTeraBoxResolve(task) {
    const run = (this._teraboxResolveChain || Promise.resolve())
      .then(() => task(), () => task());
    this._teraboxResolveChain = run.then(() => undefined, () => undefined);
    return run;
  }

  async getFreshVaultStreamUrl(item, copy, fileName, { forceResolve = false, timeoutMs = 0 } = {}) {
    // Page pre-resolved this copy (vaultResolveStreamUrls) — use it directly,
    // never re-run the slow host resolve inside the per-range hot path.
    // EXCEPT forceResolve (terabox): the pre-resolved URL was consumed by an
    // earlier range read, so reuse would just re-403.
    if (!forceResolve && copy.fresh && copy.encryptedBlobUrl) return copy.encryptedBlobUrl;
    const host = copy.host || DEFAULT_VAULT_BLOB_HOST;
    const key = `${item.id}:${host}`;
    const cached = this.vaultStreamUrlCache?.get(key);
    if (!forceResolve && cached && cached !== copy.encryptedBlobUrl) return cached;
    // terabox pays for the resolve-mutex queue wait too, so it gets a bigger budget
    const budget = timeoutMs || (forceResolve ? (host.toLowerCase() === 'terabox' ? 60000 : 30000) : 8000);
    const resolveTask = () => this.resolveVaultDownloadUrl(
      copy.encryptedBlobUrl || '',
      copy.encryptedBlobFileId || '',
      host,
      fileName
    );
    try {
      const fresh = await Promise.race([
        // terabox resolves (hidden-tab jsToken scrape + filemetas) MUST never
        // run concurrently — two consumers (a grid preview + the detail player,
        // or two players) racing the token scrape get gated/403'd and the
        // fallback then reuses the CONSUMED single-use dlink (2.12.75).
        host.toLowerCase() === 'terabox' ? this._enqueueTeraBoxResolve(resolveTask) : resolveTask(),
        new Promise((_, reject) => setTimeout(() => reject(new Error(`fresh URL resolve timed out for ${host}`)), budget)),
      ]);
      if (fresh && fresh !== copy.encryptedBlobUrl) {
        (this.vaultStreamUrlCache ||= new Map()).set(key, fresh);
        return fresh;
      }
    } catch (err) {
      console.warn('[Vault-stream] fresh URL resolve failed for', host, err.message);
    }
    return copy.encryptedBlobUrl || '';
  }

  /**
   * Resolve fresh signed download URLs for ALL copies of a vault item, called
   * by the page BEFORE playback (visible "Resolving stream link…" state). Runs
   * once, with a generous timeout, and marks every copy `fresh: true` so the
   * SW stream handler never re-resolves on the per-range hot path (terabox's
   * resolve — hidden-tab jsToken scrape + full root folder list + filemetas —
   * can exceed 30s, so it must never run inside a video Range request).
   * @param {Object} opts
   * @param {string} opts.id
   * @param {Array<{host,encryptedBlobUrl,encryptedBlobFileId}>} opts.copies
   * @param {string} [opts.fileName]
   * @param {number} [opts.timeoutMs=30000]
   * @returns {Promise<Array>} copies with fresh URLs + fresh:true
   */
  async resolveVaultStreamUrls({ id = '', copies = [], fileName = '', timeoutMs = 30000 } = {}) {
    if (!id || !Array.isArray(copies) || copies.length === 0) {
      throw new Error('Vault item has no blob copies to resolve.');
    }
    const failures = [];
    const freshCopies = [];
    for (const copy of copies) {
      const host = copy.host || DEFAULT_VAULT_BLOB_HOST;
      const resolveTask = () => this.resolveVaultDownloadUrl(copy.encryptedBlobUrl || '', copy.encryptedBlobFileId || '', host, fileName);
      let url = copy.encryptedBlobUrl || '';
      try {
        const fresh = await Promise.race([
          host.toLowerCase() === 'terabox' ? this._enqueueTeraBoxResolve(resolveTask) : resolveTask(),
          new Promise((_, reject) => setTimeout(() => reject(new Error(`${host} resolve timed out`)), timeoutMs)),
        ]);
        if (fresh && fresh !== copy.encryptedBlobUrl) url = fresh;
      } catch (err) {
        // One dead copy must not sink the item — the SW gets the rest and the
        // first healthy one serves. But it is a fallback, so name it.
        failures.push(`${host}: ${err.message}`);
      }
      // cache it for the stream handler too, so legacy URL query paths hit it
      (this.vaultStreamUrlCache ||= new Map()).set(`${id}:${host}`, url);
      freshCopies.push({ ...copy, encryptedBlobUrl: url, fresh: true });
    }
    if (failures.length === copies.length) {
      throw new Error(`No vault blob copy could be resolved (${failures.join('; ')})`);
    }
    if (failures.length > 0) {
      const failedHosts = new Set(failures.map((reason) => reason.split(':')[0]));
      const served = freshCopies.find(
        (copy) => !failedHosts.has(String(copy.host || DEFAULT_VAULT_BLOB_HOST).toLowerCase())
      );
      const primaryHost = String(copies[0]?.host || DEFAULT_VAULT_BLOB_HOST).toLowerCase();
      if (served && String(served.host || '').toLowerCase() !== primaryHost) {
        this._noteVaultReadFallback(id, {
          host: String(served.host || '').toLowerCase(),
          primaryHost,
          failures,
        });
      }
    }
    return freshCopies;
  }

  /**
   * Fetch a byte range of the ENCRYPTED vault blob. Always reads from a freshly
   * resolved signed download URL (the stored watch URL serves HTML, not bytes).
   * TeraBox copies send Referer + UA (NOT the session cookie — the cookie makes
   * the CDN apply the tsl=30 throttle; without it the same dlink serves at
   * tsl=2000 full speed, verified 2026-09-01).
   * @param {Object} item
   * @param {Array<{host:string,encryptedBlobUrl:string,encryptedBlobFileId:string}>} hostCopies
   * @param {string} fileName
   * @param {number} start
   * @param {number} end
   * @returns {Promise<Uint8Array>}
   */
  /**
   * Announce that a vault read was served by a non-primary copy. The vault
   * stores the same blob on every selected host; when copy[0] is dead the read
   * silently rolls onto copy[1] — that is a fallback, and the UI must say so
   * instead of letting the item look normal. Deduped per item+host so a video's
   * dozens of Range reads only report once.
   * @param {string} itemId
   * @param {{host:string,primaryHost:string,failures:string[]}} info
   */
  _noteVaultReadFallback(itemId, info) {
    if (!itemId) return;
    const key = `${itemId}:${info.host}`;
    this._vaultReadNotified ||= new Set();
    if (this._vaultReadNotified.has(key)) return;
    if (this._vaultReadNotified.size > 200) this._vaultReadNotified.clear();
    this._vaultReadNotified.add(key);
    console.warn(
      `[Vault] ${itemId} served from secondary host ${info.host} — primary ${info.primaryHost} failed`,
      info.failures
    );
    try {
      const pending = chrome.runtime.sendMessage({
        type: 'vaultReadFallback',
        itemId,
        host: info.host,
        primaryHost: info.primaryHost,
        failures: info.failures,
      });
      if (pending && typeof pending.catch === 'function') pending.catch(() => {});
    } catch (_) {
      // no extension page open to receive it
    }
  }

  async fetchVaultBlobRange(item, hostCopies, fileName, start, end) {
    let lastError = null;
    const failures = [];
    const primaryHost = String(hostCopies[0]?.host || DEFAULT_VAULT_BLOB_HOST).toLowerCase();
    let telegramSettings = null;
    for (let copyIndex = 0; copyIndex < hostCopies.length; copyIndex += 1) {
      const copy = hostCopies[copyIndex];
      const host = (copy.host || DEFAULT_VAULT_BLOB_HOST).toLowerCase();
      try {
        // Telegram has no signed URL to regenerate: the Bot API reads a document
        // back through getFile, which hands out a fresh (token-bearing, ~1h) file
        // url per call and answers Range with 206 (spike-verified). So the read is
        // keyed off encryptedBlobFileId and the token url is built and thrown away
        // inside fetchTelegramFile — never stored, never returned, never logged.
        // Over 20 MB getFile itself throws naming the cap (phase 3a limit).
        if (host === 'telegram') {
          telegramSettings ??= await this.getMergedVideoHostSettings();
          const fileId = String(copy.encryptedBlobFileId || '').trim();
          if (!fileId) throw new Error('telegram copy has no encryptedBlobFileId — cannot read the blob');
          // A Telethon-uploaded copy stores `native-<messageId>` — the Bot API
          // has no file_id for it and getFile could never read it back anyway
          // (> 20 MB). The range comes through the native host instead.
          if (isNativeTelegramFileId(fileId)) {
            const messageId = nativeTelegramMessageId(fileId);
            if (!messageId) throw new Error(`telegram copy has a malformed native file id (${fileId}) — no message id to read`);
            const channel = String(telegramSettings?.telegramChannel || '').trim();
            if (!channel) throw new Error('telegram vault read needs the channel in Settings → API Keys');
            const nativeBytes = await downloadTelegramFileNative({ messageId, channel, offset: start, length: end - start + 1 });
            if (copyIndex > 0) this._noteVaultReadFallback(item?.id, { host, primaryHost, failures });
            return nativeBytes;
          }
          const token = String(telegramSettings?.telegramBotToken || '').trim();
          if (!token) throw new Error('telegram vault read needs the bot token in Settings → API Keys');
          const tgResp = await fetchTelegramFile(token, fileId, { range: `bytes=${start}-${end}` });
          const tgBytes = new Uint8Array(await tgResp.arrayBuffer());
          const tgOut = tgResp.status === 206 ? tgBytes : tgBytes.slice(start, end + 1);
          if (copyIndex > 0) this._noteVaultReadFallback(item?.id, { host, primaryHost, failures });
          return tgOut;
        }
        // terabox dm-d dlinks are single-use — every byte-range read MUST get
        // its own fresh signed URL (the header read already consumed the page
        // pre-resolved URL, so reusing it re-403s). udrop/other hosts can reuse.
        const forceResolve = host === 'terabox';
        let url = await this.getFreshVaultStreamUrl(item, copy, fileName, { forceResolve });
        if (!url) continue;
        const headers = { Range: `bytes=${start}-${end}` };
        if (host === 'terabox') {
          // IMPORTANT: do NOT send the terabox session cookie on the dlink CDN
          // read. the CDN decides the speed cap from the cookie: WITH cookie →
          // tsl=30 (~30KB/s, throttled to a crawl), WITHOUT cookie → tsl=2000
          // (~2MB/s, full speed). the gallery plays fast for exactly this reason
          // (the browser's <video> in the extension page is cross-origin to
          // terabox.com so SameSite/Lax drops the cookie → tsl=2000). measured
          // 2026-09-01 on the 1.3GB vault blob: with cookie 0.01MB/s, without
          // 0.68MB/s sustained on the same dlink. sending UA + Referer is enough.
          headers['Referer'] = 'https://www.terabox.com/';
          headers['User-Agent'] = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36';
          console.log('[Vault-stream] terabox dlink fetch:', url.slice(0, 80), { start, end, cookie: !!headers['Cookie'] });
        }
        // credentials:'omit' is REQUIRED for terabox: the SW has <all_urls> +
        // cookies permission, so Chrome auto-attaches the terabox session cookie
        // to this fetch even without an explicit Cookie header. the CDN decides
        // the speed cap from the cookie: with it → tsl=30 (~30KB/s), without →
        // tsl=2000 (~2MB/s). measured 2026-09-01. 'omit' stops the browser from
        // sending any credentials.
        let resp = await fetch(url, { headers, credentials: 'omit' });
        if (host === 'terabox') console.log('[Vault-stream] terabox fetch done:', resp.status, resp.headers.get('content-range'));
        // signed URL expired/consumed mid-session → regenerate a NEW one and
        // retry once. for terabox (forceResolve) this genuinely resolves a new
        // dlink instead of re-fetching the consumed URL.
        if (!resp.ok && resp.status !== 206 && resp.status !== 200) {
          const key = `${item.id}:${host}`;
          this.vaultStreamUrlCache?.delete(key);
          url = await this.getFreshVaultStreamUrl(item, copy, fileName, { forceResolve });
          if (url) resp = await fetch(url, { headers, credentials: 'omit' });
        }
        if (!resp.ok) throw new Error(`HTTP ${resp.status}`);
        const arr = new Uint8Array(await resp.arrayBuffer());
        // 206 = host honored Range and returned exactly [start,end]; 200 = host
        // ignored Range and returned the full blob → slice the range out.
        const out = resp.status === 206 ? arr : arr.slice(start, end + 1);
        if (copyIndex > 0) this._noteVaultReadFallback(item?.id, { host, primaryHost, failures });
        return out;
      } catch (err) {
        failures.push(`${host}: ${err.message}`);
        lastError = err;
      }
    }
    throw new Error(`All vault blob hosts failed for range ${start}-${end}${lastError ? ` (${lastError.message})` : ''}`);
  }

  /**
   * Move an item to the Secret Vault.
   * - Encrypted path (vault unlocked): fetch original blob from the selected
   *   source host, encrypt, re-upload as a flat blob on the selected vault host
   *   (udrop or terabox), update the row with the encrypted fields, and blank
   *   the plaintext provider URLs.
   * - Legacy path (vault locked / no config): keep the existing flag-only
   *   behavior (hidden but unencrypted) so pre-existing flows keep working.
   * @param {string} id
   * @param {Object} [options]
   * @param {string} [options.sourceHost] - host to pull the original blob from
   *   (e.g. 'udrop', 'filemoon', 'imgbb'); strict link, no fallback chain.
   * @param {string|string[]} [options.vaultHosts] - host(s) that store the
   *   encrypted blob ('udrop' | 'terabox'). defaults to 'udrop'.
   */
  async moveItemToVault(id, options = {}) {
    const { sourceHost = '', vaultHosts = DEFAULT_VAULT_BLOB_HOST } = options;
    const current = await this.storage.getImageById(id);
    if (!current) {
      throw new Error('Item not found');
    }
    if (this.storage.isVaultedItem(current)) {
      return true;
    }
    await this.ensureVaultMasterKey();

    // Encrypted path: vault unlocked.
    if (this.vaultMasterKey) {
      try {
        // Links have no hosted media to fetch — there is no file on
        // Filemoon/uDrop/TeraBox/Telegram to download and encrypt, so the
        // source-host flow below can never succeed for them ("No source URL
        // available"). Vault the link record itself instead: encrypt the URL
        // + title + preview metadata, blank the plaintext, upload nothing.
        // No blob, no vault-host selection, no source host. isLink stays on
        // the row — it is a flag, not content, and getMediaItemKind needs it.
        if (Boolean(current.isLink) || getMediaItemKind(current) === 'link') {
          const encryptedMetadata = await encryptMetadata(this.vaultMasterKey, {
            kind: 'link',
            isLink: true,
            linkUrl: current.linkUrl || '',
            pageTitle: current.pageTitle || '',
            description: current.description || '',
            tags: Array.isArray(current.tags) ? current.tags : [],
            faviconUrl: current.faviconUrl || '',
            linkPreviewImageUrl: current.linkPreviewImageUrl || '',
            lastVisitedAt: current.lastVisitedAt || null,
            sourcePageUrl: current.sourcePageUrl || '',
          });
          await this.storage.updateImage(id, {
            isVaulted: true,
            wasVaulted: false,
            vaultMode: 'hidden',
            vaultedAt: new Date().toISOString(),
            encryptedMetadata,
            linkUrl: '',
            pageTitle: '',
            description: '',
            faviconUrl: '',
            linkPreviewImageUrl: '',
            sourcePageUrl: '',
          });
          if (current.collectionId) {
            await this.storage.incrementCollectionCount(current.collectionId, -1);
          }
          return true;
        }

        // songs live on the VIDEO hosts, so a song's source link is a video link
        const isAudio = Boolean(current.isAudio || current.kind === 'audio');
        const isVideo = current.isVideo || isAudio || String(current.fileType || '').startsWith('video/') || String(current.fileType || '').startsWith('audio/');
        let sourceUrl = '';
        if (sourceHost) {
          sourceUrl = isVideo
            ? (getStrictVideoProviderLink(current, sourceHost, 'directUrl') || getStrictVideoProviderLink(current, sourceHost, 'watchUrl'))
            : getStrictImageProviderLink(current, sourceHost, 'url');
        }
        if (!sourceUrl) {
          throw new Error(
            sourceHost
              ? `No source URL available for host "${sourceHost}". Pick a host this item has a link on.`
              : 'No source URL available to encrypt this item.'
          );
        }

        const blob = await this.fetchImage(sourceUrl, AbortSignal.timeout(60000), current.sourcePageUrl);

        const encrypted = await this.encryptAndUploadVaultedBlob(blob, {
          kind: current.kind || (isVideo ? 'video' : 'image'),
          isVideo,
          pageTitle: current.pageTitle || '',
          description: current.description || '',
          tags: Array.isArray(current.tags) ? current.tags : [],
          fileName: current.fileName || '',
          fileType: current.fileType || blob.type || '',
          sourceImageUrl: current.sourceImageUrl || '',
          sourcePageUrl: current.sourcePageUrl || '',
          creationDate: current.creationDate || null,
          width: current.width || null,
          height: current.height || null,
          duration: current.duration || null,
        }, undefined, vaultHosts);

        await this.storage.updateImage(id, {
          isVaulted: true,
          wasVaulted: false,
          vaultMode: 'hidden',
          vaultedAt: new Date().toISOString(),
          ...encrypted,
          pixvidUrl: '',
          pixvidDeleteUrl: '',
          imgbbUrl: '',
          imgbbDeleteUrl: '',
          imgbbThumbUrl: '',
          filemoonWatchUrl: '',
          filemoonDirectUrl: '',
          udropWatchUrl: '',
          udropDirectUrl: '',
          sourceImageUrl: '',
          imageHosts: null,
          videoHosts: null,
        });

        if (current.collectionId) {
          await this.storage.incrementCollectionCount(current.collectionId, -1);
        }
        // A new encrypted blob now lives under this id — every cached artifact
        // of the OLD blob (layout, decrypted chunks, resolved URLs) is stale.
        this._invalidateVaultBlobCaches(id);
        return true;
      } catch (error) {
        console.error('[Vault] Encrypted move failed, falling back to legacy flag-only:', error.message);
        // fall through to legacy path
      }
    }

    // Vault has encryption support but is locked → tell the user.
    const vaultConfig = await this.storage.getVaultConfig().catch(() => null);
    if (vaultConfig?.wrappedMasterKey && !this.vaultMasterKey) {
      throw new Error('Secret Vault is locked. Unlock it first so this item can be encrypted.');
    }
    // Legacy vault (no wrapping) or no vault → plain flag-only move is fine.

    return this.storage.moveToVault(id);
  }

  /**
   * Restore an item from the Secret Vault.
   * - Encrypted path: decrypt the blob, re-upload through the normal providers,
   *   and un-vault. Falls back to legacy flag-only restore when unencrypted.
   * @param {Object} [options]
   * @param {Array<string>} [options.targetHostKeys] - hosts to restore into
   *   (e.g. ['udrop','terabox']); when omitted, restores into all configured.
   */
  async restoreFromVault(id, options = {}) {
    const { targetHostKeys = null } = options;
    const current = await this.storage.getImageById(id);
    if (!current) {
      throw new Error('Vault item not found');
    }

    // make the restore show as an active upload in the central logs page
    await chrome.storage.local.set({ uploadActive: true, uploadStatusLogs: [], uploadStatus: '🔓 Starting vault restore...' });
    try {
      // Metadata-only vaulted link: no blob to decrypt or re-upload, so the
      // blob path below (and the legacy flag-only restore after it) must NOT
      // run — the legacy path would un-vault the row while leaving the
      // plaintext link fields blanked, i.e. a link with no URL. Decrypt the
      // metadata envelope and write the plaintext link fields back instead.
      if (current.encryptedMetadata && (Boolean(current.isLink) || getMediaItemKind(current) === 'link')) {
        await this.ensureVaultMasterKey();
        if (!this.vaultMasterKey) {
          throw new Error('Vault is locked. Unlock the vault before restoring this encrypted item.');
        }
        const meta = await decryptMetadata(this.vaultMasterKey, current.encryptedMetadata);
        await this.storage.updateImage(id, {
          isVaulted: false,
          wasVaulted: false,
          vaultMode: '',
          vaultedAt: '',
          vaultHost: '',
          vaultHosts: [],
          encryptedBlobUrl: '',
          encryptedBlobWatchUrl: '',
          encryptedBlobFileId: '',
          encryptedBlobHosts: [],
          encryptedBlobChunks: [],
          encryptedMetadata: '',
          encryptedMimeType: '',
          encryptedFileName: '',
          linkUrl: meta.linkUrl || '',
          pageTitle: meta.pageTitle || '',
          description: meta.description || '',
          tags: Array.isArray(meta.tags) ? meta.tags : [],
          faviconUrl: meta.faviconUrl || '',
          linkPreviewImageUrl: meta.linkPreviewImageUrl || '',
          lastVisitedAt: meta.lastVisitedAt || null,
          sourcePageUrl: meta.sourcePageUrl || '',
        });
        if (current.collectionId) {
          await this.storage.incrementCollectionCount(current.collectionId, 1);
        }
        await this.updateStatusWithLog('🔓 Link restored from vault.', 'success').catch(() => {});
        return true;
      }

      if (current.encryptedBlobUrl) {
        // The blob is encrypted — restoring it requires the master key. Heal a
        // napped worker first, and if the key is genuinely gone FAIL LOUDLY
        // instead of silently falling into the legacy flag-only restore, which
        // un-vaults the item without re-uploading any playable URL (real
        // data-availability bug).
        await this.ensureVaultMasterKey();
        if (!this.vaultMasterKey) {
          throw new Error('Vault is locked. Unlock the vault before restoring this encrypted item.');
        }
        try {
          await this.updateStatusWithLog('🔓 Decrypting vault blob...').catch(() => {});
          const blob = await this.decryptVaultBlob(
            current.encryptedBlobUrl,
            current.encryptedMimeType,
            current.encryptedBlobFileId,
            current.encryptedBlobChunks,
            current.vaultHost || DEFAULT_VAULT_BLOB_HOST,
            current.encryptedFileName || '',
            async ({ loaded, total, percent, stage }) => {
              const totalLabel = total ? this.formatBytes(total) : '';
              const loadedLabel = this.formatBytes(loaded);
              const pctLabel = percent !== null ? `${percent}%` : '';
              const msg = stage === 'download'
                ? `🔓 Downloading encrypted blob: ${pctLabel} (${loadedLabel}${totalLabel ? ` / ${totalLabel}` : ''})`
                : `🔓 Decrypting: ${pctLabel} (${loadedLabel}${totalLabel ? ` / ${totalLabel}` : ''})`;
              chrome.storage.local.set({ uploadStatus: msg }).catch(() => {});
              await this.appendUploadLog(msg).catch(() => {});
            },
            current.encryptedBlobHosts || null
          );
          const meta = await decryptMetadata(this.vaultMasterKey, current.encryptedMetadata);
          // songs were vaulted with kind 'audio' - they restore into the video hosts
          const isAudio = Boolean(meta.isAudio || meta.kind === 'audio');
          const isVideo = Boolean(meta.isVideo || isAudio || current.isVideo || String(meta.fileType || '').startsWith('video/') || String(meta.fileType || '').startsWith('audio/'));
          const fileName = meta.fileName || current.encryptedFileName || (isVideo ? 'video.mp4' : 'image.jpg');

        let restored = {
          pageTitle: meta.pageTitle || '',          description: meta.description || '',
          tags: Array.isArray(meta.tags) ? meta.tags : [],
          fileName,
          fileType: meta.fileType || blob.type || '',
          sourceImageUrl: meta.sourceImageUrl || '',
          sourcePageUrl: meta.sourcePageUrl || '',
          creationDate: meta.creationDate || null,
          width: meta.width || null,
          height: meta.height || null,
          duration: meta.duration || null,
        };

        if (isVideo) {
          const settings = await this.getMergedVideoHostSettings();
          const configured = getConfiguredVideoUploadServices(settings);
          const selected = filterUploadServicesByKeys(configured, targetHostKeys || null);
          const services = selected.length > 0 ? selected : configured;
          if (services.length === 0) {
            throw new Error('No video host configured to restore into.');
          }
          const uploadResults = {};
          const errors = [];
          for (const service of services) {
            const uploader = this[service.uploaderKey];
            if (!uploader) continue;
            await this.updateStatusWithLog(`🔓 Restoring video to ${service.label} (${this.formatBytes(blob.size)})...`)
              .catch(() => {});
            try {
              let result;
              if (service.uploadWithProgress && service.key === 'terabox') {
                // terabox uploadWithProgress is fetch-based (works in the MV3
                // service worker) and reports real per-chunk byte progress.
                let lastLogBytes = -1;
                const RESTORE_LOG_STEP = 20 * 1024 * 1024;
                result = await service.uploadWithProgress({
                  uploader,
                  blob,
                  settings,
                  data: { ...current, fileName },
                  onProgress: ({ loaded, total, percent }) => {
                    const totalLabel = total ? this.formatBytes(total) : this.formatBytes(blob.size);
                    const loadedLabel = this.formatBytes(loaded);
                    const pctLabel = percent !== null
                      ? `${percent}%`
                      : `${Math.round((loaded / blob.size) * 100)}%`;
                    chrome.storage.local.set({
                      uploadStatus: `🔓 Restoring to ${service.label}: ${pctLabel} (${loadedLabel} / ${totalLabel})`,
                    }).catch(() => {});
                    if (loaded - lastLogBytes >= RESTORE_LOG_STEP || loaded >= blob.size) {
                      lastLogBytes = loaded;
                      this.appendUploadLog(`🔓 Restoring to ${service.label}: ${pctLabel} (${loadedLabel} / ${totalLabel})`)
                        .catch(() => {});
                    }
                  },
                });
              } else {
                result = await service.upload({
                  uploader,
                  blob,
                  settings,
                  data: { ...current, fileName },
                });
              }
              uploadResults[service.key] = result;
              await this.updateStatusWithLog(`🔓 Restored video to ${service.label}.`, 'success')
                .catch(() => {});
            } catch (err) {
              errors.push(`${service.label}: ${err.message || String(err)}`);
              await this.updateStatusWithLog(`🔓 Restore to ${service.label} FAILED: ${err.message || String(err)}`, 'error')
                .catch(() => {});
            }
          }
          if (Object.keys(uploadResults).length === 0) {
            throw new Error(`Restore upload failed. ${errors.join(' | ')}`);
          }
          for (const [providerKey, result] of Object.entries(uploadResults)) {
            restored = mergeVideoProviderResult(restored, providerKey, result);
          }
          restored.isVideo = !isAudio;
          if (isAudio) {
            restored.isAudio = true;
            restored.kind = 'audio';
          }
        } else {
          const settings = await chrome.storage.sync.get(IMAGE_UPLOAD_SERVICES.flatMap((service) => service.apiKeyFields || []));
          const configured = getConfiguredImageUploadServices(settings);
          const selected = filterUploadServicesByKeys(configured, targetHostKeys || null);
          const services = selected.length > 0 ? selected : configured;
          if (services.length === 0) {
            throw new Error('No image host configured to restore into.');
          }
          const uploadResults = [];
          for (const service of services) {
            const uploader = this[service.uploaderKey];
            if (!uploader) continue;
            await this.updateStatusWithLog(`🔓 Restoring image to ${service.label}...`)
              .catch(() => {});
            try {
              const result = await service.upload({
                uploader,
                blob,
                settings,
                data: { ...current, imageUrl: current.sourcePageUrl },
              });
              uploadResults.push({ type: service.key, ...result });
              await this.updateStatusWithLog(`🔓 Restored image to ${service.label}.`, 'success')
                .catch(() => {});
            } catch (err) {
              console.warn(`${service.label} restore failed:`, err.message);
              await this.updateStatusWithLog(`🔓 Restore to ${service.label} failed: ${err.message || String(err)}`, 'error')
                .catch(() => {});
            }
          }
          const successful = uploadResults.filter((r) => r && !r.error && r.url);
          if (successful.length === 0) {
            throw new Error('Restore upload failed on all image hosts.');
          }
          for (const result of successful) {
            const service = getImageUploadService(result.type);
            restored = mergeImageProviderResult(restored, service?.key || result.type, result);
          }
        }

        await this.updateStatusWithLog('🔓 Saving restored item...').catch(() => {});
        await this.storage.updateImage(id, {
          ...restored,
          isVaulted: false,
          wasVaulted: false,
          vaultMode: '',
          vaultedAt: '',
          vaultHost: '',
          vaultHosts: [],
          encryptedBlobUrl: '',
          encryptedBlobWatchUrl: '',
          encryptedBlobFileId: '',
          encryptedBlobHosts: [],
          encryptedBlobChunks: [],
          encryptedMetadata: '',
          encryptedMimeType: '',
          encryptedFileName: '',
        });
        await this.updateStatusWithLog('🔓 Item restored from vault.', 'success').catch(() => {});

        if (current.collectionId) {
          await this.storage.incrementCollectionCount(current.collectionId, 1);
        }
        // The encrypted blob is gone from this item; its cached layout/chunks/URLs
        // must not survive it.
        this._invalidateVaultBlobCaches(id);
        await chrome.storage.local.set({ uploadActive: false }).catch(() => {});
        return true;
      } catch (error) {
        console.error('[Vault] Encrypted restore failed:', error);
        const errMsg = error?.message || String(error);
        await this.updateStatusWithLog(`🔓 VAULT RESTORE FAILED: ${errMsg}`, 'error').catch(() => {});
        throw new Error(`Vault restore failed: ${errMsg}`);
      }
      }

      // legacy flag-only restore — only reaches here for genuinely unencrypted
      // legacy vault items (no encryptedBlobUrl). Encrypted items always take
      // the decrypt→re-upload path above and never fall through silently.
      const result = await this.storage.restoreFromVault(id);
      await this.updateStatusWithLog('🔓 Legacy flag-only restore applied.', 'success').catch(() => {});
      return result;
    } catch (error) {
      console.error('[Vault] restore failed:', error);
      const errMsg = error?.message || String(error);
      await this.updateStatusWithLog(`🔓 VAULT RESTORE FAILED: ${errMsg}`, 'error').catch(() => {});
      throw new Error(`Vault restore failed: ${errMsg}`);
    } finally {
      await chrome.storage.local.set({ uploadActive: false }).catch(() => {});
    }
  }

  /**
   * Delete the encrypted vault blob (.bin) from every host it was uploaded to.
   * Without this, permanently deleting a vault item orphans the ciphertext on
   * the host forever — unreferenceable but still consuming account quota.
   * Loud by design: any copy that cannot be removed THROWS (the caller keeps
   * the row in trash with its blob fields intact, so the user can retry).
   * Never silently orphans a blob. TeraBox deletes move the file to the
   * account's recycle bin (recoverable), same as the Resolve-page orphan
   * deletes — nothing is hard-wiped from here.
   * @param {Object} item - trashed row carrying the encrypted* fields
   */
  async deleteVaultBlobFiles(item) {
    const copies = Array.isArray(item.encryptedBlobHosts) && item.encryptedBlobHosts.length > 0
      ? item.encryptedBlobHosts
      : (item.encryptedBlobUrl
        ? [{ host: item.vaultHost || DEFAULT_VAULT_BLOB_HOST, encryptedBlobUrl: item.encryptedBlobUrl, encryptedBlobFileId: item.encryptedBlobFileId || '', encryptedBlobMessageId: item.encryptedBlobMessageId || '' }]
        : []);
    if (copies.length === 0) return; // plain gallery item — no blob to clean up

    const settings = await this.getMergedVideoHostSettings().catch(() => ({}));
    const fileName = item.encryptedFileName || '';

    for (const copy of copies) {
      const host = String(copy.host || '').toLowerCase();
      const url = copy.encryptedBlobUrl || '';
      const fileId = copy.encryptedBlobFileId || '';
      try {
        if (host === 'udrop') {
          if (!fileId) throw new Error('item has no encryptedBlobFileId — cannot delete without it');
          if (!settings?.udropKey1 || !settings?.udropKey2) throw new Error('UDrop API keys not configured (Settings)');
          const uploader = new UDropUploader();
          const auth = await uploader.authorize(settings.udropKey1, settings.udropKey2);
          await deleteUdropFile(auth.access_token, auth.account_id, fileId);
          console.log(`[VAULT DELETE] udrop blob ${fileId} deleted`);
        } else if (host === 'terabox') {
          // Empty cookie is fine — authorizeTeraBox falls back to the live
          // browser session (chrome.cookies). If there is no session at all,
          // deleteTeraBoxFiles throws the right remediation message itself.
          const fsId = fileId || teraBoxFsIdFromUrl(url);
          if (!fsId) throw new Error('no fs_id (encryptedBlobFileId or ?fid= in the dlink) to resolve the path');
          const cookie = settings?.teraboxCookie || '';
          // Fast path: the vault upload puts blobs in the root folder, so the
          // root-only resolver (shared with the streaming hot path) usually hits.
          let path = await resolveTeraBoxFilePath(cookie, fsId, fileName);
          if (!path) {
            // Root miss: the file may sit in a subfolder (the fast resolver
            // only walks '/'). Fall back to the RECURSIVE listing — it throws
            // on a real listing failure instead of silently returning [], so a
            // broken listing can never masquerade as "file already gone".
            console.log(`[VAULT DELETE] terabox fs_id ${fsId} not in root — searching all folders`);
            const all = await listAllTeraBoxFiles(cookie);
            const hit = all.find((f) => String(f.fs_id) === String(fsId))
              || (fileName ? all.find((f) => f.server_filename === fileName) : null);
            path = String(hit?.path || '');
          }
          if (!path) {
            // The listing succeeded and is complete, but the file is nowhere on
            // the account: it was already deleted (recycle bin cleared, manual
            // delete, or an upload that never finished). The host has nothing
            // left to remove — say so loudly and release the row instead of
            // blocking trash forever on a file that no longer exists.
            console.warn(`[VAULT DELETE] terabox fs_id ${fsId} (${fileName || 'unnamed'}) absent from the account listing — already deleted, no host cleanup needed`);
            continue;
          }
          await deleteTeraBoxFiles(cookie, [path]);
          console.log(`[VAULT DELETE] terabox blob ${path} deleted (moved to recycle bin)`);
        } else if (host === 'telegram') {
          // The Bot API has NO file delete — the only way to remove a vault blob
          // from the channel is to delete the post it was sent as. That
          // unreferences the document (no gallery/resolve link points at it any
          // more); getFile can still resolve the file id until Telegram GCs the
          // bytes, so this is stated instead of pretending a hard wipe happened.
          const messageId = String(copy.encryptedBlobMessageId || item.encryptedBlobMessageId || '').trim();
          if (!messageId) {
            throw new Error('telegram copy has no encryptedBlobMessageId — the channel post carrying the blob cannot be located without it');
          }
          const token = String(settings?.telegramBotToken || '').trim();
          const channel = String(settings?.telegramChannel || '').trim();
          if (!token || !channel) {
            throw new Error(
              `Telegram bot token/channel not configured (Settings → API Keys, missing ${
                !token ? 'telegramBotToken' : 'telegramChannel'
              }). Item kept in trash so the message id is not lost.`
            );
          }
          try {
            await deleteTelegramMessage({ token, channel, messageId });
            console.log(`[VAULT DELETE] telegram blob post ${messageId} deleted — the document it carried is now unreferenced (the Bot API has no file delete, so the bytes drop when Telegram GCs them)`);
          } catch (err) {
            const message = String(err?.message || err);
            if (/message to delete not found/i.test(message)) {
              console.warn(`[VAULT DELETE] telegram message ${messageId} already gone from the channel — releasing the row`);
              continue;
            }
            if (/message can't be deleted/i.test(message)) {
              // The Bot API refuses posts older than 48h — and returns this
              // SAME error even after the post was deleted manually, because
              // the age check fires before the existence check (proven
              // 2026-11-26, vault msg 650). So a retry can never clear it
              // by the Bot API alone. Ask the native host (Telethon)
              // whether the post is actually gone: gone = release, still
              // there = keep the row and say so. Never treat the age error
              // itself as "gone" — that would orphan a still-live post.
              let gone;
              try {
                gone = await isTelegramPostGoneNative({ messageId, channel });
              } catch (nativeErr) {
                throw new Error(
                  `telegram post ${messageId} delete failed: ${message}. ` +
                    `The native-host check also failed (${nativeErr?.message || nativeErr}), so the post's state is unknown. ` +
                    'Item kept in trash — delete the post in the channel, then retry.'
                );
              }
              if (gone) {
                console.warn(`[VAULT DELETE] telegram message ${messageId} is gone from the channel (native-host verified) — releasing the row`);
                continue;
              }
              throw new Error(
                `telegram post ${messageId} delete failed: ${message}. ` +
                  'The post is older than the bot\'s 48h delete window and still exists — delete it in the channel, then retry.'
              );
            }
            throw new Error(
              `telegram post ${messageId} delete failed: ${message}. ` +
                'Item kept in trash — fix the issue and retry (if the post is older than the bot can delete, delete it in the channel manually, then retry).'
            );
          }
        } else {
          throw new Error(`unsupported vault blob host "${host}" — cannot delete the blob`);
        }
      } catch (err) {
        throw new Error(`Vault blob delete failed on ${host}: ${err.message || err}. Item kept in trash — fix the host issue and retry.`);
      }
    }
  }

  /**
   * Delete the channel message(s) a trashed row posted to Telegram — the image
   * and video host copies each carry their own messageId in extra_metadata
   * (mirrored in web hostDeletes.deleteTelegramPostsForItem). Same rules as
   * the vault-blob deletes: no messageId = never touched the channel (no-op),
   * missing token/channel = THROW (row stays, ids not lost), Telegram's
   * "message to delete not found" = verifiable absence → loud warn + release
   * (2.13.3) so an already-deleted post can never trap the row, anything else
   * = THROW so the post is never orphaned silently.
   */
  async deleteTelegramPosts(item) {
    const imageLink = getImageProviderLinks(item)?.telegram;
    const videoLink = getVideoProviderLinks(item)?.telegram;
    const messageIds = [...new Set(
      [imageLink?.messageId, videoLink?.messageId]
        .map((value) => String(value || '').trim())
        .filter(Boolean)
    )];
    if (messageIds.length === 0) return;

    const settings = await chrome.storage.sync.get(['telegramBotToken', 'telegramChannel']);
    const token = String(settings?.telegramBotToken || '').trim();
    const channel = String(settings?.telegramChannel || '').trim();
    if (!token || !channel) {
      throw new Error(
        `Telegram post delete needs the bot token and channel in Settings (missing ${
          !token ? 'telegramBotToken' : 'telegramChannel'
        }). Item kept in trash so the message ids are not lost.`
      );
    }

    for (const messageId of messageIds) {
      try {
        await deleteTelegramMessage({ token, channel, messageId });
        console.log(`[TG DELETE] message ${messageId} deleted from the channel`);
      } catch (err) {
        const message = String(err?.message || err);
        if (/message to delete not found/i.test(message)) {
          console.warn(`[TG DELETE] message ${messageId} already gone from the channel — releasing the row`);
          continue;
        }
        if (/message can't be deleted/i.test(message)) {
          // Same 48h trap as the vault-blob delete (see deleteVaultBlobFiles):
          // the Bot API returns this error even for a post that was already
          // deleted manually, so ask the native host whether it is gone.
          let gone;
          try {
            gone = await isTelegramPostGoneNative({ messageId, channel });
          } catch (nativeErr) {
            throw new Error(
              `Telegram post delete failed for message ${messageId}: ${message}. ` +
                `The native-host check also failed (${nativeErr?.message || nativeErr}), so the post's state is unknown. ` +
                'Item kept in trash — delete the post in the channel, then retry.'
            );
          }
          if (gone) {
            console.warn(`[TG DELETE] message ${messageId} is gone from the channel (native-host verified) — releasing the row`);
            continue;
          }
          throw new Error(
            `Telegram post delete failed for message ${messageId}: ${message}. ` +
              'The post is older than the bot\'s 48h delete window and still exists — delete it in the channel, then retry.'
          );
        }
        throw new Error(
          `Telegram post delete failed for message ${messageId}: ${message}. ` +
            "Item kept in trash — fix the issue and retry (if the post predates Telegram's bot-delete window, delete it manually in the channel, then retry)."
        );
      }
    }
  }

  /**
   * Permanent delete that removes the encrypted vault blob from its host(s)
   * BEFORE dropping the row. A host delete failure throws, so the row (and its
   * blob fields) survive in trash and the user can retry after fixing the
   * host/credentials — the blob is never orphaned silently.
   */
  async permanentlyDeleteItem(id) {
    const item = await this.storage.getTrashedImageById(id);
    if (!item) throw new Error('Trashed item not found');
    await this.deleteVaultBlobFiles(item);
    this._invalidateVaultBlobCaches(id);
    await this.deleteTelegramPosts(item);
    // Gallery host copies (Filemoon / uDrop / TeraBox) — audit P0 #3. The
    // vault-blob and Telegram deletes above are retry-safe (already-gone
    // releases); gallery copies run after them and before the row delete.
    // A host failure throws, so the row (and its host ids) survive in trash.
    // Unidentifiable copies only warn (see galleryHostDeletes.js) — the
    // summary is logged loudly and returned to the caller, never swallowed.
    const gallerySettings = await this.getMergedVideoHostSettings().catch(() => ({}));
    const galleryResult = await deleteGalleryHostCopies(item, gallerySettings);
    for (const warning of galleryResult.warnings) {
      console.warn(`[GALLERY DELETE] ${warning.detail}`);
    }
    for (const released of galleryResult.released) {
      console.warn(`[GALLERY DELETE] ${released.detail}`);
    }
    await this.storage.permanentlyDelete(id);
    return galleryResult;
  }

  /**
   * Empty trash: deletes every trashed item (host blobs first). Items whose
   * host delete fails SURVIVE — a blocked item never silently vanishes from
   * the DB while its blob lives on, and never blocks the deletable items.
   */
  async emptyTrashItems() {
    const trashed = await this.storage.getTrashedImages();
    let deleted = 0;
    let survivors = 0;
    for (const item of trashed) {
      try {
        await this.permanentlyDeleteItem(item.id);
        deleted += 1;
      } catch (err) {
        survivors += 1;
        console.error(`[EMPTY TRASH] item ${item.id} survived: ${err.message || err}`);
      }
    }
    if (survivors > 0) {
      throw new Error(`${survivors} of ${trashed.length} item(s) could not be deleted (host blob delete failed — see console for per-item reasons). They remain in trash; reload trash to see them.`);
    }
    return deleted;
  }

  /**
   * Handle runtime messages
   * @param {Object} request - Message request
   * @param {chrome.runtime.MessageSender} sender - Message sender
   * @param {Function} sendResponse - Response callback
   * @returns {boolean} - Keep message channel open
   */
  handleMessage(request, sender, sendResponse) {
    const { action } = request;

    switch (action) {
      case 'uploadImage':
        this.handleImageUpload(request.data)
          .then(async result => {
            if (result?.isVaulted) await this.notifyVaultMembershipChanged();
            sendResponse({ success: true, data: result });
          })
          .catch(error => sendResponse({
            success: false, 
            error: error.message,
            duplicate: error.duplicate || null,
            allDuplicates: error.allDuplicates || null
          }));
        return true;

      case 'cancelUpload':
        this.cancelActiveUpload()
          .then(result => sendResponse({ success: true, data: result }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'uploadRunStarted':
        startUploadRun(request.data || {})
          .then(run => sendResponse({ success: true, data: run }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'uploadRunProgress':
        updateUploadRun(request.data || {})
          .then(run => sendResponse({ success: true, data: run }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'uploadRunFinished':
        finishUploadRun(request.data?.status, request.data?.summary || '', request.data?.extra || {})
          .then(run => sendResponse({ success: true, data: run }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'getUploadRunState':
        getUploadRun()
          .then(run => sendResponse({ success: true, data: run }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'reconcileUploadRun':
        this.reconcileStaleUploadRuns(request.data?.reason || '')
          .then(run => sendResponse({ success: true, data: run }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'repairUploadState':
        this.repairUploadState({ force: Boolean(request.data?.force) })
          .then(data => sendResponse({ success: true, data }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'getImages':
        this.storage.getAllImages()
          .then(images => sendResponse({ success: true, data: images }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'getVaultImages':
        this.storage.getVaultImages()
          .then(images => sendResponse({ success: true, data: images }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'getVaultConfig':
        this.storage.getVaultConfig()
          .then(config => sendResponse({ success: true, data: config }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'saveVaultConfig':
        this.storage.saveVaultConfig(request.data?.config || request.config)
          .then(() => sendResponse({ success: true, data: null }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'vaultSetMasterKey':
        this.setVaultMasterKey(request.data?.keyB64)
          .then(() => sendResponse({ success: true, data: null }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'vaultGetMasterKey':
        this.getVaultMasterKeyB64()
          .then((keyB64) => sendResponse({ success: true, data: { keyB64: keyB64 || null } }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'vaultClearMasterKey':
        // Locking must drop the session copy too, otherwise a napped worker
        // would heal the key straight back out of storage on the next read.
        this.clearVaultMasterKey()
          .then(() => sendResponse({ success: true, data: null }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'getVaultStatus':
        this.getVaultStatus()
          .then((status) => sendResponse({ success: true, data: status }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'pushCookieSync':
        this.pushCookieSyncNow()
          .then((result) => sendResponse({ success: true, data: result }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'getCookieSyncStatus':
        this.getCookieSyncStatus()
          .then((status) => sendResponse({ success: true, data: status }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'vaultUnlockWithPasscode':
        this.unlockVaultWithPasscode(request.data?.passcode)
          .then((result) => sendResponse({ success: true, data: result || null }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'vaultDecryptBlob':
        this.decryptVaultBlob(
          request.data?.url,
          request.data?.mimeType,
          request.data?.fileId,
          request.data?.chunks,
          request.data?.vaultHost || DEFAULT_VAULT_BLOB_HOST,
          request.data?.fileName || '',
          null,
          request.data?.hostCopies || null,
          request.data?.id || ''
        )
          .then((blob) => sendResponse({ success: true, data: { blob } }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'vaultProbeBlobFormat':
        this.probeVaultBlobFormat(request.data)
          .then((result) => sendResponse({ success: true, data: result }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      // Plaintext range fetch for preview derivation (2.12.88): downloads and
      // decrypts ONLY the chunks covering [start, end]. A preview is moov +
      // one frame — never the whole movie.
      case 'vaultFetchPlaintextRange':
        this.fetchVaultPlaintextRange(request.data)
          .then((bytes) => sendResponse({ success: true, data: bytes }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'vaultResolveStreamUrls':
        this.resolveVaultStreamUrls(request.data)
          .then((copies) => sendResponse({ success: true, data: { copies } }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'getImageById':
        this.storage.getImageById(request.data.id)
          .then(image => sendResponse({ success: true, data: image }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'updateImage':
        this.storage.updateImage(request.data.id, request.data)
          .then(() => sendResponse({ success: true }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'refreshLinkPreview':
        this.refreshLinkPreview(request.data?.id, request.data?.failedUrl)
          .then((result) => sendResponse({ success: true, data: result }))
          .catch((error) => sendResponse({ success: false, error: error.message }));
        return true;

      case 'linkProviderFileToItem':
        this.storage.linkProviderFileToItem(request.data.id, request.data.providerKey, request.data.link)
          .then(() => sendResponse({ success: true }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'deleteImage':
        this.storage.moveToTrash(request.data?.id || request.id)
          .then(() => sendResponse({ success: true, data: null }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'moveToVault':
        this.moveItemToVault(request.data?.id || request.id, {
          sourceHost: request.data?.sourceHost || '',
          vaultHosts: request.data?.vaultHosts ?? request.data?.vaultHost ?? DEFAULT_VAULT_BLOB_HOST,
        })
          .then(() => this.notifyVaultMembershipChanged())
          .then(() => sendResponse({ success: true, data: null }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'restoreFromVault':
        this.restoreFromVault(request.data?.id || request.id, {
          targetHostKeys: request.data?.targetHostKeys || null,
        })
          .then(async () => {
            await this.notifyVaultMembershipChanged();
            // The item left the vault for the gallery — its encrypted preview
            // is no longer meaningful. Loud on failure, never blocks the
            // restore itself (2.12.83).
            await this.storage
              .deleteVaultPreview(request.data?.id || request.id)
              .catch((err) => console.warn(`[VAULT PREVIEW] cleanup after restore failed: ${err.message || err}`));
            sendResponse({ success: true, data: null });
          })
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      // Vault preview persistence (2.12.83). The page derives a preview from
      // the decrypted media after unlock, encrypts it with the vault key, and
      // stores the base64 ciphertext here. getVaultImages never reads this
      // table — the card fetches its own row lazily through getVaultPreview.
      case 'getVaultPreview':
        this.storage.getVaultPreview(request.data?.id || request.id)
          .then((b64) => sendResponse({ success: true, data: b64 || '' }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'saveVaultPreview':
        this.storage.saveVaultPreview(request.data?.id || request.id, request.data?.data || '')
          .then(() => sendResponse({ success: true }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'deleteVaultPreview':
        this.storage.deleteVaultPreview(request.data?.id || request.id)
          .then(() => sendResponse({ success: true }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'deleteFromVault':
        this.storage.deleteVaultItem(request.data?.id || request.id)
          .then(() => this.notifyVaultMembershipChanged())
          .then(() => sendResponse({ success: true, data: null }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'getTrashedImages':
        this.storage.getTrashedImages()
          .then(images => sendResponse({ success: true, data: images }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'getTrashedImageById':
        this.storage.getTrashedImageById(request.data.id)
          .then(image => sendResponse({ success: true, data: image }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'restoreFromTrash':
        this.storage.restoreFromTrash(request.data.id)
          // restoreFromTrash returns FALSE (not throw) when the id is not in
          // the trash — report it loudly instead of a fake success (2.12.77:
          // the trash card vanished while the row stayed deleted).
          .then(async (restored) => {
            if (restored === false) {
              return sendResponse({ success: false, error: 'Restore failed: item was not found in the trash' });
            }
            await this.notifyVaultMembershipChanged();
            sendResponse({ success: true });
          })
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'permanentlyDelete':
        this.permanentlyDeleteItem(request.data.id)
          .then((result) => sendResponse({ success: true, data: result }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'emptyTrash':
        this.emptyTrashItems()
          .then(count => sendResponse({ success: true, data: count }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'updateTrashedImage':
        this.storage.updateTrashedImage(request.data.id, request.data.updates)
          .then(() => sendResponse({ success: true }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'extractMetadata':
        this.extractMetadataOnly(request.imageUrl, request.pageUrl, request.fileName, request.fileMimeType, request.fileLastModified)
          .then(metadata => sendResponse({ success: true, metadata }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'checkVideoDuplicate':
        this.storage.findSavedVideoDuplicate(request.data)
          .then(duplicate => sendResponse({ success: true, data: duplicate, duplicate }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'resolveImagePreview':
        // NOTE: this action's caller sends either a flat message
        // ({ action, imageUrl, pageUrl }) or the app's usual wrapped shape
        // ({ action, data: { imageUrl, pageUrl } }). Reading only one of them made the
        // wrapped caller fetch `undefined` and die on "Unsupported media source" — a real
        // bug, surfaced by the vault upload path that has no local file bytes to fall on.
        this.fetchImageAsDataUrl(
          request.imageUrl ?? request.data?.imageUrl,
          request.pageUrl ?? request.data?.pageUrl
        )
          // `data` wrapper on purpose: every app-side caller reads responses through
          // useChromeMessage, which resolves `response.data`. Answering `{ success, dataUrl }`
          // made a SUCCESSFUL fetch look like an empty payload to the wrapped caller.
          .then(dataUrl => sendResponse({ success: true, data: { dataUrl } }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'createCollection':
        this.storage.createCollection(request.data)
          .then(collection => sendResponse({ success: true, data: collection }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'getCollections':
        this.storage.getCollections()
          .then(collections => sendResponse({ success: true, data: collections }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'updateCollection':
        this.storage.updateCollection(request.data.id, request.data.updates)
          .then(collection => sendResponse({ success: true, data: collection }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'deleteCollection':
        this.storage.deleteCollection(request.data.id)
          .then(() => sendResponse({ success: true }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'getImagesByCollection':
        this.storage.getImagesByCollection(request.data.collectionId)
          .then(images => sendResponse({ success: true, data: images }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'exportFirestoreBackup':
        this.storage.exportFullDatabase()
          .then(backup => sendResponse({ success: true, data: backup }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'getVideoThumbnail':
        this.getVideoThumbnail(request.data?.providerKey || request.providerKey, request.data?.filecode || request.filecode)
          .then(thumbnailUrl => sendResponse({ success: true, data: thumbnailUrl }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'getVideoPlaybackUrl':
        this.getVideoPlaybackUrl(
          request.data?.providerKey || request.providerKey,
          request.data?.filecode || request.filecode,
          request.data?.fileName || request.fileName
        )
          .then(playbackUrl => sendResponse({ success: true, data: playbackUrl }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'updateVideoThumbnail':
        this.storage.updateVideoThumbnail(
          request.data?.imageId || request.imageId,
          request.data?.providerKey || request.providerKey,
          request.data?.thumbnailUrl || request.thumbnailUrl
        )
          .then(() => sendResponse({ success: true }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'nativeDownload':
        this.handleNativeDownload(request.url, request.requestId, request.format)
          .then(result => sendResponse({
            success: true,
            filePath: result.filePath,
            message: result.message,
            stdout: result.stdout,
            stderr: result.stderr
          }))
          .catch(error => {
            const errorPayload = error && typeof error === 'object'
              ? error
              : { message: error?.message || String(error) };

            sendResponse({
              success: false,
              error: errorPayload.message || 'Download failed',
              stdout: errorPayload.stdout,
              stderr: errorPayload.stderr,
              details: errorPayload
            });
          });
        return true;

      case 'cancelNativeDownload':
        this.cancelNativeDownload(request.requestId)
          .then(result => sendResponse({ success: true, data: result }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'nativeHostCommand':
        this.handleNativeHostCommand(request.command, request.data || {})
          .then(result => sendResponse({ success: true, data: result }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'nativeVideoNormalize':
        this.handleNativeVideoNormalize(request.data || {})
          .then(result => sendResponse({ success: true, data: result }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'checkNativeDownloadJournal':
        this.checkNativeDownloadJournal(request.requestId || '')
          .then(result => sendResponse({ success: true, data: result }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'reconcileStaleNativeDownload':
        this.reconcileStaleNativeDownload()
          .then(() => sendResponse({ success: true }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'getVideoHostSettings':
        this.getMergedVideoHostSettings()
          .then(settings => sendResponse({ success: true, data: settings }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'saveUploadedVideo':
        this.saveUploadedVideo(request.data)
          .then(result => sendResponse({ success: true, data: result }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'saveVaultedUpload':
        this.saveVaultedUpload(request.data)
          .then(result => this.notifyVaultMembershipChanged().then(() => sendResponse({ success: true, data: result })))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'createPendingUpload':
        this.createPendingUpload(request.data)
          .then(result => sendResponse({ success: true, data: result }))
          .catch(error => sendResponse({
            success: false,
            error: error.message,
            duplicate: error.duplicate || null,
            allDuplicates: error.allDuplicates || null,
          }));
        return true;

      case 'finalizeUploadedVideo':
        this.finalizeUploadedVideo(request.data)
          .then(result => sendResponse({ success: true, data: result }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'retryVideoHostUpload':
        this.retryVideoHostUpload(request.data)
          .then(result => sendResponse({ success: true, data: result }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'retryImageHostUpload':
        this.retryImageHostUpload(request.data)
          .then(result => sendResponse({ success: true, data: result }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'uploadScene':
        this.handleSceneUpload(request.data)
          .then(result => sendResponse({ success: true, data: result }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'fetchFile':
        this.handleFetchFile({ mediaId: request.mediaId, url: request.url })
          .then(result => sendResponse({ success: true, data: result }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'getSceneDirectUrl':
        this.getSceneDirectUrl({ mediaId: request.mediaId, url: request.url })
          .then(url => sendResponse({ success: true, data: url }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      case 'getSceneConfig':
        this.getSceneConfig({ mediaId: request.mediaId })
          .then(cfg => sendResponse({ success: true, data: cfg }))
          .catch(error => sendResponse({ success: false, error: error.message }));
        return true;

      default:
        console.warn('Unknown background action:', action);
        sendResponse({ success: false, error: `Unknown background action: ${action}` });
        return false;
    }
  }

  /**
   * Update upload status
   * @param {string} message - Status message
   */
  updateStatus(message) {
    chrome.storage.local.set({ uploadStatus: message });
  }

  async appendUploadLog(message, type = 'info') {
    const entry = {
      timestamp: new Date().toLocaleTimeString(),
      message,
      type,
    };

    const result = await chrome.storage.local.get(['uploadStatusLogs']);
    const nextLogs = [entry, ...(result.uploadStatusLogs || [])].slice(0, 200);
    await chrome.storage.local.set({ uploadStatusLogs: nextLogs });
  }

  async updateStatusWithLog(message, type = 'info') {
    this.updateStatus(message);
    await this.appendUploadLog(message, type);
  }

  /**
   * Keep the run's heartbeat fresh while a transfer is in flight.
   *
   * Image uploads do not report byte-level progress, so without this the run
   * would look stalled for the whole transfer and the watchdog would settle a
   * perfectly healthy upload.
   */
  startUploadHeartbeat() {
    this.stopUploadHeartbeat();
    this.uploadHeartbeatTimer = setInterval(() => {
      updateUploadRun({}).catch((error) => {
        console.debug('Upload heartbeat failed:', error);
      });
    }, 30 * 1000);
  }

  /**
   * Stop the heartbeat. Always called from the upload's finally block.
   */
  stopUploadHeartbeat() {
    if (this.uploadHeartbeatTimer) {
      clearInterval(this.uploadHeartbeatTimer);
      this.uploadHeartbeatTimer = null;
    }
  }

  buildNativeDownloadLogEntry(message, type = 'info', stream = '') {
    return {
      timestamp: new Date().toLocaleTimeString(),
      createdAt: Date.now(),
      message,
      type,
      stream,
    };
  }

  summarizeNativeDownloadMessage(message, fallback = '') {
    const raw = String(message || '').trim();
    if (!raw) {
      return fallback;
    }

    if (/yt-dlp failed/i.test(raw)) {
      const details = raw
        .split(/\r?\n/)
        .filter((line) => !/^\s*\[debug\]/i.test(line) && !/^\s*\[\w+\] Extracting URL/i.test(line))
        .join('\n');

      if (/raise_login_required|log in for access|may not be comfortable for some audiences/i.test(details)) {
        return 'yt-dlp failed. This post is restricted and needs a logged-in session for that site.';
      }
      if (/unable to extract universal data for rehydration/i.test(details)) {
        return 'yt-dlp failed. The site returned a page it could not read. This is usually temporary, so try again.';
      }
      if (/googlevideo.*403|403.*googlevideo|HTTP Error 403.*fragment/i.test(details)) {
        return '[RETRY_WITH_BEST_FORMAT]yt-dlp failed with HTTP 403 on video CDN. This video may have higher format restrictions. Click "Retry with best" to try single-stream format instead.';
      }
      if (/HTTP Error 403/i.test(details)) {
        return 'yt-dlp failed. The site refused the request before the download started.';
      }
      if (/sign in to confirm your age/i.test(details)) {
        return 'yt-dlp failed. The video appears to require an age-confirmed session.';
      }
      if (/sign in to confirm you['’]?re not a bot/i.test(raw)) {
        return 'yt-dlp failed. The site is asking for a logged-in session.';
      }
      if (/unable to open for writing/i.test(raw)) {
        return 'yt-dlp failed. The output file could not be created.';
      }
      if (/cookie (?:file|jar)? ?(?:not found|is empty|expired|invalid|rejected)|failed to (?:load|parse|read) cookies|no cookies found/i.test(details)) {
        return 'yt-dlp failed. The cookie file could not be used for this download.';
      }
      return 'yt-dlp failed. Check the logs below for the full output.';
    }

    if (/native host disconnected unexpectedly/i.test(raw)) {
      return 'Native host disconnected unexpectedly.';
    }

    if (/download timed out/i.test(raw)) {
      return 'Download timed out while waiting for the native host.';
    }

    return raw.split(/\r?\n/)[0].slice(0, 220);
  }

  async getActiveNativeDownloadRecord() {
    const result = await chrome.storage.local.get(ACTIVE_NATIVE_DOWNLOAD_KEY);
    return result?.[ACTIVE_NATIVE_DOWNLOAD_KEY] || null;
  }

  async setActiveNativeDownloadRecord(record) {
    await chrome.storage.local.set({
      [ACTIVE_NATIVE_DOWNLOAD_KEY]: record,
    });
  }

  async appendNativeDownloadLog(requestId, message, type = 'info', stream = '') {
    const current = await this.getActiveNativeDownloadRecord();
    if (!current || current.requestId !== requestId) {
      return;
    }

    const entry = this.buildNativeDownloadLogEntry(message, type, stream);
    // "Stop signal sent" is just an ack that the kill was dispatched — the
    // download hasn't actually exited yet, so don't settle on it. Only settle
    // when yt-dlp itself exits (small "Download stopped" message) or the host
    // reports a real failure while we were cancelling.
    const shouldSettle =
      current.status === 'cancelling' &&
      /yt-dlp failed|download stopped|native host disconnected unexpectedly|native host download failed/i.test(
        String(message || '')
      );

    await this.setActiveNativeDownloadRecord({
      ...current,
      status: shouldSettle ? 'cancelled' : current.status,
      updatedAt: Date.now(),
      completedAt: shouldSettle ? Date.now() : current.completedAt,
      lastMessage: shouldSettle ? 'Download stopped.' : message,
      logs: [entry, ...(current.logs || [])].slice(0, 300),
    });
  }

  async updateActiveNativeDownload(requestId, updates = {}) {
    const current = await this.getActiveNativeDownloadRecord();
    if (!current || current.requestId !== requestId) {
      return;
    }

    await this.setActiveNativeDownloadRecord({
      ...current,
      ...updates,
      updatedAt: Date.now(),
    });
  }

  async startActiveNativeDownload(requestId, url, sourceUrl = '') {
    const startMessage = `Sending native download request: ${url}`;
    const previous = await this.getActiveNativeDownloadRecord();
    const sameRequest = previous && previous.requestId === requestId;
    // A browser-resolved retry restarts the same request id — keep the logs
    // and the original page URL so the whole attempt chain stays visible.
    const keptLogs = sameRequest && Array.isArray(previous.logs) ? previous.logs : [];
    await this.setActiveNativeDownloadRecord({
      requestId,
      url,
      sourceUrl: sourceUrl || (sameRequest ? previous.sourceUrl || previous.url : '') || url,
      status: 'running',
      startedAt: sameRequest ? previous.startedAt || Date.now() : Date.now(),
      updatedAt: Date.now(),
      lastMessage: startMessage,
      logs: [this.buildNativeDownloadLogEntry(startMessage), ...keptLogs].slice(0, 300),
    });
  }

  async finishActiveNativeDownload(requestId, updates = {}) {
    const current = await this.getActiveNativeDownloadRecord();
    if (!current || current.requestId !== requestId) {
      return;
    }

    await this.setActiveNativeDownloadRecord({
      ...current,
      ...updates,
      updatedAt: Date.now(),
      completedAt: Date.now(),
    });
  }

  async getActiveNativeDownloadStatus(requestId) {
    const current = await this.getActiveNativeDownloadRecord();
    if (!current || current.requestId !== requestId) {
      return '';
    }

    return String(current.status || '');
  }

  async cancelNativeDownload(requestId = '') {
    const activeRequestId = String(requestId || '').trim();
    if (!activeRequestId) {
      throw new Error('Missing native download request id.');
    }

    // Synchronous in-memory flag so concurrent port handlers see cancellation
    // immediately, before the async storage write lands (avoids race that
    // surfaced as "Error when communicating with the native messaging host." x4).
    this.cancellingNativeDownloads.add(activeRequestId);

    await this.updateActiveNativeDownload(activeRequestId, {
      status: 'cancelling',
      lastMessage: 'Stopping native download...',
    });
    await this.appendNativeDownloadLog(activeRequestId, 'Stopping native download...', 'warning', 'system');

    try {
      const result = await this.handleNativeHostCommand('cancel_download', {
        request_id: activeRequestId,
      }, 10000);

      // Don't mark as cancelled yet — the download port's onMessage/onDisconnect
      // will settle the record when yt-dlp actually exits (with a small
      // "Download stopped by user" message). We just acknowledge the kill signal.
      await this.updateActiveNativeDownload(activeRequestId, {
        lastMessage: result?.message || 'Stop signal sent to native host.',
      });
      await this.appendNativeDownloadLog(
        activeRequestId,
        result?.message || 'Stop signal sent to native host.',
        'info',
        'system'
      );

      // Fallback: if the original host never settles (e.g., it crashed), force
      // to cancelled after a short grace period so the UI doesn't stay stuck.
      setTimeout(async () => {
        const status = await this.getActiveNativeDownloadStatus(activeRequestId);
        if (status === 'cancelling') {
          await this.finishActiveNativeDownload(activeRequestId, {
            status: 'cancelled',
            error: '',
            lastMessage: 'Download stopped.',
          });
          await this.appendNativeDownloadLog(activeRequestId, 'Download stopped.', 'warning', 'system');
          this.cancellingNativeDownloads.delete(activeRequestId);
        }
      }, 12000);

      return result;
    } catch (error) {
      const rawMsg = error?.message || 'Failed to stop native download.';
      const isHostGone = /Error when communicating with the native messaging host|Native host disconnected/i.test(rawMsg);
      // If the host is gone while we were trying to cancel, treat it as a
      // successful stop — the download process died with the host, which is
      // the desired outcome for the user.
      if (isHostGone) {
        await this.updateActiveNativeDownload(activeRequestId, {
          lastMessage: 'Stop signal sent — host connection closed.',
        });
        await this.appendNativeDownloadLog(activeRequestId, 'Stop signal sent — host connection closed. Download will be marked as stopped.', 'warning', 'system');
        setTimeout(async () => {
          const status = await this.getActiveNativeDownloadStatus(activeRequestId);
          if (status === 'cancelling') {
            await this.finishActiveNativeDownload(activeRequestId, { status: 'cancelled', error: '', lastMessage: 'Download stopped.' });
            await this.appendNativeDownloadLog(activeRequestId, 'Download stopped.', 'warning', 'system');
            this.cancellingNativeDownloads.delete(activeRequestId);
          }
        }, 2000);
        return { message: 'Host connection closed — download stopped.' };
      }
      await this.updateActiveNativeDownload(activeRequestId, {
        status: 'failed',
        lastMessage: rawMsg,
      });
      await this.appendNativeDownloadLog(activeRequestId, rawMsg, 'error', 'system');
      this.cancellingNativeDownloads.delete(activeRequestId);
      throw error;
    }
  }

  // Shared completion settle: persists the pending auto-upload (so the file
  // flows into the upload flow exactly like a normal completion), finishes the
  // active download record and logs the result. Used by the live native host
  // response and by journal adoption after an extension reload.
  async settleNativeDownloadCompleted(activeRequestId, url, filePath, message = 'Download complete') {
    const focused = await this.isExtensionUiFocused();
    const handoffId = activeRequestId || ('pau-' + Date.now() + '-' + Math.random().toString(36).slice(2, 8));
    const pendingAutoUpload = {
      id: handoffId,
      autoOpenUpload: true,
      downloadFilePath: filePath || '',
      downloadSourceUrl: url,
      createdAt: Date.now(),
      pausedUntilFocus: !focused,
    };

    await chrome.storage.local.set({ pendingAutoUpload });
    await this.finishActiveNativeDownload(activeRequestId, {
      status: 'completed',
      filePath: filePath || '',
      lastMessage: message,
    });
    await this.appendNativeDownloadLog(
      activeRequestId,
      filePath ? `Downloaded to: ${filePath}` : message,
      'success',
      'system'
    );
    if (!focused) {
      await this.notifyTabNotFocused();
    }
  }

  // The host persists a per-request completion journal in the temp dir (see
  // the native host). Because the host keeps downloading even after the
  // extension port dies, the journal lets the extension adopt the real
  // outcome after a reload instead of marking the download interrupted.
  async checkNativeDownloadJournal(requestId = '') {
    const activeRequestId = String(requestId || '').trim();
    if (!activeRequestId) return { status: 'unreachable' };

    try {
      const result = await this.handleNativeHostCommand('read_download_journal', {
        request_id: activeRequestId,
      }, 3000);

      const journalStatus = String(result?.message || '');
      if (journalStatus === 'completed' || journalStatus === 'failed') {
        let journal = {};
        try {
          journal = JSON.parse(result?.stdout || '{}');
        } catch (_) {
          journal = {};
        }
        const current = await this.getActiveNativeDownloadRecord();
        if (current && current.requestId === activeRequestId) {
          if (journalStatus === 'completed') {
            await this.settleNativeDownloadCompleted(
              activeRequestId,
              current.sourceUrl || current.url || '',
              journal?.file_path || result?.filePath || '',
              journal?.message || 'Download complete (recovered after extension reload)'
            );
          } else {
            const failedMessage = journal?.message || 'Native host download failed after extension reload';
            await this.finishActiveNativeDownload(activeRequestId, {
              status: 'failed',
              error: failedMessage,
              filePath: journal?.file_path || '',
              lastMessage: this.summarizeNativeDownloadMessage(
                failedMessage,
                'Native host download failed after extension reload'
              ),
            });
            await this.appendNativeDownloadLog(activeRequestId, failedMessage, 'error', 'system');
          }
        }
        await this.cleanupNativeDownloadJournal(activeRequestId);
        return { status: journalStatus };
      }

      // "missing" means the host that answered never saw this request — the
      // original host process is still busy downloading and will write the
      // journal when it finishes.
      return { status: journalStatus === 'missing' ? 'running' : journalStatus };
    } catch (error) {
      return { status: 'unreachable' };
    }
  }

  async cleanupNativeDownloadJournal(requestId = '') {
    const activeRequestId = String(requestId || '').trim();
    if (!activeRequestId) return;
    try {
      await this.handleNativeHostCommand('delete_download_journal', {
        request_id: activeRequestId,
      }, 3000);
    } catch (_) {
      // Best effort — stale temp files are harmless.
    }
  }

  // Read the native host's TELEGRAM UPLOAD journal for one request
  // (2.19.40) — the upload twin of checkNativeDownloadJournal. Pure read:
  // unlike the download check it settles NOTHING itself, so the caller
  // (the stale-run settle path) decides what the outcome means for the run.
  // @returns {{status: 'completed'|'failed'|'running'|'unreachable', journal: Object}}
  async checkNativeUploadJournal(requestId = '') {
    const activeRequestId = String(requestId || '').trim();
    if (!activeRequestId) return { status: 'unreachable', journal: {} };

    try {
      const result = await this.handleNativeHostCommand('read_upload_journal', {
        request_id: activeRequestId,
      }, 3000);

      const journalStatus = String(result?.message || '');
      // "missing" means the host that answered never saw this request — the
      // original host process is still busy uploading and will write the
      // journal when it finishes (same rule as the download journal).
      if (journalStatus === 'missing') return { status: 'running', journal: {} };

      let journal = {};
      try {
        journal = JSON.parse(result?.stdout || '{}');
      } catch (_) {
        journal = {};
      }
      if (journalStatus === 'completed' || journalStatus === 'failed' || journalStatus === 'running') {
        return { status: journalStatus, journal };
      }
      return { status: 'unreachable', journal: {} };
    } catch (error) {
      return { status: 'unreachable', journal: {} };
    }
  }

  async cleanupNativeUploadJournal(requestId = '') {
    const activeRequestId = String(requestId || '').trim();
    if (!activeRequestId) return;
    try {
      await this.handleNativeHostCommand('delete_upload_journal', {
        request_id: activeRequestId,
      }, 3000);
    } catch (_) {
      // Best effort — stale temp files are harmless.
    }
  }

  // The service worker restarts whenever the extension reloads or the browser
  // kills an idle worker, and the native messaging port dies with the old
  // context — no onDisconnect fires and nothing ever settles the record, so
  // the UI would show a download stuck at "running" forever. Recover the real
  // outcome from the host's completion journal instead:
  //   - journal completed/failed -> adopt the result (normal completion flow
  //     including the pending auto-upload, or failure state)
  //   - no journal yet -> the host process is still downloading in the
  //     background; keep the record running and let the UI poll for the
  //     journal until it settles
  //   - host unreachable -> mark interrupted (the host died too)
  async reconcileStaleNativeDownload() {
    try {
      const current = await this.getActiveNativeDownloadRecord();
      if (!current) return;

      const status = String(current.status || '');
      if (status !== 'running' && status !== 'cancelling') return;

      // A fresh service worker never has in-flight ports; if one exists for
      // this request, it's a live download and we must not touch it.
      if (this.activeNativeDownloadPorts.has(current.requestId)) return;

      const journalResult = await this.checkNativeDownloadJournal(current.requestId);
      if (journalResult.status === 'completed' || journalResult.status === 'failed') {
        return;
      }

      if (journalResult.status === 'unreachable') {
        const interruptedMessage =
          'Extension reloaded while the download was in progress and the native host connection was lost. The download may still have finished in the background — check the download folder before retrying.';
        await this.setActiveNativeDownloadRecord({
          ...current,
          status: 'interrupted',
          completedAt: Date.now(),
          updatedAt: Date.now(),
          lastMessage: interruptedMessage,
          logs: [
            this.buildNativeDownloadLogEntry(interruptedMessage, 'warning', 'system'),
            ...(current.logs || []),
          ].slice(0, 300),
        });
        return;
      }

      // Journal missing -> the original host is still busy downloading. Keep
      // the record running and let the UI poll for the journal.
      const recoveredMessage =
        'Extension reloaded while the download was in progress — the native host kept downloading in the background. Progress will settle automatically when it finishes.';
      await this.setActiveNativeDownloadRecord({
        ...current,
        status: 'running',
        recoveredFromReload: true,
        updatedAt: Date.now(),
        lastMessage: recoveredMessage,
        logs: [
          this.buildNativeDownloadLogEntry(recoveredMessage, 'info', 'system'),
          ...(current.logs || []),
        ].slice(0, 300),
      });
    } catch (error) {
      console.debug('Failed to reconcile stale native download:', error);
    }
  }

  formatBytes(bytes) {
    if (!Number.isFinite(bytes) || bytes < 0) {
      return 'unknown size';
    }

    if (bytes === 0) {
      return '0 B';
    }

    const units = ['B', 'KB', 'MB', 'GB', 'TB'];
    const exponent = Math.min(Math.floor(Math.log(bytes) / Math.log(1024)), units.length - 1);
    const value = bytes / (1024 ** exponent);
    return `${value.toFixed(value >= 10 || exponent === 0 ? 0 : 1)} ${units[exponent]}`;
  }

  async appendVideoProviderResultLog(service, result = {}) {
    await this.appendUploadLog(`${service.label}: upload completed for ${result.filename || 'video file'}`, 'success');

    const detailRows = [
      ['API status', result.apiStatus],
      ['API message', result.apiMessage || result.apiResponse],
      ['File ID', result.fileId || result.filecode],
      ['Account ID', result.accountId],
      ['Short URL', result.shortUrl],
      ['Watch URL', result.watchUrl || result.displayUrl || result.url],
      ['Direct URL', result.directUrl || result.url],
    ];

    for (const [label, value] of detailRows) {
      if (value) {
        await this.appendUploadLog(`${service.label} ${label}: ${value}`);
      }
    }
  }

  /**
   * Serve a Telegram document (images + non-mp4 videos) over the platform-local
   * /telegram-media/<fileId> route (same-origin in the SW, mirrored by the web
   * app's Next route). getFile is resolved per request (file_path expires ~1 h);
   * the token URL exists only inside fetchTelegramFile - never stored, never
   * returned, never logged. Range passes through so <video> can seek.
   * Content-Type: the `mt` query param set at upload time wins - the Bot API
   * file endpoint answers text/plain for many documents, which would break playback.
   */
  async handleTelegramMediaRequest(request, fileId, url) {
    const settings = await chrome.storage.sync.get(['telegramBotToken']);
    if (!settings?.telegramBotToken) {
      return new Response(
        'Telegram bot token is not configured - open the extension Settings and save it under API Keys.',
        { status: 500, headers: { 'Content-Type': 'text/plain; charset=utf-8' } }
      );
    }

    const range = request.headers.get('Range');
    let response;
    try {
      response = await Promise.race([
        fetchTelegramFile(settings.telegramBotToken, fileId, { range }),
        new Promise((_, reject) =>
          setTimeout(() => reject(new Error('getFile + file fetch timed out after 60s')), 60000)
        ),
      ]);
    } catch (error) {
      console.error('[Telegram-media] serve failed:', error.message);
      return new Response(`Telegram media fetch failed: ${error.message}`, {
        status: 502,
        headers: { 'Content-Type': 'text/plain; charset=utf-8' },
      });
    }

    const queryMime = String(url.searchParams.get('mt') || '').trim();
    const upstreamType = String(response.headers.get('content-type') || '');
    const contentType =
      queryMime ||
      (upstreamType.includes('/') && !upstreamType.startsWith('text/plain')
        ? upstreamType
        : 'application/octet-stream');

    const headers = new Headers();
    headers.set('Content-Type', contentType);
    headers.set('Cache-Control', 'private, max-age=3600');
    const acceptRanges = response.headers.get('accept-ranges');
    if (acceptRanges) headers.set('Accept-Ranges', acceptRanges);
    const contentLength = response.headers.get('content-length');
    if (contentLength) headers.set('Content-Length', contentLength);
    const contentRange = response.headers.get('content-range');
    if (contentRange) headers.set('Content-Range', contentRange);

    return new Response(response.body, { status: response.status, headers });
  }

  async getMergedVideoHostSettings() {
    const syncSettings = await chrome.storage.sync.get([
      'filemoonApiKey',
      'udropKey1',
      'udropKey2',
      'teraboxCookie',
      'telegramBotToken',
      'telegramChannel',
    ]);
    const merged = { ...syncSettings };

    if (
      merged.filemoonApiKey &&
      merged.udropKey1 &&
      merged.udropKey2 &&
      merged.telegramBotToken &&
      merged.telegramChannel
    ) {
      return merged;
    }

    try {
      const firebaseSettings = await this.storage.getUserSettings();

      if (!merged.filemoonApiKey && firebaseSettings?.filemoonApiKey) {
        merged.filemoonApiKey = firebaseSettings.filemoonApiKey;
      }

      if (!merged.udropKey1 && firebaseSettings?.udropKey1) {
        merged.udropKey1 = firebaseSettings.udropKey1;
      }

      if (!merged.udropKey2 && firebaseSettings?.udropKey2) {
        merged.udropKey2 = firebaseSettings.udropKey2;
      }

      if (!merged.teraboxCookie && firebaseSettings?.teraboxCookie) {
        merged.teraboxCookie = firebaseSettings.teraboxCookie;
      }

      if (!merged.telegramBotToken && firebaseSettings?.telegramBotToken) {
        merged.telegramBotToken = firebaseSettings.telegramBotToken;
      }

      if (!merged.telegramChannel && firebaseSettings?.telegramChannel) {
        merged.telegramChannel = firebaseSettings.telegramChannel;
      }

      if (
        (!syncSettings.filemoonApiKey && merged.filemoonApiKey) ||
        (!syncSettings.udropKey1 && merged.udropKey1) ||
        (!syncSettings.udropKey2 && merged.udropKey2) ||
        (!syncSettings.teraboxCookie && merged.teraboxCookie) ||
        (!syncSettings.telegramBotToken && merged.telegramBotToken) ||
        (!syncSettings.telegramChannel && merged.telegramChannel)
      ) {
        await chrome.storage.sync.set({
          ...(merged.filemoonApiKey ? { filemoonApiKey: merged.filemoonApiKey } : {}),
          ...(merged.udropKey1 ? { udropKey1: merged.udropKey1 } : {}),
          ...(merged.udropKey2 ? { udropKey2: merged.udropKey2 } : {}),
          ...(merged.teraboxCookie ? { teraboxCookie: merged.teraboxCookie } : {}),
          ...(merged.telegramBotToken ? { telegramBotToken: merged.telegramBotToken } : {}),
          ...(merged.telegramChannel ? { telegramChannel: merged.telegramChannel } : {}),
        });
      }
    } catch (error) {
      console.warn('Failed to hydrate video host settings from Firebase:', error);
    }

    return merged;
  }

  async archiveUploadLogRun(status, summary) {
    const run = await getUploadRun();
    await archiveUploadRun({
      ...(run || {}),
      id: run?.id || `upload-run-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`,
      status,
      summary,
      completedAt: Date.now(),
      updatedAt: Date.now(),
    });
  }

  /**
   * Recover a native Telegram upload's result from a completed host
   * journal (2.19.40). The page that owned the upload port is gone, but
   * the Telethon child finished on the host — the journal's RESULT json
   * carries the message id, and the stored vault intent carries the rest
   * of the save inputs. For a vault run with every leg recorded, the save
   * completes here exactly as the live flow would have done it; anything
   * else reports the recovered copy LOUDLY instead of dropping it.
   *
   * This method saves + cleans up but never closes the run — the caller
   * owns the run record (a live run closes via finishUploadRun, an
   * already-terminal run is rewritten directly).
   * @param {Object} run - the run record being reconciled
   * @param {Object} journal - the completed journal entry
   * @returns {Promise<{recovered: boolean, savedItemId: string,
   *   messageId: string, missingLegs: string[], telegramCopy: Object|null}>}
   */
  async recoverNativeUploadResult(run, journal) {
    let result = {};
    try {
      result = JSON.parse(journal?.stdout || '{}');
    } catch (_) {
      result = {};
    }
    const messageId = String(result.messageId || '');
    const channel = String(journal?.channel || '');
    const watchUrl = telegramPostPageUrl(channel, messageId);
    const telegramCopy = messageId
      ? buildVaultBlobCopy('telegram', {
        fileId: `native-${messageId}`,
        messageId,
        watchUrl,
        directUrl: watchUrl,
      })
      : null;

    const empty = { recovered: false, savedItemId: '', messageId, missingLegs: [], telegramCopy };
    if (!telegramCopy) return empty;
    if (run?.kind !== 'vault') return empty;

    let intent = null;
    try {
      intent = await getVaultUploadIntent();
    } catch (error) {
      console.error('[UPLOAD RUN] Could not read the vault upload intent for recovery:', error);
      return empty;
    }
    // Only recover the intent that belongs to THIS run — a newer upload
    // may already have overwritten the single intent slot.
    if (intent && intent.runId && run?.id && intent.runId !== run.id) {
      return { ...empty, missingLegs: ['intent belongs to another run'] };
    }
    const decision = decideVaultUploadRecovery({ intent, telegramCopy });
    if (decision.action !== 'save') {
      return { ...empty, missingLegs: decision.missingLegs };
    }

    const saved = await this.saveVaultedUpload({
      uploadData: decision.uploadData,
      encrypted: decision.encrypted,
      blobSize: decision.blobSize,
    });
    await this.notifyVaultMembershipChanged();
    await clearVaultUploadIntent().catch(() => {});
    await this.cleanupNativeUploadJournal(run.nativeUploadRequestId);
    return {
      recovered: true,
      savedItemId: String(saved?.id || ''),
      messageId,
      missingLegs: [],
      telegramCopy,
    };
  }

  /**
   * Settle a dead run whose Telegram leg went through the native host,
   * consulting the host journal FIRST (2.19.40). Returns the settled run
   * when the journal decided the outcome, or null when the journal said
   * nothing useful (still running / host unreachable) and the caller must
   * run the normal interrupted settle.
   */
  async settleInterruptedUploadViaJournal(run, reason) {
    const requestId = String(run?.nativeUploadRequestId || '').trim();
    if (!requestId) return null;
    let checked;
    try {
      checked = await this.checkNativeUploadJournal(requestId);
    } catch (error) {
      console.error('[UPLOAD RUN] Native upload journal check failed:', error);
      return null;
    }

    if (checked.status === 'failed') {
      const journalError = checked.journal?.message || 'Native Telegram upload failed on the host.';
      const summary = `${reason} The Telegram copy failed on the native host: ${journalError}`;
      await this.updateStatusWithLog(`❌ ${summary}`, 'error');
      await this.cleanupNativeUploadJournal(requestId);
      return finishUploadRun(UPLOAD_RUN_STATUS.ERROR, summary, {
        savedItemId: run.savedItemId || '',
      });
    }

    if (checked.status !== 'completed') return null;

    let recovered;
    try {
      recovered = await this.recoverNativeUploadResult(run, checked.journal);
    } catch (error) {
      let journalMessageId = 'unknown';
      try {
        journalMessageId = String(JSON.parse(checked.journal?.stdout || '{}').messageId || 'unknown');
      } catch (_) {}
      console.error('[UPLOAD RUN] Native upload journal recovery failed:', error);
      await this.updateStatusWithLog(
        `⚠️ The Telegram copy finished on the host (message ${journalMessageId}) but the vault item could not be saved from the recovery: ${error.message || String(error)}`,
        'error'
      );
      return null;
    }

    if (recovered.recovered) {
      const summary = `Upload recovered after the page died — the Telegram copy finished on the host (message ${recovered.messageId}) and the vault item was saved (id ${recovered.savedItemId}). The live event stream never delivered the result.`;
      await this.updateStatusWithLog(`✅ ${summary}`, 'success');
      return finishUploadRun(UPLOAD_RUN_STATUS.SUCCESS, summary, {
        savedItemId: recovered.savedItemId,
      });
    }

    // The Telegram copy finished on the host but the save cannot complete
    // (no intent, or legs missing): settle interrupted, but name the
    // recovered copy in the sentence — "nothing was saved" would be a lie
    // about the host side, and the message id is what a manual recovery
    // needs. The intent is dropped: it cannot complete, and the next
    // upload overwrites the slot anyway.
    await clearVaultUploadIntent().catch(() => {});
    await this.cleanupNativeUploadJournal(requestId);
    const missing = recovered.missingLegs.length > 0
      ? ` Missing legs: ${recovered.missingLegs.join(', ')}.`
      : '';
    const recoveryTail = run?.kind === 'vault'
      ? `but the vault item could not be saved from the recovery.${missing} The copy is on the channel; re-upload to complete the vault item.`
      : `but the item could not be finalized from the recovery.${missing} The copy is on the channel (message ${recovered.messageId || 'unknown'}); the resolve page can match it to the pending item.`;
    const reportSummary = `${reason} The Telegram copy DID finish on the host (message ${recovered.messageId || 'unknown'}) ${recoveryTail}`;
    await this.updateStatusWithLog(`⚠️ ${reportSummary}`, 'warning');
    return settleInterruptedUploadRun(reportSummary, {
      interruptedReason: reason,
      interruptedAt: Date.now(),
      savedItemId: run.savedItemId || '',
      recoveredTelegramMessageId: recovered.messageId || '',
    });
  }

  /**
   * Settle an upload run whose owner died, and say what was lost.
   *
   * The upload used to be two flags in storage with no owner and no record of
   * what was in flight. When the browser (or the tab, or this worker) died
   * mid-transfer the transport never settled, the `finally` that cleared
   * `uploadActive` never ran, and the UI came back from a restart showing
   * "Uploading..." with a frozen log forever. This is the path that closes
   * that corpse down honestly instead of leaving it spinning.
   *
   * @param {Object} run - the run record being settled
   * @param {string} reason - human readable explanation of what happened
   * @returns {Promise<Object|null>} the settled run
   */
  async settleInterruptedUpload(run, reason) {
    if (!run || isTerminalUploadStatus(run.status)) {
      return run || null;
    }

    // A run whose Telegram leg went through the native host may have
    // FINISHED on the host after the page died — check the journal before
    // calling it interrupted (2.19.40). A journal failure never blocks
    // the settle: null means "the journal said nothing", and the normal
    // path below runs.
    const journalSettled = await this.settleInterruptedUploadViaJournal(run, reason);
    if (journalSettled) {
      return journalSettled;
    }

    // The sentence has to be TRUE. A run whose item was already finalised
    // must not claim that nothing was saved - that is what made a finished
    // upload look like a corpse and sent the user back for a file they
    // already had.
    const savedOutcome = describeSavedOutcome(run);
    const summary = `${reason} ${savedOutcome}`;
    await this.updateStatusWithLog(`⚠️ ${summary}`, 'warning');

    const settled = await settleInterruptedUploadRun(summary, {
      interruptedReason: reason,
      interruptedAt: Date.now(),
      savedItemId: run.savedItemId || '',
    });

    await this.notifyUploadInterrupted(settled);

    return settled;
  }

  /**
   * Reconcile a run that was still marked running when its context died.
   *
   * Three independent signals, because no single one covers every death:
   *   - the browser session id changed -> the browser restarted under the run
   *   - the owner port is gone while the worker is alive -> the page died
   *   - the heartbeat stopped -> the request hung (settled as interrupted)
   *
   * @param {string} [reason] - override for the interruption reason
   * @returns {Promise<Object|null>} the run after reconciliation
   */
  async reconcileStaleUploadRuns(reason = '') {
    let run;
    try {
      run = await getUploadRun();
    } catch (error) {
      console.error('Failed to read the upload run record:', error);
      return null;
    }

    if (!run) {
      return null;
    }

    // A run that is ALREADY terminal can still carry a summary that
    // contradicts its own evidence: the old settle path wrote "Nothing was
    // saved for this upload." even for an upload whose item was in the
    // database with its host links. Nothing would ever rewrite it - the run
    // is closed - so the correction happens here.
    if (isTerminalUploadStatus(run.status)) {
      // Late journal completion (2.19.40): the run was already settled as
      // interrupted while the host was still uploading — the host may have
      // finished since. Re-check once per reconcile; a completed journal
      // upgrades the run to a recovered success (or names the recovered
      // copy in the summary) instead of leaving the lie ("nothing was
      // saved") in place. finishUploadRun refuses terminal runs, so the
      // rewrite is direct, mirroring repairInterruptedUploadSummary.
      if (run.status === UPLOAD_RUN_STATUS.INTERRUPTED && run.nativeUploadRequestId && !run.savedItemId) {
        try {
          const checked = await this.checkNativeUploadJournal(run.nativeUploadRequestId);
          if (checked.status === 'completed') {
            const recovered = await this.recoverNativeUploadResult(run, checked.journal);
            if (recovered.recovered) {
              const summary = `Upload recovered after the page died — the Telegram copy finished on the host (message ${recovered.messageId}) and the vault item was saved (id ${recovered.savedItemId}). The live event stream never delivered the result.`;
              const next = {
                ...run,
                status: UPLOAD_RUN_STATUS.SUCCESS,
                summary,
                savedItemId: recovered.savedItemId,
                completedAt: Date.now(),
                updatedAt: Date.now(),
              };
              await chrome.storage.local.set({ [UPLOAD_RUN_KEY]: next });
              await archiveUploadRun(next);
              await this.updateStatusWithLog(`✅ ${summary}`, 'success');
              return next;
            }
            if (recovered.messageId && !String(run.summary || '').includes(recovered.messageId)) {
              const missing = recovered.missingLegs.length > 0
                ? ` Missing legs: ${recovered.missingLegs.join(', ')}.`
                : '';
              const recoveryTail = run.kind === 'vault'
                ? `but the vault item could not be saved from the recovery.${missing} The copy is on the channel; re-upload to complete the vault item.`
                : `but the item could not be finalized from the recovery.${missing} The copy is on the channel; the resolve page can match it to the pending item.`;
              const summary = `${run.summary || ''} The Telegram copy DID finish on the host (message ${recovered.messageId}) ${recoveryTail}`;
              const next = { ...run, summary, updatedAt: Date.now() };
              await chrome.storage.local.set({ [UPLOAD_RUN_KEY]: next });
              await archiveUploadRun(next);
              await this.updateStatusWithLog(`⚠️ Upload message corrected: ${summary}`, 'warning');
              await clearVaultUploadIntent().catch(() => {});
              await this.cleanupNativeUploadJournal(run.nativeUploadRequestId);
              return next;
            }
          }
        } catch (error) {
          console.error('[UPLOAD RUN] Late native upload journal recovery failed:', error);
        }
      }
      return this.repairInterruptedUploadSummary(run);
    }

    const sessionId = await ensureBrowserSessionId();

    // The browser restarted while this run was live: nothing that was
    // running in the old browser process can still be running.
    if (run.sessionId && run.sessionId !== sessionId) {
      return this.settleInterruptedUpload(
        run,
        reason || `The browser was closed while ${describeUploadRun(run)} was still running${describeUploadProgress(run)}.`
      );
    }

    // The owning page disconnected while this worker stayed alive. That case
    // is handled by handleUploadOwnerPort's onDisconnect, which fires the
    // moment the port drops - it is NOT re-derived here, because this worker
    // may have just been evicted and woken up with an empty port map while
    // the page is still uploading.
    if (isUploadRunStalled(run)) {
      return this.settleInterruptedUpload(
        run,
        reason || `No progress for more than ${Math.round(UPLOAD_STALL_WINDOW_MS / 1000)}s during ${describeUploadRun(run)}${describeUploadProgress(run)}.`
      );
    }

    return run;
  }

  /**
   * Correct an interrupted run whose stored summary contradicts its evidence.
   *
   * The old settle path wrote "Nothing was saved for this upload." for every
   * interrupted run - including the ones whose item was already in the
   * gallery with its host links. The run is terminal, so nothing ever
   * rewrote the sentence and the gallery kept showing a lie (and offered a
   * Resume for a file that was already saved).
   *
   * The truth comes from the run itself: its saved item id, or the gallery
   * row the run's file name and size point at.
   * @param {Object} run - the terminal run record
   * @returns {Promise<Object>} the corrected run
   */
  async repairInterruptedUploadSummary(run) {
    if (!run || !needsSavedOutcomeRepair(run)) {
      return run || null;
    }

    let savedItemId = String(run.savedItemId || '');
    if (!savedItemId) {
      try {
        const saved = await this.storage.findVideoItemForRun({
          fileName: run.fileName || '',
          fileSize: Number(run.bytesTotal) || 0,
          sourcePageUrl: run.sourcePageUrl || '',
        });
        savedItemId = String(saved?.id || '');
      } catch (error) {
        // The lookup failed - say so loudly, but still correct the sentence
        // with what the run itself knows.
        console.error('[UPLOAD RUN] Could not look up the saved item for the interrupted run:', error);
        await this.updateStatusWithLog(
          `⚠️ Could not check whether the interrupted upload was saved: ${error.message || String(error)}`,
          'error'
        );
      }
    }

    const repaired = repairSavedOutcomeSummary(run, savedItemId);
    if (repaired.summary === run.summary) {
      return run;
    }

    const next = {
      ...repaired,
      updatedAt: Date.now(),
    };
    await chrome.storage.local.set({ [UPLOAD_RUN_KEY]: next });
    await archiveUploadRun(next);
    await this.updateStatusWithLog(`ℹ️ Upload message corrected: ${next.summary}`, 'info');
    return next;
  }

  /**
   * Clear the "pending upload" flag from rows that were finalised anyway.
   *
   * The flag marks a row that was reserved BEFORE the bytes left the browser,
   * so the resolve page can offer to recover an orphaned host file. The
   * finalisation write was supposed to clear it, but the row stores its extra
   * keys twice and the stale mirror survived - so finished items kept
   * claiming "pending".
   *
   * That is not cosmetic: the resolve page matches an orphaned host file to a
   * pending row BY NAME, so a finished item that still says "pending" makes
   * the page offer to "recover" a file that is already linked - which is how
   * one video ended up on TeraBox twice.
   *
   * Only rows that carry video host links are touched: those were finalised
   * (the host links are written in the same write that clears the flag). A
   * row that is still really pending keeps its flag - that recovery path
   * keeps working.
   * @returns {Promise<Array>} the repaired rows
   */
  async repairStalePendingUploadFlags({ force = false } = {}) {
    try {
      const guard = await chrome.storage.local.get('pendingUploadFlagRepairAt');
      const last = Number(guard?.pendingUploadFlagRepairAt) || 0;
      if (!force && Date.now() - last < 24 * 60 * 60 * 1000) {
        return [];
      }
      const rows = await this.storage.clearStalePendingUploadFlagsNeon();
      await chrome.storage.local.set({ pendingUploadFlagRepairAt: Date.now() });
      if (Array.isArray(rows) && rows.length > 0) {
        await this.updateStatusWithLog(
          `ℹ️ Cleared the stale "pending upload" flag on ${rows.length} finished item(s). ` +
          'The resolve page no longer offers to re-upload a file that is already saved.',
          'info'
        );
      }
      return rows;
    } catch (error) {
      console.error('[PENDING UPLOAD REPAIR] failed:', error);
      await this.updateStatusWithLog(
        `⚠️ Could not clear the stale "pending upload" flags: ${error.message || String(error)}`,
        'error'
      );
      return [];
    }
  }

  /**
   * Run both startup repairs on demand.
   *
   * The repairs normally run when the worker starts up. They are also
   * reachable from the page, so a user can re-run them after changing
   * something (and so the outcome can be checked without restarting the
   * browser).
   * @param {Object} [options] - { force } skips the once-a-day guard
   * @returns {Promise<Object>} what was repaired
   */
  async repairUploadState(options = {}) {
    const run = await this.reconcileStaleUploadRuns();
    const repaired = await this.repairStalePendingUploadFlags({ force: Boolean(options.force) });
    return { run, repaired };
  }

  /**
   * Tell the user that an upload died. A stuck upload that the user has to
   * discover on their own is the exact failure this feature exists for.
   * @param {Object} run
   */
  async notifyUploadInterrupted(run) {
    if (!run || !chrome.notifications?.create) {
      return;
    }
    try {
      await chrome.notifications.create(UPLOAD_INTERRUPTED_NOTIFICATION_ID, {
        type: 'basic',
        iconUrl: 'icons/1.png',
        title: 'ImgVault - upload interrupted',
        message: `${describeUploadRun(run)}${describeUploadProgress(run)}. ${describeSavedOutcome(run)}`,
        priority: 2,
      });
    } catch (error) {
      console.debug('Failed to show the upload-interrupted notification:', error);
    }
  }

  /**
   * Track a page that owns a running upload. The page holds this port open
   * for the lifetime of the transfer; when it drops, the owner is gone.
   * @param {chrome.runtime.Port} port
   */
  handleUploadOwnerPort(port) {
    let ownedRunId = '';

    const onMessage = (message) => {
      if (message?.type === 'uploadOwnerClaim' && message.runId) {
        ownedRunId = String(message.runId);
        this.uploadOwnerPorts.set(ownedRunId, port);
      }
    };

    port.onMessage.addListener(onMessage);

    port.onDisconnect.addListener(() => {
      port.onMessage.removeListener(onMessage);
      if (!ownedRunId) {
        return;
      }
      this.uploadOwnerPorts.delete(ownedRunId);

      // The page closed mid-transfer. Settle the run so the UI stops
      // claiming an upload that cannot possibly be running any more.
      (async () => {
        try {
          const run = await getUploadRun();
          if (!run || run.id !== ownedRunId || isTerminalUploadStatus(run.status)) {
            return;
          }
          await this.settleInterruptedUpload(
            run,
            `The gallery tab was closed while ${describeUploadRun(run)} was still running${describeUploadProgress(run)}.`
          );
        } catch (error) {
          console.error('Failed to settle the upload after the owner disconnected:', error);
        }
      })();
    });
  }

  async isExtensionUiFocused() {
    try {
      const extensionOrigin = chrome.runtime.getURL('');
      const [activeTab] = await chrome.tabs.query({ active: true, lastFocusedWindow: true });
      if (!activeTab?.url?.startsWith(extensionOrigin)) {
        return false;
      }

      const win = await chrome.windows.get(activeTab.windowId);
      return Boolean(win?.focused);
    } catch (error) {
      return false;
    }
  }

  async notifyTabNotFocused() {
    if (!chrome.notifications?.create) return;
    try {
      await chrome.notifications.create(TAB_NOT_FOCUSED_NOTIFICATION_ID, {
        type: 'basic',
        iconUrl: 'icons/1.png',
        title: 'ImgVault',
        message: 'Tab not in focus. Auto-upload is paused and will resume when you focus the extension.',
        priority: 2,
        requireInteraction: true,
      });
    } catch (error) {
      console.debug('Failed to show tab-not-focused notification:', error);
    }
  }

  async notifyVaultMembershipChanged() {
    await chrome.storage.session.set({
      imgvaultVaultMembershipChangedAt: new Date().toISOString(),
    });
  }

  async notifyTabFocusedResuming() {
    if (!chrome.notifications?.create) return;
    try {
      await chrome.notifications.clear(TAB_NOT_FOCUSED_NOTIFICATION_ID);
      await chrome.notifications.create(TAB_FOCUSED_NOTIFICATION_ID, {
        type: 'basic',
        iconUrl: 'icons/1.png',
        title: 'ImgVault',
        message: 'Tab focused. Resuming auto-upload handoff.',
        priority: 1,
      });
    } catch (error) {
      console.debug('Failed to show tab-focused notification:', error);
    }
  }

  async resumePendingAutoUploadOnFocus() {
    try {
      const { pendingAutoUpload } = await chrome.storage.local.get('pendingAutoUpload');
      if (!pendingAutoUpload?.autoOpenUpload || !pendingAutoUpload?.pausedUntilFocus) {
        return;
      }

      const focused = await this.isExtensionUiFocused();
      if (!focused) {
        return;
      }

      const current = (await chrome.storage.local.get('pendingAutoUpload'))?.pendingAutoUpload;
      if (!current?.autoOpenUpload || !current?.pausedUntilFocus) {
        return;
      }

      const nextPending = {
        ...current,
        pausedUntilFocus: false,
        resumedAt: Date.now(),
      };
      await chrome.storage.local.set({ pendingAutoUpload: nextPending });
      await this.notifyTabFocusedResuming();
    } catch (error) {
      console.debug('Failed to resume pending auto upload on focus:', error);
    }
  }

  async cancelActiveUpload() {
    if (!this.activeUploadController) {
      await chrome.storage.local.set({ uploadActive: false, uploadStatus: '' });
      await finishUploadRun(UPLOAD_RUN_STATUS.CANCELLED, 'Upload cancelled before it finished.');
      return { cancelled: false };
    }

    this.activeUploadController.abort();
    this.activeUploadController = null;
    await this.updateStatusWithLog('Upload cancelled.', 'warning');
    await chrome.storage.local.set({ uploadActive: false, uploadStatus: '' });
    await finishUploadRun(UPLOAD_RUN_STATUS.CANCELLED, 'Upload cancelled before it finished.');
    return { cancelled: true };
  }

  /**
   * Encrypted vaulted upload: fetch blob, encrypt, upload flat opaque blob to
   * udrop, save the item with encrypted metadata + encrypted blob URL and
   * isVaulted set. No plaintext metadata or provider URLs are stored.
   * @param {Object} data
   * @param {'image'|'video'} kind
   * @returns {Promise<Object>} saved item
   */
  async handleVaultedUpload(data, kind) {
    const uploadController = new AbortController();
    this.activeUploadController = uploadController;

    await startUploadRun({
      kind: 'vault',
      owner: UPLOAD_OWNER.WORKER,
      hosts: normalizeVaultBlobHostKeys(data.vaultHosts || data.vaultHost || []).map((key) => key),
      fileName: this.extractFileName(data) || '',
      bytesTotal: data.fileBlob instanceof Blob ? data.fileBlob.size : 0,
      source: data.fileBlob instanceof Blob ? 'local-file' : 'url',
      sourcePageUrl: data.pageUrl || '',
    });
    this.startUploadHeartbeat();

    try {
      await chrome.storage.local.set({ uploadStatusLogs: [] });

      await this.ensureVaultMasterKey();
      if (!this.vaultMasterKey) {
        throw new Error('Secret Vault is locked. Unlock it before saving encrypted items.');
      }

      await this.updateStatusWithLog('🔒 Fetching media for Secret Vault...');

      const source = data.fileBlob instanceof Blob ? data.fileBlob : data.imageUrl;
      const blob = await this.fetchImage(source, uploadController.signal, data.pageUrl);
      if (!(blob instanceof Blob) || blob.size <= 0) {
        // Keep http(s) URLs whole in the error: a truncated signed CDN URL
        // (fbcdn puts the signature in the query) reads like a real URL but
        // fetches 403 — the 2.19.19 trap, fixed on the gallery side but left
        // here. data: URLs are shortened, they are unreadable anyway.
        const describeSource = (value) => (typeof value !== 'string'
          ? 'the supplied file'
          : value.startsWith('data:')
            ? `${value.slice(0, 60)}… (${value.length} chars)`
            : value);
        throw new Error(
          `Secret Vault got no bytes to encrypt from ${describeSource(source)}. `
          + 'Pick the file again, or download it and upload it locally.'
        );
      }

      const fileName = this.extractFileName(data) || (kind === 'video' ? 'video.mp4' : 'image.jpg');
      const creationDate = data.fileLastModified ? new Date(data.fileLastModified).toISOString() : null;

      const metadata = {
        kind,
        isVideo: kind === 'video',
        pageTitle: data.pageTitle || '',
        description: data.description || '',
        tags: Array.isArray(data.tags) ? data.tags : [],
        fileName,
        fileType: data.fileMimeType || data.fileType || blob.type || '',
        sourceImageUrl: data.originalSourceUrl || '',
        sourcePageUrl: data.pageUrl || '',
        creationDate,
        width: Number.isFinite(data.width) ? data.width : null,
        height: Number.isFinite(data.height) ? data.height : null,
        duration: kind === 'video' && Number.isFinite(data.duration) ? data.duration : null,
      };

      const storedHost = await chrome.storage.local.get(['selectedVaultHostKeys', 'selectedVaultHost']);
      const vaultHostKeys = normalizeVaultBlobHostKeys(storedHost?.selectedVaultHostKeys ?? data.vaultHosts ?? data.vaultHost ?? storedHost?.selectedVaultHost);
      const vaultHostLabel = vaultHostKeys.join(', ');

      const encrypted = await this.encryptAndUploadVaultedBlob(blob, metadata, (progress) => {
        if (progress.stage === 'encrypt') {
          this.updateStatusWithLog(`🔒 Encrypting ${this.formatBytes(blob.size)}... ${progress.percent}%`)
            .catch(() => {});
        } else if (progress.stage === 'upload') {
          this.updateStatusWithLog(`🔒 Uploading encrypted blob to ${vaultHostLabel} (${this.formatBytes(blob.size)})...`)
            .catch(() => {});
        } else if (progress.stage === 'saving') {
          this.updateStatusWithLog('🔒 Saving encrypted item...')
            .catch(() => {});
        }
      }, vaultHostKeys);

      const mediaMetadata = {
        kind,
        isVideo: kind === 'video',
        pageTitle: '',   // kept blank in plaintext; lives in encryptedMetadata
        description: '',
        tags: [],
        collectionId: data.collectionId || null,
        fileName: encrypted.encryptedFileName,
        fileSize: blob.size,
        fileType: 'application/octet-stream',
        fileTypeSource: 'Encrypted vault item',
        creationDate,
        creationDateSource: data.fileLastModified ? 'OS lastModified' : 'Current timestamp',
        internalAddedTimestamp: new Date().toISOString(),
        isVaulted: true,
        wasVaulted: false,
        vaultMode: 'hidden',
        vaultedAt: new Date().toISOString(),
        ...encrypted,
      };

      const sanitized = sanitizeForNeon(mediaMetadata);
      const savedId = await this.storage.saveImage(sanitized);
      await this.updateStatusWithLog('🔒 Encrypted item saved to Secret Vault.', 'success');
      // Nothing of this blob was cached before, but stay consistent: a saved id
      // must never carry a stale artifact from a previous blob.
      this._invalidateVaultBlobCaches(savedId);

      await finishUploadRun(UPLOAD_RUN_STATUS.SUCCESS, 'Encrypted vault upload completed.');

      return { id: savedId, ...mediaMetadata };
    } catch (error) {
      console.error('Vaulted upload error:', error);
      await finishUploadRun(UPLOAD_RUN_STATUS.ERROR, error.message || 'Encrypted vault upload failed.');
      throw error;
    } finally {
      this.stopUploadHeartbeat();
      this.activeUploadController = null;
    }
  }

  /**
   * Save a vaulted item that was encrypted and uploaded in the page (where
   * XHR progress is available). Called by the gallery page after the udrop
   * upload completes.
   * @param {Object} data - { uploadData, encrypted: {encryptedBlobUrl, ...}, udropResult, blobSize }
   */
  async saveVaultedUpload(data) {
    const { uploadData, encrypted, blobSize } = data;
    // songs are their own kind - they ride the video hosts but are not videos
    const isAudio = Boolean(uploadData.isAudio || uploadData.kind === 'audio');
    const kind = isAudio ? 'audio' : (uploadData.isVideo || uploadData.kind === 'video') ? 'video' : 'image';
    const creationDate = uploadData.fileLastModified ? new Date(uploadData.fileLastModified).toISOString() : null;

    const mediaMetadata = {
      kind,
      isVideo: kind === 'video',
      ...(isAudio ? { isAudio: true } : {}),
      pageTitle: '',
      description: '',
      tags: [],
      collectionId: uploadData.collectionId || null,
      fileName: encrypted.encryptedFileName,
      fileSize: blobSize || uploadData.fileSize || null,
      fileType: 'application/octet-stream',
      fileTypeSource: 'Encrypted vault item',
      creationDate,
      creationDateSource: uploadData.fileLastModified ? 'OS lastModified' : 'Current timestamp',
      internalAddedTimestamp: new Date().toISOString(),
      isVaulted: true,
      wasVaulted: false,
      vaultMode: 'hidden',
      vaultedAt: new Date().toISOString(),
      ...encrypted,
    };

    const sanitized = sanitizeForNeon(mediaMetadata);
    const savedId = await this.storage.saveImage(sanitized);
    return { id: savedId, ...mediaMetadata };
  }

  /**
   * Handle image upload
   * @param {ImageData} data - Image data to upload
   * @returns {Promise<Object>} Upload result
   */
  async handleImageUpload(data) {
    // Check if it's a video upload - songs ride the video hosts too
    if (data.isVideo || data.isAudio) {
      return this.handleVideoUpload(data);
    }

    // Encrypted vaulted upload path: skip pixvid/imgbb, store flat encrypted blob.
    if (data.isVaulted) {
      return this.handleVaultedUpload(data, 'image');
    }

    const uploadController = new AbortController();
    this.activeUploadController = uploadController;

    try {
      await chrome.storage.local.set({ uploadStatusLogs: [] });
      // Get API keys from storage
      const settings = await chrome.storage.sync.get(IMAGE_UPLOAD_SERVICES.flatMap((service) => service.apiKeyFields || []));
      const configuredImageServices = getConfiguredImageUploadServices(settings);
      const missingRequiredImageServices = getMissingRequiredImageUploadServices(settings);

      // Record what is running so a crash can be reported honestly instead of
      // leaving the UI stuck on "Uploading..." with no idea what was lost.
      await startUploadRun({
        kind: 'image',
        owner: UPLOAD_OWNER.WORKER,
        hosts: configuredImageServices.map((service) => service.label),
        fileName: data.fileName || '',
        bytesTotal: data.fileBlob instanceof Blob ? data.fileBlob.size : 0,
        source: data.fileBlob instanceof Blob ? 'local-file' : 'url',
        sourcePageUrl: data.pageUrl || '',
      });
      this.startUploadHeartbeat();

      await this.updateStatusWithLog('📥 Fetching image...');
      
      // Fetch the image
      const imageSource = data.fileBlob instanceof Blob ? data.fileBlob : data.imageUrl;
      const imageBlob = await this.fetchImage(imageSource, uploadController.signal, data.pageUrl);
      
      await this.updateStatusWithLog('🔍 Extracting image metadata...');
      
      // Extract comprehensive metadata
      const metadata = await this.duplicateDetector.extractMetadata(
        imageBlob, 
        data.imageUrl, 
        data.pageUrl
      );
      
      // Compute file type (prefer File object from data, verify against EXIF if present)
      const exifFileType = metadata.exifMetadata?.MIMEType || metadata.exifMetadata?.FileType;
      let fileType = data.fileMimeType || imageBlob.type;
      let fileTypeSource = '';
      const isSvgImage =
        metadata.exifMetadata?.FileType === 'SVG' ||
        /image\/svg\+xml|svg/i.test(String(fileType || imageBlob.type || ''));

      if (isSvgImage) {
        await this.updateStatusWithLog(
          '⚠️ SVG upload blocked to preserve the original file.',
          'warning'
        );
        throw new Error('SVG uploads need raw-file storage. Pixvid does not list SVG as supported, and ImgBB rasterizes SVG to JPG, which breaks animation.');
      }

      if (missingRequiredImageServices.length > 0) {
        const missingNames = joinNames(missingRequiredImageServices.map((service) => service.label));
        throw new Error(
          `${missingNames} API key${missingRequiredImageServices.length > 1 ? 's are' : ' is'} not configured. Please set ${missingRequiredImageServices.length > 1 ? 'them' : 'it'} in the extension settings.`
        );
      }
      
      if (!data.fileMimeType && !exifFileType) {
        // No File object, no EXIF - use blob type (web image)
        fileTypeSource = 'Blob type (web image)';
      } else if (!data.fileMimeType && exifFileType) {
        // No File object but EXIF available - use EXIF (web image with metadata)
        fileType = exifFileType;
        fileTypeSource = 'EXIF (web image)';
      } else if (data.fileMimeType && !exifFileType) {
        // File object but no EXIF
        fileTypeSource = 'File object';
      } else {
        // Both File object and EXIF available
        if (exifFileType !== fileType) {
          console.warn(`⚠️ File type mismatch! File: ${fileType}, EXIF: ${exifFileType}`);
          fileTypeSource = `File object (verified with EXIF: ${exifFileType})`;
        } else {
          fileTypeSource = 'File object (verified with EXIF ✓)';
        }
      }
      
      // Compute creation date (prefer EXIF, fallback to OS lastModified)
      const exifDate = metadata.exifMetadata?.DateTimeOriginal || 
                       metadata.exifMetadata?.DateTime || 
                       metadata.exifMetadata?.CreateDate;
      let creationDate = null;
      let creationDateSource = '';
      
      if (exifDate) {
        creationDate = new Date(exifDate).toISOString();
        creationDateSource = 'EXIF (DateTimeOriginal)';
      } else if (data.fileLastModified) {
        creationDate = new Date(data.fileLastModified).toISOString();
        creationDateSource = 'OS lastModified (fallback)';
      } else {
        // No EXIF date, no file date - use current timestamp
        creationDate = new Date().toISOString();
        creationDateSource = 'Current timestamp (no metadata available)';
      }
      
      // console.log('Extracted metadata:', {
      //   sha256: metadata.sha256.substring(0, 16) + '...',
      //   pHash: metadata.pHash.substring(0, 32) + '...',
      //   width: metadata.width,
      //   height: metadata.height,
      //   size: metadata.size,
      //   fileType,
      //   fileTypeSource,
      //   creationDate,
      //   creationDateSource
      // });
      
      // Check for duplicates unless user wants to ignore
      if (!data.ignoreDuplicate) {
        await this.updateStatusWithLog('🔎 Checking for duplicates...');
        
        const existingImages = await this.storage.getAllImagesForDuplicateCheck();
        
        // console.log(`Checking against ${existingImages.length} existing images`);
        
        const duplicateCheck = await this.duplicateDetector.checkDuplicates(
          metadata, 
          existingImages,
          (progressMsg) => this.updateStatus(`🔎 ${progressMsg}`)
        );
        
        if (duplicateCheck.isDuplicate) {
          const error = this.buildDuplicateError(duplicateCheck);
          this.updateStatus('');
          throw error;
        }
      } else {
        // console.log('⚠️ Duplicate check SKIPPED - User chose to ignore duplicates');
        await this.updateStatusWithLog('⚠️ Skipping duplicate check...', 'warning');
      }
      
      if (configuredImageServices.length === 0) {
        throw new Error('No image hosting service configured. Please set at least one image host in the extension settings.');
      }

      const selectedImageServices = filterUploadServicesByKeys(configuredImageServices, data.selectedHostKeys);

      if (selectedImageServices.length === 0) {
        throw new Error('Select at least one configured image host.');
      }

      await this.updateStatusWithLog(`☁️ Uploading to ${joinNames(selectedImageServices.map((service) => service.label))}...`);

      const uploadResults = await Promise.all(
        selectedImageServices.map((service) => {
          const uploader = this[service.uploaderKey];

          if (!uploader) {
            return Promise.resolve({
              type: service.key,
              error: `${service.label} uploader is unavailable`,
            });
          }

          return service
            .upload({
              uploader,
              blob: imageBlob,
              settings,
              data,
              signal: uploadController.signal,
            })
            .then((result) => ({ type: service.key, ...result }))
            .catch((error) => ({ type: service.key, error: error.message || String(error) }));
        })
      );

      const uploadResultsByType = new Map(uploadResults.map((result) => [result.type, result]));
      const pixvidResult = uploadResultsByType.get('pixvid');
      const imgbbResult = uploadResultsByType.get('imgbb');

      const successfulImageResults = uploadResults.filter((result) => result && !result.error && result.url);
      const failedImageResults = uploadResults.filter((result) => result?.error);

      if (successfulImageResults.length === 0) {
        throw new Error(
          failedImageResults.length > 0
            ? `Image upload failed on all selected hosts. ${failedImageResults.map((result) => `${result.type}: ${result.error}`).join(' | ')}`
            : 'Image upload failed on all selected hosts.'
        );
      }

      if (failedImageResults.length > 0) {
        console.warn('Some image uploads failed:', failedImageResults);
        await this.updateStatusWithLog(
          `⚠️ Partial upload success. ${failedImageResults.map((result) => `${result.type}: ${result.error}`).join(' | ')} Saving...`,
          'warning'
        );
      } else if (successfulImageResults.length > 1) {
        await this.updateStatusWithLog('✅ All image uploads successful! Saving...', 'success');
      } else {
        await this.updateStatusWithLog('✅ Image upload successful! Saving...', 'success');
      }
      
      await this.updateStatusWithLog('💾 Saving to Firebase...');
      
      // Extract filename if not provided
      const fileName = this.extractFileName(data);
      
      // Clean sourceImageUrl - don't save base64 data URLs to Firebase
      let cleanSourceImageUrl = data.originalSourceUrl || data.imageUrl;
      
      // If it's a data URL (base64), it was uploaded via context menu - no real source URL
      if (cleanSourceImageUrl && cleanSourceImageUrl.startsWith('data:')) {
        // console.log('⚠️ [SAVE] Source is base64 data URL (context menu upload), setting source URL to empty');
        cleanSourceImageUrl = '';
      }
      
      // Save metadata to Firebase/Neon with generic imageHosts plus legacy URL fields for compatibility.
      let imageMetadata = {
        sourceImageUrl: cleanSourceImageUrl,
        sourcePageUrl: data.pageUrl,
        pageTitle: data.pageTitle,
        fileName,
        fileSize: imageBlob.size, // Always include file size from blob
        width: metadata.width, // Image width
        height: metadata.height, // Image height
        sha256: metadata.sha256,
        pHash: metadata.pHash,
        aHash: metadata.aHash,
        dHash: metadata.dHash,
        fileType, // File type from File object or EXIF
        fileTypeSource, // Source of file type (for debugging)
        creationDate, // Creation date from EXIF or file metadata
        creationDateSource, // Source of creation date (for debugging)
        tags: data.tags || [],
        description: data.description || '',
        exifMetadata: metadata.exifMetadata || null,
        collectionId: data.collectionId || null
      };

      for (const result of uploadResults) {
        if (!result || result.error) continue;
        imageMetadata = mergeImageProviderResult(imageMetadata, result.type, result);
      }
      
      // Sanitize data for Neon database compatibility
      const sanitizedMetadata = sanitizeForNeon(imageMetadata);

      const savedId = await this.storage.saveImage(sanitizedMetadata);
      
      await this.updateStatusWithLog('✅ Image saved successfully!');

      await finishUploadRun(UPLOAD_RUN_STATUS.SUCCESS, 'Image upload completed successfully.');

      return {
        id: savedId,
        pixvidUrl: pixvidResult?.url || null,
        imgbbUrl: imgbbResult && !imgbbResult.error ? imgbbResult.url : null,
        ...imageMetadata
      };
    } catch (error) {
      console.error('Upload error:', error);
      await finishUploadRun(UPLOAD_RUN_STATUS.ERROR, error.message || 'Image upload failed.');
      throw error;
    } finally {
      this.stopUploadHeartbeat();
      if (this.activeUploadController === uploadController) {
        this.activeUploadController = null;
      }
    }
  }

  /**
   * Handle video upload to both Filemoon and UDrop
   * @param {Object} data - Video data to upload
   * @returns {Promise<Object>} Upload result
   */
  async handleVideoUpload(data) {
    try {
      await chrome.storage.local.set({ uploadStatusLogs: [] });

      // Encrypted vaulted upload path: skip filemoon/udrop, store flat encrypted blob.
      if (data.isVaulted) {
        return this.handleVaultedUpload(data, 'video');
      }

      // Get API keys from storage
      const settings = await this.getMergedVideoHostSettings();
      
      const configuredServices = getConfiguredVideoUploadServices(settings);

      if (configuredServices.length === 0) {
        throw new Error('No video hosting service configured. Please set at least one video host in settings.');
      }

      const selectedServices = filterUploadServicesByKeys(configuredServices, data.selectedHostKeys);

      if (selectedServices.length === 0) {
        throw new Error('Select at least one configured video host.');
      }

      await startUploadRun({
        kind: data.isAudio ? 'audio' : 'video',
        owner: UPLOAD_OWNER.WORKER,
        hosts: selectedServices.map((service) => service.label),
        fileName: this.extractFileName(data) || '',
        bytesTotal: data.fileBlob instanceof Blob ? data.fileBlob.size : 0,
        source: data.fileBlob instanceof Blob ? 'local-file' : 'url',
        sourcePageUrl: data.pageUrl || '',
      });
      this.startUploadHeartbeat();

      await this.updateStatusWithLog('📥 Fetching video...');
      
      // Fetch the video once
      const videoSource = data.fileBlob instanceof Blob ? data.fileBlob : data.imageUrl;
      const videoBlob = await this.fetchImage(videoSource, undefined, data.pageUrl);
      const expectedSize = Number.isFinite(data.fileSize) ? data.fileSize : null;
      const fileName = this.extractFileName(data);

      if (!(videoBlob instanceof Blob) || videoBlob.size <= 0) {
        throw new Error('Video payload is empty. Please reload the file and try again.');
      }

      if (expectedSize && videoBlob.size !== expectedSize) {
        await this.appendUploadLog(
          `⚠️ Video payload size mismatch. Expected ${this.formatBytes(expectedSize)}, received ${this.formatBytes(videoBlob.size)}.`,
          'warning'
        );
      } else {
        await this.appendUploadLog(`📦 Video payload ready: ${this.formatBytes(videoBlob.size)}.`);
      }

      if (!data.ignoreDuplicate) {
        await this.updateStatusWithLog('🔎 Checking for duplicate videos...');
        const videoDuplicate = await this.storage.findSavedVideoDuplicate({
          sourcePageUrl: data.pageUrl,
          sourceImageUrl: data.originalSourceUrl || data.imageUrl,
          fileName,
          fileSize: videoBlob.size,
        });

        if (videoDuplicate) {
          const error = new Error(`Duplicate video detected: ${videoDuplicate.matchReason || 'same saved video'}`);
          error.duplicate = videoDuplicate;
          error.allDuplicates = [videoDuplicate];
          this.updateStatus('');
          throw error;
        }
      } else {
        await this.updateStatusWithLog('⚠️ Skipping duplicate video check...', 'warning');
      }
      
      const serviceLabels = selectedServices.map((service) => service.label);
      const statusMsg = serviceLabels.length > 1
        ? `☁️ Uploading to ${joinNames(serviceLabels)}...`
        : `☁️ Uploading to ${serviceLabels[0]}...`;
      
      await this.updateStatusWithLog(statusMsg);
      
      const uploadResults = {};
      const uploadErrors = [];

      for (const service of selectedServices) {
        const uploader = this[service.uploaderKey];
        if (!uploader) {
          uploadErrors.push(`${service.label}: uploader is not available`);
          await this.appendUploadLog(`${service.label} uploader is not available.`, 'error');
          continue;
        }

        await this.appendUploadLog(`${service.label}: starting upload...`);
        try {
          const result = await service.upload({
            uploader,
            blob: videoBlob,
            settings,
            data: { ...data, fileName },
          });
          uploadResults[service.key] = result;
          await this.appendVideoProviderResultLog(service, result);
        } catch (err) {
          console.error(`${service.label} upload failed:`, err);
          uploadErrors.push(`${service.label}: ${err.message || String(err)}`);
          await this.appendUploadLog(`${service.label} failed: ${err.message || String(err)}`, 'error');
        }
      }

      if (Object.keys(uploadResults).length === 0) {
        await this.appendUploadLog('❌ No video host completed successfully.', 'error');
        throw new Error(uploadErrors.length > 0
          ? `Video upload failed on all selected hosts. ${uploadErrors.join(' | ')}`
          : 'Video upload failed on all selected hosts.');
      }

      if (uploadErrors.length > 0) {
        await this.updateStatusWithLog(`⚠️ Partial upload success. ${uploadErrors.join(' | ')}`, 'warning');
      }

      // A filemoon duration rejection is permanent for this file: flag it
      // now, at upload time, so the resolve page never has to rediscover
      // it as a no-url gap days later.
      const filemoonTooLong = findFilemoonTooLongError(uploadErrors);
      if (filemoonTooLong) {
        const durationLabel = formatVideoDuration(data.duration);
        await this.appendUploadLog(
          `Filemoon rejected this video: "video is too long"${durationLabel ? ` (duration ${durationLabel})` : ''}. Filemoon caps video length — this file will never upload there and will not be retried.`,
          'warning'
        );
      }

      await this.updateStatusWithLog('💾 Saving to Firebase...');
      
      // Clean sourceImageUrl
      let cleanSourceImageUrl = data.originalSourceUrl || data.imageUrl;
      
      if (cleanSourceImageUrl && cleanSourceImageUrl.startsWith('data:')) {
        // console.log('⚠️ [SAVE] Source is base64 data URL (manual upload), setting source URL to empty');
        cleanSourceImageUrl = '';
      }
      
      // Compute creation date
      let creationDate = null;
      let creationDateSource = '';
      
      if (data.fileLastModified) {
        creationDate = new Date(data.fileLastModified).toISOString();
        creationDateSource = 'OS lastModified';
      } else {
        creationDate = new Date().toISOString();
        creationDateSource = 'Current timestamp (no metadata available)';
      }
      
      // Save metadata with generic provider links plus legacy URL fields for compatibility.
      let videoMetadata = {
        sourceImageUrl: cleanSourceImageUrl,
        sourcePageUrl: data.pageUrl,
        pageTitle: data.pageTitle,
        fileName,
        fileSize: videoBlob.size,
        fileType: data.fileType || data.fileMimeType || videoBlob.type,
        fileTypeSource: data.fileTypeSource || 'File object',
        creationDate,
        creationDateSource,
        duration: Number.isFinite(data.duration) ? data.duration : null,
        width: Number.isFinite(data.width) ? data.width : null,
        height: Number.isFinite(data.height) ? data.height : null,
        tags: data.tags || [],
        description: data.description || '',
        collectionId: data.collectionId || null,
        // songs ride the video hosts, so they keep the video link fields -
        // only the kind flags differ
        isVideo: !data.isAudio,
        ...(data.isAudio ? { isAudio: true, kind: 'audio' } : { kind: 'video' }),
      };

      for (const [providerKey, result] of Object.entries(uploadResults)) {
        videoMetadata = mergeVideoProviderResult(videoMetadata, providerKey, result);
      }

      if (filemoonTooLong) {
        videoMetadata.extraMetadata = withHostUnsupportedFlag(
          videoMetadata.extraMetadata,
          'filemoon',
          { reason: FILEMOON_TOO_LONG_REASON, durationSeconds: data.duration }
        );
      }

      // Sanitize data for Neon database compatibility
      const sanitizedVideoMetadata = sanitizeForNeon(videoMetadata);

      const savedId = await this.storage.saveImage(sanitizedVideoMetadata);
      await this.appendUploadLog(`📊 [SAVE VIDEO] Video metadata size: ${JSON.stringify(videoMetadata).length} bytes`);
      await this.appendUploadLog(`✅ [SAVE VIDEO] Saved successfully with ID: ${savedId}`, 'success');
      
      await this.updateStatusWithLog('Video saved successfully!', 'success');
      
      await finishUploadRun(
        uploadErrors.length > 0 ? UPLOAD_RUN_STATUS.WARNING : UPLOAD_RUN_STATUS.SUCCESS,
        uploadErrors.length > 0
          ? `Video upload completed with partial success. ${uploadErrors.join(' | ')}${filemoonTooLong ? ' Filemoon rejected this video: video is too long — it will never upload there.' : ''}`
          : 'Video upload completed successfully.'
      );

      return {
        id: savedId,
        ...videoMetadata
      };
    } catch (error) {
      console.error('Video upload error:', error);
      await finishUploadRun(UPLOAD_RUN_STATUS.ERROR, error.message || 'Video upload failed.');
      throw error;
    } finally {
      this.stopUploadHeartbeat();
    }
  }

  async retryImageHostUpload({ imageId, host } = {}) {
    const targetHost = String(host || '').trim().toLowerCase();
    const service = getImageUploadService(targetHost);
    const hostLabel = service?.label || '';

    if (!imageId) {
      throw new Error('Missing image ID for provider resolve.');
    }
    if (!service) {
      throw new Error('Choose a configured image host to resolve.');
    }

    const item = await this.storage.getImageById(imageId);
    if (!item) {
      throw new Error('Saved image was not found.');
    }
    if (item.isLink || item.isVideo || item.isAudio || String(item.fileType || '').startsWith('video/') || String(item.fileType || '').startsWith('audio/')) {
      throw new Error('Only saved images can resolve image hosts.');
    }

    const settings = await chrome.storage.sync.get(service.apiKeyFields || []);
    if (!service.isConfigured(settings)) {
      throw new Error(`${hostLabel} API settings are not configured.`);
    }

    const isHttpUrl = (value) => typeof value === 'string' && /^https?:\/\//i.test(value.trim());
    const sourceCandidates = getImageRetrySourceCandidates(item, targetHost);
    const sourceUrl = sourceCandidates.find(isHttpUrl);

    if (!sourceUrl) {
      throw new Error(`No existing hosted image URL is available to resolve ${hostLabel}.`);
    }

    await chrome.storage.local.set({
      uploadActive: true,
      uploadStatus: `Resolving ${hostLabel} image host...`,
    });
    await this.appendUploadLog(`Resolving ${hostLabel} from hosted fallback URL...`);

    try {
      const imageBlob = await this.fetchImage(sourceUrl, undefined, item.sourcePageUrl || sourceUrl);
      const isImageBlob = (
        imageBlob instanceof Blob &&
        imageBlob.size > 0 &&
        (
          !imageBlob.type ||
          imageBlob.type.startsWith('image/') ||
          imageBlob.type === 'application/octet-stream' ||
          imageBlob.type === 'binary/octet-stream'
        )
      );

      if (!isImageBlob) {
        throw new Error(`Resolve source did not return an image file${imageBlob?.type ? ` (${imageBlob.type})` : ''}.`);
      }

      const uploader = this[service.uploaderKey];
      if (!uploader) {
        throw new Error(`${hostLabel} uploader is not available.`);
      }

      const result = await service.upload({
        uploader,
        blob: imageBlob,
        settings,
        data: {
          ...item,
          imageUrl: sourceUrl,
          pageUrl: item.sourcePageUrl || sourceUrl,
          fileName: item.fileName || this.extractFileName({ imageUrl: sourceUrl }) || 'image',
        },
      });

      const mergedUpdates = mergeImageProviderResult(item, targetHost, result);
      const updates = {
        imageHosts: mergedUpdates.imageHosts,
        ...(service.urlField ? { [service.urlField]: mergedUpdates[service.urlField] || '' } : {}),
        ...(service.deleteUrlField ? { [service.deleteUrlField]: mergedUpdates[service.deleteUrlField] || '' } : {}),
        ...(service.thumbUrlField ? { [service.thumbUrlField]: mergedUpdates[service.thumbUrlField] || '' } : {}),
      };

      await this.storage.updateImage(imageId, sanitizeForNeon(updates));
      await this.updateStatusWithLog(`${hostLabel} resolve succeeded. Saved the missing host URLs.`, 'success');
      return {
        id: imageId,
        ...updates,
      };
    } catch (error) {
      await this.updateStatusWithLog(`${hostLabel} resolve failed: ${error.message || String(error)}`, 'error');
      throw error;
    } finally {
      await chrome.storage.local.set({ uploadActive: false });
    }
  }

  async retryVideoHostUpload({ imageId, host } = {}) {
    const targetHost = String(host || '').trim().toLowerCase();
    const service = getVideoUploadService(targetHost);
    const hostLabel = service?.label || '';

    if (!imageId) {
      throw new Error('Missing video ID for retry.');
    }
    if (!service) {
      throw new Error('Choose a configured video host to retry.');
    }

    const item = await this.storage.getImageById(imageId);
    if (!item) {
      throw new Error('Saved video was not found.');
    }
    if (!item.isVideo && !item.isAudio && !String(item.fileType || '').startsWith('video/') && !String(item.fileType || '').startsWith('audio/')) {
      throw new Error('Only saved videos can retry video hosts.');
    }

    // A filemoon duration rejection is permanent for this file — do not
    // download the bytes and re-upload just to be rejected again. The flag
    // is the record; the resolve page shows it, and the gallery detail
    // modal hides the filemoon retry for flagged items.
    if (targetHost === 'filemoon') {
      const unsupportedFlag = getHostUnsupportedFlag(item, 'filemoon');
      if (unsupportedFlag) {
        const durationLabel = formatVideoDuration(unsupportedFlag.durationSeconds);
        throw new Error(
          `Filemoon already rejected this video (${unsupportedFlag.reason}${durationLabel ? `, duration ${durationLabel}` : ''}). It will never upload there, so the retry was not attempted.`
        );
      }
    }

    const settings = await this.getMergedVideoHostSettings();
    if (!service.isConfigured(settings)) {
      throw new Error(`${hostLabel} API settings are not configured.`);
    }

    const isHttpUrl = (value) => typeof value === 'string' && /^https?:\/\//i.test(value.trim());
    const sourceCandidates = getVideoRetrySourceCandidates(item, targetHost);
    const httpCandidates = sourceCandidates.filter(isHttpUrl);

    if (httpCandidates.length === 0) {
      throw new Error(`No existing hosted video URL is available to retry ${hostLabel}.`);
    }

    await chrome.storage.local.set({
      uploadActive: true,
      uploadStatus: `Retrying ${hostLabel} upload...`,
    });
    await this.appendUploadLog(`Retrying ${hostLabel} from hosted fallback URL...`);

    try {
      // Try each fallback URL in order until one actually returns a video
      // file. Watch pages (text/html) and expired direct links fail fast,
      // so a single failed candidate must not abort the whole retry.
      let videoBlob = null;
      let sourceUrl = '';
      const fetchErrors = [];

      for (const candidate of httpCandidates) {
        let fetchTarget = candidate;
        let referrer = item.sourcePageUrl || candidate;

        // Filemoon /d/ and /e/ pages only serve HTML — resolve them through
        // the API to the raw file URL (which needs the filemoon referer).
        const filemoonCode = extractFilemoonFilecode(candidate);
        if (filemoonCode) {
          if (settings.filemoonApiKey) {
            try {
              const directFileUrl = await getFilemoonDirectLink(settings.filemoonApiKey, filemoonCode);
              if (directFileUrl) {
                fetchTarget = directFileUrl;
                referrer = 'https://filemoon.sx/';
              }
            } catch (apiError) {
              fetchErrors.push(`${candidate} -> direct link API: ${apiError.message || apiError}`);
            }
          } else {
            fetchErrors.push(`${candidate} -> filemoonApiKey not available in service worker`);
          }
        }

        try {
          // Videos are large — the 60s default is too short for a slow host,
          // so the whole candidate fails with "user aborted". Give the retry
          // download a generous timeout instead.
          const blob = await this.fetchImage(fetchTarget, AbortSignal.timeout(600000), referrer);
          const isVideoBlob = (
            blob instanceof Blob &&
            blob.size > 0 &&
            (
              !blob.type ||
              blob.type.startsWith('video/') ||
              blob.type === 'application/octet-stream' ||
              blob.type === 'binary/octet-stream'
            )
          );
          if (isVideoBlob) {
            videoBlob = blob;
            sourceUrl = candidate;
            break;
          }
          fetchErrors.push(`${candidate} -> not a video (${blob?.type || 'empty'})`);
        } catch (fetchError) {
          const isTimeout = fetchError?.name === 'AbortError' || /aborted/i.test(fetchError?.message || '');
          fetchErrors.push(`${candidate} -> ${isTimeout ? 'timed out after 10 minutes' : fetchError.message || fetchError}`);
        }

        // If the filemoon direct-link API was rejected (account without
        // direct link permission), stream the file through HLS instead:
        // m3u8 -> segments -> single video blob.
        if (filemoonCode && settings.filemoonApiKey) {
          try {
            const hlsM3u8 = await getFilemoonHlsLink(settings.filemoonApiKey, filemoonCode);
            if (!hlsM3u8) {
              fetchErrors.push(`${candidate} -> hls link API: no m3u8 returned`);
            } else {
              const hlsBlob = await this.downloadHlsAsVideoBlob(hlsM3u8);
              if (hlsBlob && hlsBlob.size > 0) {
                videoBlob = hlsBlob;
                sourceUrl = candidate;
                break;
              }
              fetchErrors.push(`${candidate} -> hls produced an empty blob`);
            }
          } catch (hlsError) {
            fetchErrors.push(`${candidate} -> hls: ${hlsError.message || hlsError}`);
          }
        }

        // Last resort for filemoon: the anonymous player flow
        // (captcha + pow + playback) which works without any API key.
        if (filemoonCode && !videoBlob) {
          try {
            const stream = await getFilemoonStreamSource(filemoonCode);
            if (!stream || !stream.url) {
              fetchErrors.push(`${candidate} -> player flow returned no stream`);
            } else {
              const hlsBlob = await this.downloadHlsAsVideoBlob(stream.url);
              if (hlsBlob && hlsBlob.size > 0) {
                videoBlob = hlsBlob;
                sourceUrl = candidate;
                break;
              }
              fetchErrors.push(`${candidate} -> player flow produced an empty blob`);
            }
          } catch (spaError) {
            fetchErrors.push(`${candidate} -> player flow: ${spaError.message || spaError}`);
          }
        }
      }

      if (!videoBlob) {
        const details = fetchErrors.length > 0 ? ` Tried: ${fetchErrors.join('; ')}` : '';
        throw new Error(`No retry source returned a video file.${details}`);
      }

      const fileName = item.fileName || this.extractFileName({ imageUrl: sourceUrl }) || 'video.mp4';
      const uploader = this[service.uploaderKey];
      if (!uploader) {
        throw new Error(`${hostLabel} uploader is not available.`);
      }
      // Cap the whole host upload so a hanging API surfaces as an error
      // instead of leaving the Fix button spinning forever.
      const uploadSignal = AbortSignal.timeout(120000);
      const result = await service.upload({
        uploader,
        blob: videoBlob,
        settings,
        data: { ...item, fileName },
        signal: uploadSignal,
      });
      const mergedUpdates = mergeVideoProviderResult(item, targetHost, result);
      const updates = {
        videoHosts: mergedUpdates.videoHosts,
        ...(service.watchUrlField ? { [service.watchUrlField]: mergedUpdates[service.watchUrlField] || '' } : {}),
        ...(service.directUrlField ? { [service.directUrlField]: mergedUpdates[service.directUrlField] || '' } : {}),
        ...(service.aliasWatchUrlField ? { [service.aliasWatchUrlField]: mergedUpdates[service.aliasWatchUrlField] || '' } : {}),
      };

      await this.storage.updateImage(imageId, sanitizeForNeon(updates));
      await this.updateStatusWithLog(`${hostLabel} retry succeeded. Saved the missing host URLs.`, 'success');
      return {
        id: imageId,
        ...updates,
      };
    } catch (error) {
      await this.updateStatusWithLog(`${hostLabel} retry failed: ${error.message || String(error)}`, 'error');
      // A filemoon duration rejection on retry flags the item the same way
      // an upload-time rejection does — this is the path that catches
      // pre-existing items. The flag write must never mask the real error.
      if (targetHost === 'filemoon' && isFilemoonTooLongError(error)) {
        try {
          const fresh = await this.storage.getImageById(imageId);
          if (fresh && !getHostUnsupportedFlag(fresh, 'filemoon')) {
            await this.storage.updateImage(imageId, {
              extraMetadata: withHostUnsupportedFlag(fresh.extraMetadata, 'filemoon', {
                reason: FILEMOON_TOO_LONG_REASON,
                durationSeconds: fresh.duration,
              }),
            });
          }
        } catch (flagError) {
          console.warn('[retryVideoHostUpload] could not record the filemoon unsupported flag:', flagError);
        }
      }
      throw error;
    } finally {
      await chrome.storage.local.set({ uploadActive: false });
    }
  }

  /**
   * Download an HLS stream (m3u8 + segments) into a single video blob.
   * Used to recover video bytes from Filemoon when the direct link API is
   * rejected for the account.
   * @param {string} m3u8Url
   * @returns {Promise<Blob|null>}
   */
  async downloadHlsAsVideoBlob(m3u8Url) {
    const absolute = (url) => new URL(url, m3u8Url).toString();

    let playlistUrl = m3u8Url;
    let playlist = await this.fetchTextWithReferer(playlistUrl);

    // Master playlist -> pick the last rendition (usually the highest).
    if (/#EXT-X-STREAM-INF/i.test(playlist)) {
      const lines = playlist.split(/\r?\n/);
      let rendition = '';
      for (let i = 0; i < lines.length; i += 1) {
        if (/^#EXT-X-STREAM-INF/i.test(lines[i])) {
          const next = lines[i + 1];
          if (next && !next.startsWith('#')) rendition = next;
        }
      }
      if (!rendition) throw new Error('HLS master playlist had no renditions');
      playlistUrl = absolute(rendition.trim());
      playlist = await this.fetchTextWithReferer(playlistUrl);
    }

    const lines = playlist.split(/\r?\n/);
    const segmentUris = [];
    for (let i = 0; i < lines.length; i += 1) {
      if (/^#EXTINF/i.test(lines[i])) {
        const next = lines[i + 1];
        if (next && !next.startsWith('#')) segmentUris.push(absolute(next.trim()));
      }
    }
    if (segmentUris.length === 0) throw new Error('HLS playlist had no segments');

    const parts = [];
    for (const uri of segmentUris) {
      const blob = await this.fetchImage(uri, AbortSignal.timeout(600000), 'https://filemoon.sx/');
      if (!(blob instanceof Blob) || blob.size === 0) {
        throw new Error('HLS segment fetch returned empty data');
      }
      parts.push(await blob.arrayBuffer());
    }

    const total = parts.reduce((sum, part) => sum + part.byteLength, 0);
    if (total === 0) return null;
    const merged = new Uint8Array(total);
    let offset = 0;
    for (const part of parts) {
      merged.set(new Uint8Array(part), offset);
      offset += part.byteLength;
    }
    return new Blob([merged], { type: 'video/mp4' });
  }

  async fetchTextWithReferer(url) {
    const blob = await this.fetchImage(url, undefined, 'https://filemoon.sx/');
    if (!(blob instanceof Blob)) throw new Error('Playlist fetch failed');
    return blob.text();
  }

  /**
   * Get a video thumbnail for a given provider. Dispatches per provider so the
   * gallery's thumbnail resolution is symmetric with the selected video source
   * (2.11.x). Only providers with a thumbnail API return a value; udrop has no
   * thumbnail endpoint, terabox returns the /api/list thumbs entry.
   * @param {string} providerKey - filemoon | udrop | terabox
   * @param {string} filecode - provider file code / id
   * @returns {Promise<string|null>} Thumbnail URL or null
   */
  async getVideoThumbnail(providerKey, filecode) {
    const key = String(providerKey || '').trim().toLowerCase();
    if (key === 'filemoon') {
      return this.getFilemoonThumbnail(filecode);
    }
    if (key === 'terabox') {
      const settings = await this.getMergedVideoHostSettings();
      const cookie = settings?.teraboxCookie || '';
      const thumb = await resolveTeraBoxThumbnail(cookie, filecode);
      return thumb || null;
    }
    return null;
  }

  /**
   * Resolve a currently-valid playback URL for a provider file. TeraBox
   * dlinks expire after 8h, so playback must refresh the link at open time
   * instead of using the stored (possibly stale) directUrl.
   * @param {string} providerKey - filemoon | udrop | terabox
   * @param {string} filecode - provider file code / id (fs_id for terabox)
   * @param {string} [fileName] - fallback name match for terabox
   * @returns {Promise<string|null>} Playable file URL or null (use stored)
   */
  async getVideoPlaybackUrl(providerKey, filecode, fileName = '') {
    const key = String(providerKey || '').trim().toLowerCase();
    if (key === 'terabox') {
      const settings = await this.getMergedVideoHostSettings();
      const cookie = settings?.teraboxCookie || '';
      const url = await resolveTeraBoxPlaybackUrl(cookie, filecode, fileName);
      return url || null;
    }
    return null;
  }

  /**
   * Get Filemoon video thumbnail
   * @param {string} filecode - Filemoon file code
   * @returns {Promise<string|null>} Thumbnail URL or null
   */
  async getFilemoonThumbnail(filecode) {
    try {
      const settings = await this.storage.getUserSettings();
      const apiKey = settings?.filemoonApiKey;

      if (!apiKey) {
        throw new Error('Filemoon API key not configured');
      }

      // Byse /file/info returns player_img as the thumbnail URL.
      // filemoonapi.com is unreliable (returns 522), so use byse as primary.
      const response = await fetch(`https://api.byse.sx/file/info?key=${apiKey}&file_code=${filecode}`);

      if (!response.ok) {
        throw new Error(`Byse /file/info returned ${response.status}`);
      }

      const result = await response.json();
      const playerImg = result?.result?.[0]?.player_img || result?.result?.player_img;

      if (playerImg) {
        return playerImg;
      }

      console.warn(`⚠️ [FILEMOON] Thumbnail not available yet for filecode: ${filecode}`);
      return null;
    } catch (error) {
      console.error(`❌ [FILEMOON] Failed to get thumbnail:`, error);
      throw error;
    }
  }

  // --- Browser-assisted resolve (SECOND download method) --------------------
  // Some hosts sit behind a browser challenge: every non-browser request gets
  // HTTP 403 on the page fetch, while the real browser renders the page fine.
  // When the native download fails with that exact signature, the extension
  // resolves the direct media URL out of the rendered page (the user's
  // already-open tab, otherwise a hidden render tab) and feeds that direct URL
  // back to yt-dlp. This is a second method and it is ALWAYS announced loudly
  // in the download log — never silent.
  isBrowserChallengeFailure(message) {
    const text = String(message || '');
    return /unable to download webpage/i.test(text) && /403/.test(text);
  }

  isTeraBoxUnsupportedFailure(url, message) {
    if (!isTeraBoxUrl(url)) return false;
    const text = String(message || '');
    return /unsupported url/i.test(text) || /unable to download webpage/i.test(text) || /403/.test(text) || /400/.test(text);
  }

  isSunoUnsupportedFailure(url, message) {
    if (!isSunoUrl(url)) return false;
    const text = String(message || '');
    return /liability/i.test(text) || /not supported/i.test(text) || /unsupported/i.test(text) || /unable to download/i.test(text) || /403/.test(text) || /400/.test(text);
  }

  // yt-dlp expands `%(ext)s`-style fields in the output template but leaves
  // literal text untouched — a baked-in title must be sanitized here.
  sanitizeMediaFileNamePart(value, maxLength = 120) {
    let name = String(value || '')
      // eslint-disable-next-line no-control-regex -- intentional: strips control chars from filenames
      .replace(/[\u0000-\u001f\u007f<>:"/\\|?*%]/g, ' ')
      .replace(/\s+/g, ' ')
      .trim()
      .replace(/[. ]+$/, '');
    if (/^(con|prn|aux|nul|com[1-9]|lpt[1-9])$/i.test(name)) {
      name = `_${name}`;
    }
    return name.slice(0, maxLength).replace(/[. ]+$/, '');
  }

  // The filename stem of a direct media URL (`name-720p.mp4` -> `name-720p`).
  mediaBaseName(mediaUrl) {
    try {
      const parsed = new URL(mediaUrl);
      const last = parsed.pathname.split('/').filter(Boolean).pop() || '';
      return decodeURIComponent(last).replace(/\.[a-z0-9]+$/i, '');
    } catch (_) {
      return '';
    }
  }

  // Pick the best direct media URL the rendered page exposed: the highest
  // resolution-tagged mp4 wins, then any mp4, then HLS, then anything else.
  // Element sources (video/source tags) outrank raw-HTML matches on ties.
  pickDirectMediaCandidate(scraped) {
    const normalize = (u) => String(u || '').replace(/&amp;/g, '&').trim();
    const dedupe = (list) => Array.from(new Set((list || [])
      .map(normalize)
      .filter((u) => /^https?:\/\//i.test(u))));
    const resolutionOf = (u) => {
      const stem = u.split(/[?#]/)[0];
      const match = stem.match(/(\d{3,4})p/i);
      return match ? parseInt(match[1], 10) : 0;
    };
    const bestByResolution = (list) => list
      .slice()
      .sort((a, b) => resolutionOf(b) - resolutionOf(a))[0] || null;

    const all = dedupe([...(scraped.mediaUrls || []), ...(scraped.htmlUrls || [])]);
    const mp4 = all.filter((u) => /\.mp4(\?|#|$)/i.test(u));
    const hls = all.filter((u) => /\.m3u8(\?|#|$)/i.test(u));
    const other = all.filter((u) => !mp4.includes(u) && !hls.includes(u));

    return bestByResolution(mp4) || bestByResolution(hls) || bestByResolution(other) || null;
  }

  // A scripting call must never leave the resolve hanging forever — a stuck
  // allFrames enumeration was observed live on a real page. Fail the attempt
  // loudly instead of freezing the download record.
  withResolveTimeout(promise, timeoutMs, label) {
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        reject(new Error(`${label} did not finish within ${timeoutMs}ms`));
      }, timeoutMs);
      promise.then(
        (value) => { clearTimeout(timer); resolve(value); },
        (error) => { clearTimeout(timer); reject(error); }
      );
    });
  }

  // Scrape direct media URLs from a rendered tab. Top frame only — allFrames
  // enumeration can hang indefinitely on pages with many frames. Retries a
  // few times because a freshly created render tab may still be booting its
  // player.
  async scrapeRenderedMedia(tabId, attempts = 4) {
    let collected = { title: '', href: '', mediaUrls: [], htmlUrls: [] };
    let lastScrapeError = '';

    for (let attempt = 0; attempt < attempts; attempt += 1) {
      try {
        const frames = await this.withResolveTimeout(
          chrome.scripting.executeScript({
            target: { tabId },
            func: () => {
              try {
                const mediaUrls = [];
                const push = (value) => {
                  if (typeof value === 'string' && value) {
                    mediaUrls.push(value);
                  }
                };
                document.querySelectorAll('video, audio').forEach((el) => {
                  if (el.currentSrc) push(el.currentSrc);
                  if (el.src) push(el.src);
                  el.querySelectorAll('source').forEach((source) => push(source.src));
                });

                const html = (document.documentElement ? document.documentElement.outerHTML : '')
                  .replace(/&amp;/g, '&');
                const htmlUrls = (html.match(/https?:\/\/[^"'\s<>()]+/g) || [])
                  .filter((candidate) => /\.(mp4|m3u8|webm|mkv)(\?|#|$)/i.test(candidate));

                return {
                  href: location.href,
                  title: document.title || '',
                  mediaUrls: mediaUrls.slice(0, 200),
                  htmlUrls: htmlUrls.slice(0, 400),
                };
              } catch (error) {
                return {
                  href: location.href,
                  title: document.title || '',
                  mediaUrls: [],
                  htmlUrls: [],
                  scrapeError: String((error && error.message) || error),
                };
              }
            },
          }),
          10000,
          'the media scrape'
        );

        const results = (frames || []).map((frame) => frame && frame.result).filter(Boolean);
        collected = {
          title: results.map((r) => r.title).find((t) => t) || collected.title,
          href: results.map((r) => r.href).find((h) => h) || collected.href,
          mediaUrls: results.flatMap((r) => r.mediaUrls || []),
          htmlUrls: results.flatMap((r) => r.htmlUrls || []),
        };
        lastScrapeError = results.map((r) => r.scrapeError).find((e) => e) || lastScrapeError;

        if (collected.mediaUrls.length || collected.htmlUrls.length) {
          return collected;
        }
      } catch (error) {
        lastScrapeError = String((error && error.message) || error);
      }

      if (attempt < attempts - 1) {
        await new Promise((resolve) => setTimeout(resolve, 1500));
      }
    }

    collected.scrapeError = lastScrapeError;
    return collected;
  }

  async waitForTabComplete(tabId, timeoutMs = 30000) {
    const startedAt = Date.now();
    for (;;) {
      let info = null;
      try {
        info = await chrome.tabs.get(tabId);
      } catch (_) {
        return null;
      }
      if (info && info.status === 'complete') {
        return info;
      }
      if (Date.now() - startedAt > timeoutMs) {
        return null;
      }
      await new Promise((resolve) => setTimeout(resolve, 500));
    }
  }

  async resolveTeraBoxMediaUrl(pageUrl, activeRequestId) {
    const logLine = (text, type = 'info') =>
      this.appendNativeDownloadLog(
        activeRequestId,
        text,
        type,
        'system'
      );

    await logLine(
      'yt-dlp has no native extractor for TeraBox (Unsupported URL). Switching to the 2nd method: resolve the direct media URL via TeraBox API.',
      'warning'
    );

    // 1. Try direct resolution from URL params (path, fidlist, fs_id)
    try {
      const direct = await resolveTeraBoxDownloadTarget(pageUrl);
      if (direct?.mediaUrl) {
        await logLine(`Resolved TeraBox direct download via API: ${direct.fileName} (FS ID: ${direct.fsId || 'unknown'})`);
        return direct;
      }
    } catch (directErr) {
      await logLine(`Direct TeraBox URL resolve skipped: ${directErr.message || directErr}`, 'info');
    }

    // 2. Look for an open tab in the browser matching TeraBox to inspect player state
    const openTabs = await chrome.tabs.query({});
    const tbTab = openTabs.find((t) => {
      try {
        return isTeraBoxHost(new URL(t.url).hostname);
      } catch (_) {
        return false;
      }
    });

    if (tbTab) {
      await logLine(`Inspecting open TeraBox tab (${tbTab.id}) for player stream path...`);
      try {
        const frameResults = await this.withResolveTimeout(
          chrome.scripting.executeScript({
            target: { tabId: tbTab.id },
            func: () => {
              try {
                const video = document.querySelector('video');
                const src = video ? (video.currentSrc || video.src || '') : '';
                return {
                  href: location.href,
                  title: document.title || '',
                  videoSrc: src,
                };
              } catch (e) {
                return { error: String(e) };
              }
            },
          }),
          10000,
          'TeraBox tab inspection'
        );

        const tabData = frameResults?.[0]?.result;
        if (tabData && !tabData.error) {
          const pathMatch = (tabData.videoSrc || tabData.href || '').match(/[?&]path=([^&]+)/);
          if (pathMatch) {
            const rawPath = decodeURIComponent(pathMatch[1]);
            const fromTab = await resolveTeraBoxDownloadTarget(`https://dm.terabox.com/play/video?path=${encodeURIComponent(rawPath)}`);
            if (fromTab?.mediaUrl) {
              await logLine(`Resolved TeraBox media from open player: ${fromTab.fileName}`);
              return fromTab;
            }
          }
          if (tabData.videoSrc && /^https?:\/\//i.test(tabData.videoSrc)) {
            await logLine('Using player video source as fallback stream URL.', 'warning');
            return {
              mediaUrl: tabData.videoSrc,
              fileName: 'terabox-video.mp4',
              pageTitle: tabData.title || 'TeraBox Video',
              fsId: '',
            };
          }
        }
      } catch (tabErr) {
        await logLine(`Open TeraBox tab inspection failed: ${tabErr.message || tabErr}`, 'warning');
      }
    }

    throw new Error('Could not resolve a direct media URL from TeraBox. Ensure the video file exists in your TeraBox account.');
  }

  async getSunoSessionToken() {
    try {
      const candidates = await Promise.all([
        chrome.cookies.get({ url: 'https://suno.com/', name: '__session' }).catch(() => null),
        chrome.cookies.get({ url: 'https://studio-api-prod.suno.com/', name: '__session' }).catch(() => null),
      ]);
      const directMatch = candidates.find((cookie) => cookie?.value && String(cookie.value).trim());
      if (directMatch) {
        return String(directMatch.value).trim();
      }

      const domainCookies = await chrome.cookies.getAll({ name: '__session' }).catch(() => []);
      const sunoCookie = domainCookies.find(
        (cookie) => isSunoHost(String(cookie?.domain || '').replace(/^\./, '')) && cookie?.value && String(cookie.value).trim()
      );
      return sunoCookie ? String(sunoCookie.value).trim() : '';
    } catch (_) {
      return '';
    }
  }

  async resolveSunoMediaUrl(pageUrl, activeRequestId) {
    const logLine = (text, type = 'info') =>
      this.appendNativeDownloadLog(
        activeRequestId,
        text,
        type,
        'system'
      );

    await logLine(
      'yt-dlp has no native extractor for Suno (Liability/Unsupported URL). Switching to the 2nd method: resolve the direct media URL via Suno API.',
      'warning'
    );

    const authToken = await this.getSunoSessionToken();
    const direct = await resolveSunoDownloadTarget(pageUrl, { authToken });
    if (direct?.encrypted) {
      await logLine(`Resolved Suno encrypted playback stream (decrypt locally): ${direct.pageTitle} (${direct.fsId})`);
      return direct;
    }
    if (!direct?.mediaUrl) {
      throw new Error(`Could not resolve direct media URL from Suno for: ${pageUrl}`);
    }

    const sourceLabel = direct.sourceKind === 'official_download' ? 'official download API' : 'clip video_url';
    await logLine(`Resolved Suno direct download (${sourceLabel}): ${direct.pageTitle} (${direct.fsId})`);
    return direct;
  }

  async browserResolveDirectMediaUrl(pageUrl, activeRequestId) {
    const logLine = (message, type = 'info') => this.appendNativeDownloadLog(
      activeRequestId,
      `[browser-resolve] ${message}`,
      type,
      'system'
    );
    const describeUrl = (value) => {
      try {
        const parsed = new URL(value);
        const body = `${parsed.hostname}${parsed.pathname}`.slice(0, 160);
        return parsed.search ? `${body} (signed query)` : body;
      } catch (_) {
        return String(value || '').slice(0, 160);
      }
    };
    const pageKey = (value) => {
      try {
        const parsed = new URL(value);
        return `${parsed.hostname.replace(/^www\./i, '').toLowerCase()}${parsed.pathname.replace(/\/+$/, '').toLowerCase()}`;
      } catch (_) {
        return String(value || '').toLowerCase();
      }
    };
    const pageHost = (value) => {
      try {
        return new URL(value).hostname.replace(/^www\./i, '').toLowerCase();
      } catch (_) {
        return '';
      }
    };

    await logLine(
      'yt-dlp was blocked by a browser challenge (HTTP 403 on the page fetch). Switching to the 2nd method: resolve the direct media URL from the rendered page.',
      'warning'
    );

    const targetKey = pageKey(pageUrl);
    const targetHost = pageHost(pageUrl);
    const openTabs = await chrome.tabs.query({});
    let tab = openTabs.find((candidate) => pageKey(candidate.url) === targetKey);
    if (!tab && targetHost) {
      tab = openTabs.find((candidate) => {
        if (pageHost(candidate.url) !== targetHost) {
          return false;
        }
        const candidateKey = pageKey(candidate.url);
        return candidateKey.startsWith(targetKey) || targetKey.startsWith(candidateKey);
      });
    }

    let createdTabId = 0;
    try {
      if (tab) {
        await logLine(`Using the page already open in this browser (tab ${tab.id}).`);
      } else {
        await logLine('No open tab for this page — rendering it in a hidden tab.', 'warning');
        const created = await chrome.tabs.create({ url: pageUrl, active: false });
        createdTabId = created.id;
        tab = created;

        const ready = await this.waitForTabComplete(createdTabId, 30000);
        if (!ready) {
          throw new Error('the hidden render tab did not finish loading within 30s.');
        }
        if (ready.url && !/^https?:/i.test(ready.url)) {
          throw new Error(`the render was redirected to "${ready.url.slice(0, 160)}" — a browser extension or the site blocked the page load. Open the page where it does load and retry.`);
        }
      }

      const scraped = await this.scrapeRenderedMedia(tab.id, createdTabId ? 8 : 4);
      const picked = this.pickDirectMediaCandidate(scraped);
      if (!picked) {
        const seen = (scraped.mediaUrls || []).length + (scraped.htmlUrls || []).length;
        const scrapeError = scraped.scrapeError ? ` Scrape error: ${scraped.scrapeError}.` : '';
        throw new Error(`the rendered page exposed no direct media URL (${seen} candidate links seen). Open the video page, start playback, then retry.${scrapeError}`);
      }

      await logLine(`Resolved direct media URL: ${describeUrl(picked)}`);
      return { mediaUrl: picked, pageTitle: scraped.title || '' };
    } finally {
      if (createdTabId) {
        try {
          await chrome.tabs.remove(createdTabId);
        } catch (_) {
          // The render tab was already closed.
        }
      }
    }
  }

  /**
   * Handle native host download via native messaging
   * @param {string} url - URL to download
   * @param {string} requestId
   * @param {string|null} format
   * @param {{ outputPathOverride?: string, provenanceUrl?: string, isResolvedRetry?: boolean }} options
   * @returns {Promise<Object>} Download result with file path
   */
  async handleNativeDownload(url, requestId = '', format = null, options = {}) {
    try {
      // console.log(`📥 [NATIVE] Sending download request for: ${url}`);

      const downloadFolder = await this.resolveNativeDownloadFolder();
      const cookies = await this.getCookiesForYtDlp(url);
      // Browser-resolved retries keep the ORIGINAL page URL as provenance so
      // the pending auto-upload still records where the media came from.
      const provenanceUrl = options.provenanceUrl || url;

      // Generate output path with timestamp
      const outputPath = options.outputPathOverride
        || `${downloadFolder}\\%(title)s [%(id)s].%(ext)s`;
      
      // console.log(`📁 [NATIVE] Download folder: ${downloadFolder}`);
      // console.log(`📝 [NATIVE] Output path template: ${outputPath}`);
      // console.log(`🍪 [NATIVE] Prepared ${cookies.length} cookies for native download`);
      // console.log(`🔌 [NATIVE] Attempting to connect to native host: com.imgvault.nativehost`);
      
      // Connect to native messaging host
      let port;
      try {
        port = chrome.runtime.connectNative('com.imgvault.nativehost');
        // console.log(`✅ [NATIVE] Port connected successfully`);
      } catch (connectError) {
        console.error(`❌ [NATIVE] Failed to connect:`, connectError);
        throw new Error('Failed to connect to native host: ' + connectError.message);
      }
      
      const activeRequestId = requestId || `native-download-${Date.now()}-${Math.random().toString(36).slice(2, 10)}`;
      await this.startActiveNativeDownload(activeRequestId, url, provenanceUrl);

      return new Promise((resolve, reject) => {
        let responseReceived = false;
        this.activeNativeDownloadPorts.set(activeRequestId, port);
        
        // Large yt-dlp jobs can take a long time before the native host replies.
        const timeout = setTimeout(() => {
          if (!responseReceived) {
            console.error(`⏱️ [NATIVE] Timeout waiting for response`);
            port.disconnect();
            this.activeNativeDownloadPorts.delete(activeRequestId);
            this.finishActiveNativeDownload(activeRequestId, {
              status: 'failed',
              error: 'Download timed out while waiting for the native host to finish. The file may still be downloading in the background.',
              lastMessage: 'Download timed out while waiting for the native host to finish. The file may still be downloading in the background.',
            }).catch(() => {});
            reject(new Error('Download timed out while waiting for the native host to finish. The file may still be downloading in the background.'));
          }
        }, NATIVE_DOWNLOAD_TIMEOUT_MS);
        
        port.onMessage.addListener((response) => {
          // console.log(`📨 [NATIVE] Response from host:`, response);
          if (response?.event === 'progress') {
            const progressLine = response.line || '';
            const progressType =
              response.stream === 'stderr' && /^error:/i.test(String(progressLine).trim())
                ? 'error'
                : 'info';

            this.appendNativeDownloadLog(
              response.requestId || activeRequestId,
              `[yt-dlp] ${progressLine}`,
              progressType,
              response.stream || 'stdout'
            ).catch(() => {});

            chrome.runtime.sendMessage({
              action: 'nativeDownloadProgress',
              requestId: response.requestId || activeRequestId,
              stream: response.stream || 'stdout',
              line: response.line || '',
            }).catch(() => {});
            return;
          }

          responseReceived = true;
          clearTimeout(timeout);
          
          if (response.success) {
            this.cancellingNativeDownloads.delete(activeRequestId);
            this.settleNativeDownloadCompleted(
              activeRequestId,
              provenanceUrl,
              response.filePath || '',
              response.message || 'Download complete'
            )
              .catch((error) => {
                console.debug('Failed to persist pending auto upload state:', error);
              })
              .finally(() => {
                resolve(response);
              });
          } else {
            (async () => {
              const isMemoryCancelled = this.cancellingNativeDownloads.has(activeRequestId);
              const currentStatus = await this.getActiveNativeDownloadStatus(activeRequestId);
              const isStatusCancelled =
                currentStatus === 'cancelling' || currentStatus === 'cancelled';
              const isMessageCancelled = /Download stopped by user/i.test(response.message || '');
              const isUserCancelled = isMemoryCancelled || isStatusCancelled || isMessageCancelled;

              if (isUserCancelled) {
                this.cancellingNativeDownloads.delete(activeRequestId);
                await this.finishActiveNativeDownload(activeRequestId, {
                  status: 'cancelled',
                  filePath: response.filePath || '',
                  error: '',
                  lastMessage: 'Download stopped.',
                });
                await this.appendNativeDownloadLog(
                  activeRequestId,
                  'Download stopped.',
                  'warning',
                  'system'
                );
                reject({
                  message: 'Download stopped.',
                  filePath: response.filePath,
                  stdout: response.stdout,
                  stderr: response.stderr,
                  cancelled: true,
                });
                return;
              }

              const isChallengeFail = this.isBrowserChallengeFailure(response.message);
              const isTeraBoxFail = this.isTeraBoxUnsupportedFailure(provenanceUrl, response.message);
              const isSunoFail = this.isSunoUnsupportedFailure(provenanceUrl, response.message);

              if (!options.isResolvedRetry && (isChallengeFail || isTeraBoxFail || isSunoFail)) {
                this.cancellingNativeDownloads.delete(activeRequestId);
                const isTb = isTeraBoxFail || isTeraBoxUrl(provenanceUrl);
                const isSuno = isSunoFail || isSunoUrl(provenanceUrl);
                try {
                  const resolved = isSuno
                    ? await this.resolveSunoMediaUrl(provenanceUrl, activeRequestId)
                    : (isTb
                        ? await this.resolveTeraBoxMediaUrl(provenanceUrl, activeRequestId)
                        : await this.browserResolveDirectMediaUrl(provenanceUrl, activeRequestId));

                  // Suno serves many clips as an encrypted stream with no plain
                  // MP4 anywhere: there is no URL for yt-dlp to fetch, so the
                  // clip is decrypted here and written to disk directly.
                  if (isSuno && resolved?.encrypted) {
                    const encryptedBase = resolved.fileName || `${resolved.clipId}.m4a`;
                    const encryptedTitle = this.sanitizeMediaFileNamePart(resolved.pageTitle || encryptedBase, 120);
                    const encryptedId = this.sanitizeMediaFileNamePart(resolved.fsId || encryptedBase, 60);
                    const encryptedOutputPath = `${downloadFolder}\\${encryptedTitle}${encryptedId ? ` [${encryptedId}]` : ''}.m4a`;

                    await this.appendNativeDownloadLog(
                      activeRequestId,
                      '[suno-resolve] This track has no plain MP4 (video_url empty, audio_url forbidden, encoding 1.0.0). Decrypting it through Suno\'s own playback license endpoint — 3rd method in use.',
                      'warning',
                      'system'
                    );
                    await this.cleanupNativeDownloadJournal(activeRequestId);

                    const written = await this.downloadSunoEncryptedClipToFile(
                      resolved.clipId || resolved.fsId,
                      encryptedOutputPath,
                      activeRequestId
                    ).catch((error) => {
                      throw new Error(`suno-decrypt failed: ${error?.message || error}`);
                    });
                    this.cancellingNativeDownloads.delete(activeRequestId);
                    await this.settleNativeDownloadCompleted(
                      activeRequestId,
                      provenanceUrl,
                      written.filePath,
                      `Suno encrypted clip decrypted (${written.byteLength} bytes)`
                    ).catch((error) => {
                      console.debug('Failed to persist pending auto upload state:', error);
                    });
                    resolve({
                      success: true,
                      filePath: written.filePath,
                      message: 'Suno encrypted clip decrypted',
                    });
                    return;
                  }

                  const mediaBase = resolved.fileName || this.mediaBaseName(resolved.mediaUrl);
                  const titlePart = this.sanitizeMediaFileNamePart(resolved.pageTitle || mediaBase, 120);
                  const idPart = this.sanitizeMediaFileNamePart(resolved.fsId || this.mediaBaseName(resolved.mediaUrl), 60);
                  const resolvedOutputPath = titlePart
                    ? `${downloadFolder}\\${titlePart}${idPart ? ` [${idPart}]` : ''}.%(ext)s`
                    : `${downloadFolder}\\${idPart || `imgvault-${Date.now()}`}.%(ext)s`;

                  const sunoSourceLabel = resolved.sourceKind === 'official_download'
                    ? 'Suno official download'
                    : 'Suno CDN';
                  const methodLabel = isSuno
                    ? `[suno-resolve] Retrying the download with direct media URL (${sunoSourceLabel}) — 2nd method in use.`
                    : (isTb
                        ? '[terabox-resolve] Retrying the download with direct media URL (dlna crack) — 2nd method in use.'
                        : '[browser-resolve] Retrying the download with the direct media URL — 2nd method in use.');

                  await this.appendNativeDownloadLog(
                    activeRequestId,
                    methodLabel,
                    'warning',
                    'system'
                  );
                  // A stale failed journal from the first attempt would let a
                  // reload-time reconcile mis-adopt the failure while the retry
                  // is still running — clear it before restarting.
                  await this.cleanupNativeDownloadJournal(activeRequestId);

                  const retryResponse = await this.handleNativeDownload(resolved.mediaUrl, activeRequestId, format, {
                    isResolvedRetry: true,
                    outputPathOverride: resolvedOutputPath,
                    provenanceUrl,
                  });
                  resolve(retryResponse);
                  return;
                } catch (resolveError) {
                  const fallbackEngine = isSuno ? 'suno-resolve' : (isTb ? 'terabox-resolve' : 'browser-resolve');
                  const resolveMessage = resolveError?.message || `${fallbackEngine} failed`;
                  const failedMessage = isSuno
                    ? `Download failed: yt-dlp has no native extractor for Suno (Liability/Unsupported URL), and the 2nd method (suno-resolve) could not recover: ${resolveMessage}`
                    : (isTb
                        ? `Download failed: yt-dlp has no native extractor for TeraBox (Unsupported URL), and the 2nd method (terabox-resolve) could not recover: ${resolveMessage}`
                        : `Download failed: the site blocked yt-dlp with a browser challenge (HTTP 403), and the 2nd method (browser-resolve) could not recover: ${resolveMessage}`);
                  await this.appendNativeDownloadLog(
                    activeRequestId,
                    response.message || 'Native host download failed',
                    'error',
                    'system'
                  );
                  await this.appendNativeDownloadLog(activeRequestId, `[${fallbackEngine}] Failed: ${resolveMessage}`, 'error', 'system');
                  await this.finishActiveNativeDownload(activeRequestId, {
                    status: 'failed',
                    error: failedMessage,
                    filePath: '',
                    lastMessage: failedMessage,
                  });
                  reject({
                    message: failedMessage,
                    stdout: response.stdout,
                    stderr: response.stderr,
                  });
                  return;
                }
              }

              this.cancellingNativeDownloads.delete(activeRequestId);
              await this.finishActiveNativeDownload(activeRequestId, {
                status: 'failed',
                error: response.message || 'Native host download failed',
                filePath: response.filePath || '',
                lastMessage: this.summarizeNativeDownloadMessage(
                  response.message,
                  'Native host download failed'
                ),
              });
              await this.appendNativeDownloadLog(
                activeRequestId,
                response.message || 'Native host download failed',
                'error',
                'system'
              );
              reject({
                message: this.summarizeNativeDownloadMessage(
                  response.message,
                  'Native host download failed'
                ),
                filePath: response.filePath,
                stdout: response.stdout,
                stderr: response.stderr
              });
            })().catch((error) => {
              reject(error);
            });
          }
          
          this.activeNativeDownloadPorts.delete(activeRequestId);
          port.disconnect();
        });
        
        port.onDisconnect.addListener(() => {
          clearTimeout(timeout);
          if (!responseReceived) {
            (async () => {
              console.error(`❌ [NATIVE] Port disconnected without response`);
              const error = chrome.runtime.lastError;
              const errorMsg = error ? error.message : 'Native host disconnected unexpectedly. Make sure the native host is registered.';
              console.error(`❌ [NATIVE] Error details:`, errorMsg);
              this.activeNativeDownloadPorts.delete(activeRequestId);

              const isMemoryCancelled = this.cancellingNativeDownloads.has(activeRequestId);
              const currentStatus = await this.getActiveNativeDownloadStatus(activeRequestId);
              const isStatusCancelled =
                currentStatus === 'cancelling' || currentStatus === 'cancelled';
              // Only treat the generic Chrome disconnect as cancellation when we
              // actually issued a stop; otherwise it's a real host crash.
              const isUserCancelled = isMemoryCancelled || isStatusCancelled;

              if (isUserCancelled) {
                this.cancellingNativeDownloads.delete(activeRequestId);
                await this.finishActiveNativeDownload(activeRequestId, {
                  status: 'cancelled',
                  error: '',
                  lastMessage: 'Download stopped.',
                });
                await this.appendNativeDownloadLog(
                  activeRequestId,
                  'Download stopped.',
                  'warning',
                  'system'
                );
                // Use a 'Download stopped.' rejection so the HostPage handler
                // can distinguish cancellation from real failure via error.message
                reject(Object.assign(new Error('Download stopped.'), { cancelled: true }));
                return;
              }

              // If the disconnect was the 1 MB overflow but not a user cancellation,
              // surface a more helpful truncated message instead of the generic Chrome string.
              const friendlyMsg = /Error when communicating/i.test(errorMsg)
                ? 'Native host response too large (progress log overflow). The download may still have completed — check the download folder.'
                : errorMsg;

              this.cancellingNativeDownloads.delete(activeRequestId);
              await this.finishActiveNativeDownload(activeRequestId, {
                status: 'failed',
                error: friendlyMsg,
                lastMessage: this.summarizeNativeDownloadMessage(
                  friendlyMsg,
                  'Native host disconnected unexpectedly.'
                ),
              });
              await this.appendNativeDownloadLog(activeRequestId, friendlyMsg, 'error', 'system');
              reject(new Error(friendlyMsg));
            })().catch((disconnectError) => {
              reject(disconnectError);
            });
          }
        });
        
        // Send download request
        try {
          port.postMessage({
            action: 'download',
            url: url,
            output_path: outputPath,
            cookies_data: cookies,
            request_id: activeRequestId,
            format: format,
          });
          // console.log(`✉️ [NATIVE] Message sent to native host:`, {
          //   action: 'download',
          //   url,
          //   output_path: outputPath,
          //   cookies_count: cookies.length,
          //   request_id: activeRequestId,
          // });
        } catch (sendError) {
          console.error(`❌ [NATIVE] Failed to send message:`, sendError);
          clearTimeout(timeout);
          this.activeNativeDownloadPorts.delete(activeRequestId);
          this.finishActiveNativeDownload(activeRequestId, {
            status: 'failed',
            error: 'Failed to send message to native host: ' + sendError.message,
            lastMessage: 'Failed to send message to native host: ' + sendError.message,
          }).catch(() => {});
          reject(new Error('Failed to send message to native host: ' + sendError.message));
        }
      });
    } catch (error) {
      console.error(`❌ [NATIVE] Failed to communicate with native host:`, error);
      throw error;
    }
  }

  async resolveNativeDownloadFolder() {
    const settings = await new Promise((resolve) => {
      chrome.storage.sync.get(['downloadFolder'], (result) => {
        resolve(result);
      });
    });

    const configuredFolder = (settings.downloadFolder || '').trim();
    if (configuredFolder) {
      return configuredFolder;
    }

    const response = await this.handleNativeHostCommand('get_default_video_directory');
    const detectedFolder = (response?.filePath || response?.message || '').trim();

    if (!detectedFolder) {
      throw new Error('Native host did not return a default Videos folder.');
    }

    await chrome.storage.sync.set({ downloadFolder: detectedFolder });
    // console.log(`📁 [NATIVE] Auto-detected default video folder: ${detectedFolder}`);
    return detectedFolder;
  }

  async handleNativeVideoNormalize(data = {}) {
    const { operation, sessionId } = data;
    if (operation === 'start') {
      const id = sessionId || `vault-video-${crypto.randomUUID()}`;
      if (this.nativeVideoPorts.has(id)) throw new Error(`Native video session ${id} already exists.`);
      let port;
      try {
        port = chrome.runtime.connectNative('com.imgvault.nativehost');
      } catch (error) {
        throw new Error(`Native video normalizer unavailable: ${error.message}`);
      }
      this.nativeVideoPorts.set(id, port);
      try {
        return await this.sendNativeVideoPortMessage(id, { action: 'video_normalize_start', request_id: id });
      } catch (error) {
        port.disconnect();
        this.nativeVideoPorts.delete(id);
        throw error;
      }
    }
    if (!sessionId || !this.nativeVideoPorts.has(sessionId)) {
      throw new Error('Native video session is missing or expired.');
    }
    if (operation === 'cleanup') {
      try {
        return await this.sendNativeVideoPortMessage(sessionId, { action: 'video_normalize_cleanup', request_id: sessionId });
      } finally {
        this.nativeVideoPorts.get(sessionId)?.disconnect();
        this.nativeVideoPorts.delete(sessionId);
      }
    }
    const payload = operation === 'chunk'
      ? { action: 'video_normalize_chunk', request_id: sessionId, data: data.data }
      : operation === 'finish'
        ? { action: 'video_normalize_finish', request_id: sessionId, file_name: data.fileName }
        : operation === 'read'
          ? { action: 'video_normalize_read', request_id: sessionId, offset: data.offset, max_bytes: data.maxBytes }
          : null;
    if (!payload) throw new Error(`Unknown native video operation: ${operation}`);
    return this.sendNativeVideoPortMessage(sessionId, payload, operation === 'finish' ? 30 * 60 * 1000 : 120000);
  }

  sendNativeVideoPortMessage(sessionId, payload, timeoutMs = 120000) {
    const port = this.nativeVideoPorts.get(sessionId);
    if (!port) return Promise.reject(new Error('Native video port is not connected.'));
    return new Promise((resolve, reject) => {
      let settled = false;
      const finish = (fn, value) => {
        if (settled) return;
        settled = true;
        clearTimeout(timeout);
        port.onMessage.removeListener(onMessage);
        port.onDisconnect.removeListener(onDisconnect);
        fn(value);
      };
      const onMessage = (response) => response?.success
        ? finish(resolve, response)
        : finish(reject, new Error(response?.message || 'Native video operation failed.'));
      const onDisconnect = () => finish(reject, new Error(chrome.runtime.lastError?.message || 'Native video host disconnected during video normalization.'));
      const timeout = setTimeout(() => finish(reject, new Error(`Native video operation timed out after ${timeoutMs / 1000} seconds.`)), timeoutMs);
      port.onMessage.addListener(onMessage);
      port.onDisconnect.addListener(onDisconnect);
      try { port.postMessage(payload); } catch (error) { finish(reject, error); }
    });
  }

  /**
   * Stream already-finished bytes to the native host, which writes them to
   * disk. Used when the extension itself produced the media (e.g. a Suno clip
   * that had to be decrypted in the service worker) and there is no URL left
   * for yt-dlp to fetch.
   *
   * Chrome drops native messages above 1 MiB, so the payload is sent in
   * 512 KiB chunks (base64 of 512 KiB is ~700 KiB on the wire).
   */
  async handleNativeFileWrite(data = {}) {
    const { operation, sessionId } = data;
    if (operation === 'start') {
      const id = sessionId || `vault-file-${crypto.randomUUID()}`;
      if (this.nativeFilePorts.has(id)) throw new Error(`Native file session ${id} already exists.`);
      let port;
      try {
        port = chrome.runtime.connectNative('com.imgvault.nativehost');
      } catch (error) {
        throw new Error(`Native file writer unavailable: ${error.message}`);
      }
      this.nativeFilePorts.set(id, port);
      try {
        return await this.sendNativeFilePortMessage(id, {
          action: 'file_write_start',
          request_id: id,
          output_path: data.outputPath || '',
        });
      } catch (error) {
        port.disconnect();
        this.nativeFilePorts.delete(id);
        throw error;
      }
    }
    if (!sessionId || !this.nativeFilePorts.has(sessionId)) {
      throw new Error('Native file session is missing or expired.');
    }
    if (operation === 'cleanup') {
      try {
        this.nativeFilePorts.get(sessionId)?.disconnect();
      } finally {
        this.nativeFilePorts.delete(sessionId);
      }
      return { success: true };
    }
    const payload = operation === 'chunk'
      ? { action: 'file_write_chunk', request_id: sessionId, data: data.data }
      : operation === 'finish'
        ? { action: 'file_write_finish', request_id: sessionId }
        : null;
    if (!payload) throw new Error(`Unknown native file operation: ${operation}`);
    return this.sendNativeFilePortMessage(sessionId, payload, 120000);
  }

  sendNativeFilePortMessage(sessionId, payload, timeoutMs = 120000) {
    const port = this.nativeFilePorts.get(sessionId);
    if (!port) return Promise.reject(new Error('Native file port is not connected.'));
    return new Promise((resolve, reject) => {
      let settled = false;
      const finish = (fn, value) => {
        if (settled) return;
        settled = true;
        clearTimeout(timeout);
        port.onMessage.removeListener(onMessage);
        port.onDisconnect.removeListener(onDisconnect);
        fn(value);
      };
      const onMessage = (response) => response?.success
        ? finish(resolve, response)
        : finish(reject, new Error(response?.message || 'Native file operation failed.'));
      const onDisconnect = () => finish(reject, new Error(chrome.runtime.lastError?.message || 'Native host disconnected during the file write.'));
      const timeout = setTimeout(() => finish(reject, new Error(`Native file operation timed out after ${timeoutMs / 1000} seconds.`)), timeoutMs);
      port.onMessage.addListener(onMessage);
      port.onDisconnect.addListener(onDisconnect);
      try { port.postMessage(payload); } catch (error) { finish(reject, error); }
    });
  }

  /**
   * Decrypt a Suno clip that is served as an encrypted stream and write the
   * plaintext .m4a to disk through the native host.
   */
  async downloadSunoEncryptedClipToFile(clipId, outputPath, activeRequestId) {
    const logLine = (text, type = 'info') => this.appendNativeDownloadLog(
      activeRequestId,
      text,
      type,
      'system'
    );

    const authToken = await this.getSunoSessionToken();
    const decrypted = await decryptSunoEncryptedClip(clipId, {
      authToken,
      onProgress: (message) => {
        logLine(`[suno-decrypt] ${message}`);
      },
    });

    const bytes = decrypted.bytes;
    const sessionId = `vault-file-${crypto.randomUUID()}`;
    await this.handleNativeFileWrite({ operation: 'start', sessionId, outputPath });
    try {
      const CHUNK = 512 * 1024;
      for (let offset = 0; offset < bytes.length; offset += CHUNK) {
        const slice = bytes.subarray(offset, Math.min(offset + CHUNK, bytes.length));
        await this.handleNativeFileWrite({
          operation: 'chunk',
          sessionId,
          data: bytesToBase64(slice),
        });
      }
      const finished = await this.handleNativeFileWrite({ operation: 'finish', sessionId });
      return {
        filePath: finished?.filePath || outputPath,
        byteLength: bytes.length,
      };
    } finally {
      await this.handleNativeFileWrite({ operation: 'cleanup', sessionId }).catch(() => {});
    }
  }

  async handleNativeHostCommand(command, data = {}, timeoutMs = 15000) {
    try {
      // console.log(`[NATIVE] Sending host command: ${command}`, data);

      let port;
      try {
        port = chrome.runtime.connectNative('com.imgvault.nativehost');
      } catch (connectError) {
        throw new Error('Failed to connect to native host: ' + connectError.message);
      }

      return new Promise((resolve, reject) => {
        let responseReceived = false;

        const timeout = setTimeout(() => {
          if (!responseReceived) {
            port.disconnect();
            reject(new Error('Timeout waiting for native host response'));
          }
        }, timeoutMs);

        port.onMessage.addListener((response) => {
          responseReceived = true;
          clearTimeout(timeout);

          if (response.success) {
            resolve(response);
          } else {
            reject(new Error(response.message || 'Native host command failed'));
          }

          port.disconnect();
        });

        port.onDisconnect.addListener(() => {
          clearTimeout(timeout);
          if (!responseReceived) {
            const error = chrome.runtime.lastError;
            reject(new Error(error ? error.message : 'Native host disconnected unexpectedly.'));
          }
        });

        try {
          port.postMessage({
            action: command,
            ...data
          });
        } catch (sendError) {
          clearTimeout(timeout);
          reject(new Error('Failed to send message to native host: ' + sendError.message));
        }
      });
    } catch (error) {
      console.error('[NATIVE] Failed to send host command:', error);
      throw error;
    }
  }

  cookieDomainsForUrl(targetUrl = '') {
    const domains = new Set();
    let host = '';

    try {
      host = new URL(targetUrl).hostname.toLowerCase();
    } catch (error) {
      host = '';
    }

    if (host) {
      const labels = host.split('.').filter(Boolean);
      for (let i = 0; i < labels.length - 1; i += 1) {
        domains.add(`.${labels.slice(i).join('.')}`);
      }
    }

    if (!host || /(^|\.)youtube\.com$/.test(host) || host === 'youtu.be') {
      domains.add('.youtube.com');
      domains.add('.google.com');
    }

    return Array.from(domains);
  }

  async getCookiesForYtDlp(targetUrl = '') {
    const domains = this.cookieDomainsForUrl(targetUrl);

    const results = await Promise.all(
      domains.map(async (domain) => {
        try {
          return await chrome.cookies.getAll({ domain });
        } catch (error) {
          return [];
        }
      })
    );

    const allCookies = results.flat();

    return Array.from(
      new Map(
        allCookies.map((cookie) => [
          `${cookie.domain}|${cookie.path}|${cookie.name}|${cookie.storeId ?? ''}`,
          {
            domain: cookie.domain || '',
            host_only: !(cookie.domain || '').startsWith('.'),
            path: cookie.path || '/',
            secure: !!cookie.secure,
            expiration_date:
              typeof cookie.expirationDate === 'number'
                ? Math.floor(cookie.expirationDate)
                : 0,
            name: cookie.name || '',
            value: cookie.value || '',
          },
        ])
      ).values()
    );
  }

  // Cookie sync (extension -> phone app, 2.19.57): push the allowlisted
  // session cookies to the Neon mailbox row, encrypted under the sync key.
  // No key / no Neon = silent no-op from pushCookieSync; a bad stored key
  // or a Neon/encrypt failure throws loudly to the caller.
  async pushCookieSyncNow() {
    const stored = await chrome.storage.local.get([COOKIE_SYNC_KEY_STORAGE_KEY]);
    const keyB64Url = stored?.[COOKIE_SYNC_KEY_STORAGE_KEY];
    if (!keyB64Url) {
      console.log('[cookie-sync] skipped: no sync key set.');
      return { status: 'skipped', reason: 'no-sync-key' };
    }
    const keyBytes = parseSyncKey(keyB64Url);
    return pushCookieSync(this.storage, keyBytes, {
      getCookiesForYtDlp: (url) => this.getCookiesForYtDlp(url),
    });
  }

  // One login changes many cookies at once — coalesce them into a single
  // push ~60s after the last change instead of a storm.
  scheduleCookieSyncPush() {
    if (this.cookieSyncDebounceTimer) return;
    this.cookieSyncDebounceTimer = setTimeout(async () => {
      this.cookieSyncDebounceTimer = null;
      try {
        await this.pushCookieSyncNow();
      } catch (error) {
        console.error('[cookie-sync] debounced push failed:', error.message);
      }
    }, COOKIE_SYNC_DEBOUNCE_MS);
  }

  async setupCookieSyncAlarm() {
    try {
      if (!chrome.alarms?.create) return;
      await chrome.alarms.create(COOKIE_SYNC_ALARM_NAME, { periodInMinutes: 24 * 60 });
    } catch (error) {
      console.error('[cookie-sync] failed to create daily alarm:', error.message);
    }
  }

  async getCookieSyncStatus() {
    const stored = await chrome.storage.local.get([
      COOKIE_SYNC_KEY_STORAGE_KEY,
      COOKIE_SYNC_LAST_PUSH_AT_KEY,
      COOKIE_SYNC_LAST_PUSH_COUNT_KEY,
      COOKIE_SYNC_LAST_PUSH_STATUS_KEY,
      COOKIE_SYNC_PUSHES_TODAY_KEY,
      COOKIE_SYNC_LAST_SKIP_KEY,
    ]);
    // The daily counter belongs to its UTC day — a stale day reads as 0.
    const today = new Date().toISOString().slice(0, 10);
    const pushesTodayRaw = stored?.[COOKIE_SYNC_PUSHES_TODAY_KEY];
    const lastSkip = stored?.[COOKIE_SYNC_LAST_SKIP_KEY] || null;
    return {
      hasKey: Boolean(stored?.[COOKIE_SYNC_KEY_STORAGE_KEY]),
      lastPushAt: stored?.[COOKIE_SYNC_LAST_PUSH_AT_KEY] || null,
      lastPushCount: typeof stored?.[COOKIE_SYNC_LAST_PUSH_COUNT_KEY] === 'number'
        ? stored[COOKIE_SYNC_LAST_PUSH_COUNT_KEY]
        : null,
      lastPushStatus: stored?.[COOKIE_SYNC_LAST_PUSH_STATUS_KEY] || null,
      pushesToday: pushesTodayRaw?.day === today ? pushesTodayRaw.count || 0 : 0,
      lastSkipAt: lastSkip?.at || null,
      lastSkipReason: lastSkip?.reason || null,
    };
  }

  async fetchImage(imageUrl, signal, pageUrl = '') {
    if (imageUrl instanceof Blob) {
      return imageUrl;
    }

    if (typeof imageUrl !== 'string') {
      throw new Error('Unsupported media source. Please reload the file and try again.');
    }

    // Never let a fetch hang the retry/upload pipeline indefinitely.
    const effectiveSignal = signal || AbortSignal.timeout(60000);

    if (imageUrl.startsWith('data:')) {
      const response = await fetch(imageUrl, { signal: effectiveSignal });
      return response.blob();
    } else {
      let fetchOptions = { signal: effectiveSignal };
      try {
        const parsed = new URL(imageUrl);
        const isPixivCdn = /(^|\.)pximg\.net$/i.test(parsed.hostname);
        
        if (isPixivCdn) {
          // declarativeNetRequest handles the Referer header automatically for pximg.net
          // Just ensure credentials are included if needed
          fetchOptions = {
            ...fetchOptions,
            credentials: 'include',
          };
        } else if (typeof pageUrl === 'string' && /^https?:\/\//i.test(pageUrl)) {
          fetchOptions = {
            ...fetchOptions,
            referrer: pageUrl,
            referrerPolicy: 'no-referrer-when-downgrade',
          };
        }
      } catch (_) {
        // Keep default fetch options when URL parsing fails.
      }

      const response = await fetch(imageUrl, fetchOptions);
      if (!response.ok) {
        throw new Error('Failed to fetch image: HTTP ' + response.status);
      }
      return response.blob();
    }
  }

  async fetchImageAsDataUrl(imageUrl, pageUrl = '') {
    const blob = await this.fetchImage(imageUrl, undefined, pageUrl);
    const buffer = await blob.arrayBuffer();
    const bytes = new Uint8Array(buffer);
    const chunkSize = 0x8000;
    let binary = '';

    for (let i = 0; i < bytes.length; i += chunkSize) {
      binary += String.fromCharCode(...bytes.subarray(i, i + chunkSize));
    }

    return `data:${blob.type || 'image/png'};base64,${btoa(binary)}`;
  }

  /**
   * Extract filename from data
   * @param {ImageData} data - Image data
   * @returns {string} Filename
   */
  extractFileName(data) {
    let fileName = data.fileName || '';
    
    if (!fileName && data.imageUrl && !data.imageUrl.startsWith('data:')) {
      try {
        const urlPath = new URL(data.imageUrl).pathname;
        fileName = urlPath.split('/').pop().split('?')[0] || '';
      } catch (e) {
        // console.log('Could not extract filename from URL:', e);
      }
    }
    
    return fileName;
  }

  /**
   * Extract metadata only without uploading
   * @param {string} imageUrl - Image data URL
   * @param {string} pageUrl - Page URL
   * @param {string} fileName - File name
   * @param {string} fileMimeType - MIME type from File object
   * @param {number} fileLastModified - lastModified timestamp from File object
   * @returns {Promise<Object>} Metadata object
   */
  async extractMetadataOnly(imageUrl, pageUrl, fileName, fileMimeType, fileLastModified) {
    try {
      // console.log('🔍 Extracting metadata only...');
      
      // Fetch image with host-aware fetch logic (important for pximg/pixiv hotlink rules)
      const imageBlob = await this.fetchImage(imageUrl, undefined, pageUrl);
      
      // Extract metadata using duplicate detector
      const metadata = await this.duplicateDetector.extractMetadata(
        imageBlob,
        imageUrl,
        pageUrl
      );
      
      // Compute file type (prefer File object, verify against EXIF if present)
      const exifFileType = metadata.exifMetadata?.MIMEType || metadata.exifMetadata?.FileType;
      let fileType = fileMimeType || imageBlob.type;
      let fileTypeSource = '';
      
      if (!fileMimeType && !exifFileType) {
        // No File object, no EXIF - use blob type (web image)
        fileTypeSource = 'Blob type (web image)';
      } else if (!fileMimeType && exifFileType) {
        // No File object but EXIF available - use EXIF (web image with metadata)
        fileType = exifFileType;
        fileTypeSource = 'EXIF (web image)';
      } else if (fileMimeType && !exifFileType) {
        // File object but no EXIF
        fileTypeSource = 'File object';
      } else {
        // Both File object and EXIF available
        if (exifFileType !== fileType) {
          console.warn(`⚠️ File type mismatch! File: ${fileType}, EXIF: ${exifFileType}`);
          fileTypeSource = `File object (verified with EXIF: ${exifFileType})`;
        } else {
          fileTypeSource = 'File object (verified with EXIF ✓)';
        }
      }
      
      // Compute creation date (prefer EXIF, fallback to OS lastModified)
      const exifDate = metadata.exifMetadata?.DateTimeOriginal || 
                       metadata.exifMetadata?.DateTime || 
                       metadata.exifMetadata?.CreateDate;
      let creationDate = null;
      let creationDateSource = '';
      
      if (exifDate) {
        creationDate = new Date(exifDate).toISOString();
        creationDateSource = 'EXIF (DateTimeOriginal)';
      } else if (fileLastModified) {
        creationDate = new Date(fileLastModified).toISOString();
        creationDateSource = 'OS lastModified (fallback)';
      } else {
        // No EXIF date, no file date - use current timestamp
        creationDate = new Date().toISOString();
        creationDateSource = 'Current timestamp (no metadata available)';
      }
      
      // console.log('✅ Metadata extracted:', metadata);
      // console.log('📋 File Type:', fileType, '(', fileTypeSource, ')');
      // console.log('📅 Creation Date:', creationDate, '(', creationDateSource, ')');
      
      return {
        ...metadata,
        fileType,
        fileTypeSource,
        creationDate,
        creationDateSource
      };
    } catch (error) {
      console.error('❌ Metadata extraction failed:', error);
      throw error;
    }
  }

  /**
   * Build duplicate error with details
   * @param {Object} duplicateCheck - Duplicate check result
   * @returns {Error} Error with duplicate details
   */
  buildDuplicateError(duplicateCheck) {
    const totalMatches = duplicateCheck.allMatches?.length || 0;
    let errorMsg = `Duplicate image detected! (${totalMatches} unique item${totalMatches !== 1 ? 's' : ''} found)\n\n`;
    let duplicateData = null;
    
    if (totalMatches > 0) {
      errorMsg += 'Matches:\n';
      duplicateCheck.allMatches.slice(0, 5).forEach((match, i) => {
        const matchTypes = match.matchTypes || [match.matchType || 'unknown'];
        const labels = [];
        if (matchTypes.includes('exact')) labels.push('exact file');
        if (matchTypes.includes('context')) labels.push('same source');
        if (matchTypes.includes('visual')) {
          const strength = match.visualStrength || 'likely';
          labels.push(`${strength} visual`);
        }

        const location = match._isTrash ? 'in trash' : 'in gallery';
        const title = match.pageTitle ? ` - ${match.pageTitle}` : '';
        errorMsg += `  ${i + 1}. ${labels.join(', ')} (${location})${title}\n`;

        if (match.matchTypes?.includes('visual')) {
          const similarity = match.similarity || '0';
          const matchCount = match.matchCount || 0;
          const hashResults = match.hashResults || {};
          const matchedHashes = [];
          if (hashResults.pHash?.match) matchedHashes.push('pHash');
          if (hashResults.aHash?.match) matchedHashes.push('aHash');
          if (hashResults.dHash?.match) matchedHashes.push('dHash');
          errorMsg += `     Visual: ${similarity}% similar (${matchCount}/3 hashes: ${matchedHashes.join(', ') || 'unknown'})\n`;
        }
      });

      if (duplicateCheck.allMatches.length > 5) {
        errorMsg += `  ... and ${duplicateCheck.allMatches.length - 5} more\n`;
      }
      
      duplicateData = duplicateCheck.exactMatch || duplicateCheck.contextMatch || duplicateCheck.visualMatch;
    } else {
      // Fallback to old behavior if allMatches is not available
      if (duplicateCheck.contextMatch) {
        errorMsg += '✗ Same image from same page already exists';
        duplicateData = duplicateCheck.contextMatch;
      } else if (duplicateCheck.exactMatch) {
        errorMsg += '✗ Identical file already exists (SHA-256 match)';
        duplicateData = duplicateCheck.exactMatch;
      } else if (duplicateCheck.visualMatch) {
        const similarity = duplicateCheck.visualMatch.similarity || '0';
        const matchCount = duplicateCheck.visualMatch.matchCount || 0;
        const hashResults = duplicateCheck.visualMatch.hashResults || {};
        
        const matchedHashes = [];
        if (hashResults.pHash?.match) matchedHashes.push('pHash');
        if (hashResults.aHash?.match) matchedHashes.push('aHash');
        if (hashResults.dHash?.match) matchedHashes.push('dHash');
        
        const matchedHashesStr = matchedHashes.length > 0 ? matchedHashes.join(', ') : 'unknown';
        errorMsg += `✗ Visually similar image found (${similarity}% similar, ${matchCount}/3 hashes matched: ${matchedHashesStr})`;
        duplicateData = duplicateCheck.visualMatch;
      }
    }
    
    const error = new Error(errorMsg);
    error.duplicate = duplicateData;
    error.allDuplicates = duplicateCheck.allMatches;  // Include all matches
    return error;
  }

  async saveUploadedVideo(data) {
    const fileName = this.extractFileName(data);

    let cleanSourceImageUrl = data.originalSourceUrl || data.imageUrl;
    if (cleanSourceImageUrl && cleanSourceImageUrl.startsWith('data:')) {
      cleanSourceImageUrl = '';
    }

    let creationDate = null;
    let creationDateSource = '';

    if (data.fileLastModified) {
      creationDate = new Date(data.fileLastModified).toISOString();
      creationDateSource = 'OS lastModified';
    } else {
      creationDate = new Date().toISOString();
      creationDateSource = 'Current timestamp (no metadata available)';
    }

    let videoMetadata = {
      sourceImageUrl: cleanSourceImageUrl,
      sourcePageUrl: data.pageUrl,
      pageTitle: data.pageTitle,
      fileName,
      fileSize: data.fileSize || 0,
      fileType: data.fileType || data.fileMimeType || '',
      fileTypeSource: data.fileTypeSource || 'File object',
      creationDate,
      creationDateSource,
      sha256: data.sha256 || '',
      duration: Number.isFinite(data.duration) ? data.duration : null,
      width: Number.isFinite(data.width) ? data.width : null,
      height: Number.isFinite(data.height) ? data.height : null,
      tags: data.tags || [],
      description: data.description || '',
      collectionId: data.collectionId || null,
      // songs ride the video hosts, so they keep the video link fields -
      // only the kind flags differ
      isVideo: !data.isAudio,
      ...(data.isAudio ? { isAudio: true, kind: 'audio' } : { kind: 'video' }),
    };

    const uploadResults = data.videoUploadResults || {
      ...(data.filemoonResult ? { filemoon: data.filemoonResult } : {}),
      ...(data.udropResult ? { udrop: data.udropResult } : {}),
      ...(data.teraboxResult ? { terabox: data.teraboxResult } : {}),
    };

    for (const [providerKey, result] of Object.entries(uploadResults)) {
      videoMetadata = mergeVideoProviderResult(videoMetadata, providerKey, result);
    }

    // The page passes its per-host failures along (videoUploadErrors) — a
    // filemoon duration rejection is permanent for this file, so flag it
    // now instead of leaving a no-url gap for the resolve page to find.
    if (findFilemoonTooLongError(data.videoUploadErrors)) {
      videoMetadata.extraMetadata = withHostUnsupportedFlag(
        videoMetadata.extraMetadata,
        'filemoon',
        { reason: FILEMOON_TOO_LONG_REASON, durationSeconds: data.duration }
      );
    }

    await this.updateStatusWithLog('Saving video metadata...');
    // Sanitize data for Neon database compatibility
    const sanitizedVideoMetadata = sanitizeForNeon(videoMetadata);

    const savedId = await this.storage.saveImage(sanitizedVideoMetadata);
    await this.appendUploadLog(`[SAVE VIDEO] Video metadata size: ${JSON.stringify(videoMetadata).length} bytes`);
    await this.appendUploadLog(`[SAVE VIDEO] Saved successfully with ID: ${savedId}`, 'success');
    await this.updateStatusWithLog('Video saved successfully!', 'success');

    return {
      id: savedId,
      ...videoMetadata
    };
  }

  // DB-first video upload: create the item BEFORE uploading so that even if
  // the browser/tab dies mid-upload (or the save step is interrupted), the
  // item already exists in the DB and a half-finished file on the host can be
  // recovered via the resolve page instead of showing up as a ghost orphan.
  // Mark it pendingUpload so the resolve page can offer to link orphaned host
  // files to it. finalizeUploadedVideo() fills in the host links afterwards.
  async createPendingUpload(data) {
    const fileName = this.extractFileName(data);

    if (!data.ignoreDuplicates && !data.ignoreDuplicate) {
      const videoDuplicate = await this.storage.findSavedVideoDuplicate({
        sourcePageUrl: data.pageUrl,
        sourceImageUrl: data.originalSourceUrl || data.imageUrl,
        fileName,
        fileSize: data.fileSize || 0,
        sha256: data.sha256 || '',
      });
      if (videoDuplicate) {
        const error = new Error(`Duplicate video detected: ${videoDuplicate.matchReason || 'same saved video'}`);
        error.duplicate = videoDuplicate;
        error.allDuplicates = [videoDuplicate];
        throw error;
      }
    }

    let cleanSourceImageUrl = data.originalSourceUrl || data.imageUrl;
    if (cleanSourceImageUrl && cleanSourceImageUrl.startsWith('data:')) {
      cleanSourceImageUrl = '';
    }

    const videoMetadata = {
      sourceImageUrl: cleanSourceImageUrl,
      sourcePageUrl: data.pageUrl,
      pageTitle: data.pageTitle,
      fileName,
      fileSize: data.fileSize || 0,
      fileType: data.fileType || data.fileMimeType || '',
      fileTypeSource: data.fileTypeSource || 'File object',
      sha256: data.sha256 || '',
      duration: Number.isFinite(data.duration) ? data.duration : null,
      width: Number.isFinite(data.width) ? data.width : null,
      height: Number.isFinite(data.height) ? data.height : null,
      tags: data.tags || [],
      description: data.description || '',
      collectionId: data.collectionId || null,
      // songs ride the video hosts, so they keep the video link fields -
      // only the kind flags differ
      isVideo: !data.isAudio,
      ...(data.isAudio ? { isAudio: true, kind: 'audio' } : { kind: 'video' }),
      extraMetadata: {
        pendingUpload: true,
        pendingUploadStartedAt: new Date().toISOString(),
        pendingUploadFileName: fileName || '',
      },
    };

    const sanitized = sanitizeForNeon(videoMetadata);
    const savedId = await this.storage.saveImage(sanitized);
    await this.appendUploadLog(`[PENDING UPLOAD] Reserved DB item ${savedId} before upload.`);
    return { id: savedId };
  }

  // Update an item created by createPendingUpload with the real host links
  // once the upload finishes. Also used by the resolve page to adopt an orphan
  // host file into a pending item (linkProviderFileToItem-style recovery).
  async finalizeUploadedVideo(data) {
    const { id, videoUploadResults } = data || {};
    if (!id) throw new Error('finalizeUploadedVideo requires an item id');

    const current = await this.storage.getImageById(id);
    if (!current) throw new Error(`Item ${id} not found`);

    const results = videoUploadResults || {
      ...(data.filemoonResult ? { filemoon: data.filemoonResult } : {}),
      ...(data.udropResult ? { udrop: data.udropResult } : {}),
      ...(data.teraboxResult ? { terabox: data.teraboxResult } : {}),
    };

    let merged = { ...current };
    if (data?.sha256 && !merged.sha256) {
      merged.sha256 = data.sha256;
    }
    for (const [providerKey, result] of Object.entries(results)) {
      merged = mergeVideoProviderResult(merged, providerKey, result);
    }

    let extraMetadata = withoutPendingUploadFlags(
      merged.extraMetadata && typeof merged.extraMetadata === 'object' ? merged.extraMetadata : {}
    );
    // The row mirrors every extra key top-level as well, so the mirrored copy
    // has to go too - otherwise the payload builder merges the stale mirror
    // back over the cleaned extra copy and the flag survives finalisation.
    // A surviving flag is not cosmetic: the resolve page matches an orphaned
    // host file to a pending row BY NAME, so a finished item that still says
    // "pending" offers to "recover" a file that is already linked.
    for (const key of PENDING_UPLOAD_EXTRA_KEYS) {
      delete merged[key];
    }

    // Same as saveUploadedVideo: a filemoon duration rejection in the
    // page's error list flags the item now, at upload time.
    if (findFilemoonTooLongError(data.videoUploadErrors)) {
      extraMetadata = withHostUnsupportedFlag(extraMetadata, 'filemoon', {
        reason: FILEMOON_TOO_LONG_REASON,
        durationSeconds: current.duration,
      });
    }

    await this.storage.updateImage(
      id,
      {
        ...merged,
        extraMetadata,
      },
      { extraMetadataDeletes: PENDING_UPLOAD_EXTRA_KEYS }
    );

    await this.appendUploadLog(`[FINALIZE UPLOAD] Linked host URLs to item ${id}.`, 'success');
    return { id, ...merged, extraMetadata };
  }

  async handleFetchFile({ mediaId, url }) {
    let configJson = null;
    let extraMetadata = null;

    // Load config from DB if mediaId is available
    if (mediaId) {
      try {
        const sql = this.storage.ensureNeonReady?.();
        if (sql) {
          const rows = await sql`SELECT config_json, extra_metadata FROM public.media_items WHERE id = ${mediaId} AND (config_json IS NOT NULL OR extra_metadata IS NOT NULL) LIMIT 1`;
          if (rows?.[0]?.config_json) {
            configJson = typeof rows[0].config_json === 'string' ? JSON.parse(rows[0].config_json) : rows[0].config_json;
          }
          if (rows?.[0]?.extra_metadata) {
            extraMetadata = typeof rows[0].extra_metadata === 'string' ? JSON.parse(rows[0].extra_metadata) : rows[0].extra_metadata;
          }
        }
      } catch (e) {
        console.warn('[Fetcher] Failed to load config_json:', e.message);
      }
    }

    // Try IndexedDB cache first (for scene files cached during upload).
    if (mediaId) {
      try {
        const { getCachedSceneFiles } = await import('../utils/sceneFileCache.js');
        const cached = await getCachedSceneFiles(mediaId);
        if (cached?.spzBytes) {
          console.log('[Fetcher] Cache hit for', mediaId, 'spz:', cached.spzBytes.byteLength, 'tex:', cached.textureBytes?.byteLength);
          return {
            spzBuffer: Array.from(new Uint8Array(cached.spzBytes)),
            textureBuffer: cached.textureBytes ? Array.from(new Uint8Array(cached.textureBytes)) : null,
            configJson,
            fromCache: true,
          };
        }
      } catch (e) {
        console.warn('[Fetcher] Cache read failed:', e.message);
      }
    }

    // Fallback: if spzUrl empty, try videoHosts.terabox/udrop (3D via Terabox single-file path saves there)
    if (!url && mediaId) {
      try {
        const fetchedItem = await this.storage.getImageById(mediaId);
        const vHosts = fetchedItem?.extraMetadata?.videoHosts || fetchedItem?.videoHosts || {};
        const tb = vHosts?.terabox || {};
        const ud = vHosts?.udrop || {};
        url = tb.directUrl || tb.watchUrl || ud.directUrl || ud.watchUrl || fetchedItem?.teraboxDirectUrl || fetchedItem?.teraboxWatchUrl || fetchedItem?.udropDirectUrl || fetchedItem?.udropWatchUrl || fetchedItem?.spzUrl || '';
        if (url) console.log('[Fetcher] Fallback to videoHosts/spzUrl for', mediaId, url.slice(0,80));
      } catch {}
    }

    // Fallback: fetch from URL (service worker has no CORS restrictions).
    if (!url) throw new Error('No URL and no cached data available');
    let fetchUrl = url;

    // UDrop /file/{code} URLs 302-redirect straight to the .spz bytes (2026-10-13) — there
    // is no share-page HTML to parse anymore. The old parse read the ENTIRE redirected 30MB
    // file as text (194s), failed to match `url='...'` against binary, then the primary
    // fetch below re-downloaded the same 30MB: two full downloads exceeded Chrome's ~5-min
    // MV3 message channel and the viewer hung at "Fetching scene data...". The primary
    // fetch follows the 302 in one download — no parse needed.

    // Try primary URL first
    let primaryFailed = false;
    try {
      const resp = await fetch(fetchUrl);
      if (resp.ok) {
        const buffer = await resp.arrayBuffer();
        console.log('[Fetcher] Fetched', buffer.byteLength, 'bytes from', fetchUrl.substring(0, 80));
        return { buffer: Array.from(new Uint8Array(buffer)), configJson, contentType: resp.headers.get('content-type') || '' };
      }
      primaryFailed = true;
      console.warn('[Fetcher] Primary URL returned', resp.status, resp.statusText, fetchUrl.substring(0, 80));
    } catch (e) {
      primaryFailed = true;
      console.warn('[Fetcher] Primary URL network error:', e.message, fetchUrl.substring(0, 80));
    }

    if (primaryFailed) {
      // Try fallback URLs from extraMetadata for scene files
      if (extraMetadata?.sceneSpzWatchUrl) {
        console.log('[Fetcher] Trying watch URL:', extraMetadata.sceneSpzWatchUrl);
        try {
          const watchResp = await fetch(extraMetadata.sceneSpzWatchUrl);
          if (watchResp.ok) {
            const buffer = await watchResp.arrayBuffer();
            console.log('[Fetcher] Fetched from watch URL', buffer.byteLength, 'bytes');
            return { buffer: Array.from(new Uint8Array(buffer)), configJson, contentType: watchResp.headers.get('content-type') || '' };
          }
          console.warn('[Fetcher] Watch URL failed:', watchResp.status, watchResp.statusText);
        } catch (e) {
          console.warn('[Fetcher] Watch URL network error:', e.message);
        }
      }
      if (extraMetadata?.sceneSpzShortUrl) {
        console.log('[Fetcher] Trying short URL:', extraMetadata.sceneSpzShortUrl);
        try {
          const shortResp = await fetch(extraMetadata.sceneSpzShortUrl);
          if (shortResp.ok) {
            const buffer = await shortResp.arrayBuffer();
            console.log('[Fetcher] Fetched from short URL', buffer.byteLength, 'bytes');
            return { buffer: Array.from(new Uint8Array(buffer)), configJson, contentType: shortResp.headers.get('content-type') || '' };
          }
          console.warn('[Fetcher] Short URL failed:', shortResp.status, shortResp.statusText);
        } catch (e) {
          console.warn('[Fetcher] Short URL network error:', e.message);
        }
      }
      // Try regenerating a fresh direct URL via UDrop API if we have the fileId
      let fileId = extraMetadata?.sceneSpzFileId;
      // For old scenes: extract fileId from the udrop.com/file/{code}/... URL pattern
      if (!fileId && url?.includes('udrop.com/file/')) {
        const codeMatch = url.match(/udrop\.com\/file\/([^/]+)/i);
        if (codeMatch?.[1]) {
          fileId = codeMatch[1];
          console.log('[Fetcher] Extracted fileId from udrop URL:', fileId);
        }
      }
      if (fileId) {
        console.log('[Fetcher] Trying UDrop API regeneration for fileId:', fileId);
        const freshUrl = await this.regenerateUdropDirectUrl(fileId);
        if (freshUrl) {
          try {
            const freshResp = await fetch(freshUrl);
            if (freshResp.ok) {
              const buffer = await freshResp.arrayBuffer();
              console.log('[Fetcher] Fetched from regenerated URL', buffer.byteLength, 'bytes');
              return { buffer: Array.from(new Uint8Array(buffer)), configJson, contentType: freshResp.headers.get('content-type') || '' };
            }
            console.warn('[Fetcher] Regenerated URL failed:', freshResp.status, freshResp.statusText);
          } catch (e) {
            console.warn('[Fetcher] Regenerated URL network error:', e.message);
          }
        }
      }
      throw new Error(`All fetch attempts failed for ${fetchUrl.substring(0, 80)}`);
    }
  }

  async getSceneDirectUrl({ mediaId, url }) {
    let fetchUrl = url;
    if (!fetchUrl && mediaId) {
      try {
        const fetchedItem = await this.storage.getImageById(mediaId);
        const vHosts = fetchedItem?.extraMetadata?.videoHosts || fetchedItem?.videoHosts || {};
        const tb = vHosts?.terabox || {};
        const ud = vHosts?.udrop || {};
        fetchUrl = tb.directUrl || tb.watchUrl || ud.directUrl || ud.watchUrl || fetchedItem?.teraboxDirectUrl || fetchedItem?.teraboxWatchUrl || fetchedItem?.udropDirectUrl || fetchedItem?.udropWatchUrl || fetchedItem?.spzUrl || '';
        if (fetchUrl) console.log('[getSceneDirectUrl] Fallback to videoHosts/spzUrl for', mediaId, fetchUrl.slice(0,80));
      } catch {}
    }
    if (!fetchUrl) throw new Error('No URL and no cached data available');
    // UDrop: NO URL refresh. `GET /file/{code}` 302-redirects to the bytes with a token
    // minted per request (verified 200 application/octet-stream, 30,361,257 bytes, 585ms,
    // cookies irrelevant), so /file/ share links never go stale. The old refresh broke the
    // scene viewer two ways (2026-10-13): api/v2/file/download now returns download_urls
    // that 404 on fetch (tested with credentials include AND omit, both 404), and the
    // share-page parse fetched the .spz through a redirect-to-binary so `url='...'` never
    // matched — a wasted full-file text download whose result was discarded. All 7 scene
    // rows store /file/ links (DB-verified 2026-10-13).
    // Terabox dlinks expire in 8h / single-use - refresh via fileId (covers Fix'd scenes where fileId lives in sceneFiles, not videoHosts) (2.12.68)
    if (fetchUrl.includes('terabox.com') && mediaId) {
      try {
        const fetchedItem = await this.storage.getImageById(mediaId);
        const vHosts = fetchedItem?.extraMetadata?.videoHosts || fetchedItem?.videoHosts || {};
        const tb = vHosts?.terabox || {};
        const sceneFiles = fetchedItem?.extraMetadata?.sceneFiles || {};
        const tbScene = sceneFiles?.terabox?.spz || {};
        const fileId = tb.fileId || tb.filecode || tbScene.fileId || fetchedItem?.teraboxFileId || fetchedItem?.extraMetadata?.sceneSpzFileId || '';
        const filename = tb.filename || tbScene.filename || fetchedItem?.fileName || '';
        if (fileId) {
          const settings = await this.getMergedVideoHostSettings().catch(() => ({}));
          const cookie = settings?.teraboxCookie || '';
          // Try to get fresh dlink - cookie may be auto-read from browser session via TeraBoxUploader
          let fresh = null;
          try {
            fresh = await resolveTeraBoxPlaybackUrl(cookie, fileId, filename);
          } catch {}
          if (fresh && fresh !== fetchUrl) {
            console.log('[getSceneDirectUrl] Refreshed Terabox dlink for', mediaId);
            fetchUrl = fresh;
          }
        }
      } catch (e) {
        console.warn('[getSceneDirectUrl] Terabox refresh failed:', e.message);
      }
    }
    return fetchUrl;
  }

  async getSceneConfig({ mediaId }) {
    if (!mediaId) return null;
    try {
      const sql = this.storage.ensureNeonReady?.();
      if (sql) {
        const rows = await sql`SELECT config_json FROM public.media_items WHERE id = ${mediaId} LIMIT 1`;
        if (rows?.[0]?.config_json) {
          const v = rows[0].config_json;
          return typeof v === 'string' ? JSON.parse(v) : v;
        }
      }
    } catch {}
    try {
      const item = await this.storage.getImageById(mediaId);
      const raw = item?.configJson || item?.extraMetadata?.configJson || item?.extraMetadata?.sceneConfig || item?.extraMetadata?.config_json;
      if (raw) return typeof raw === 'string' ? JSON.parse(raw) : raw;
    } catch {}
    return null;
  }

  async handleSceneUpload(data) {
    try {
      await chrome.storage.local.set({ uploadStatusLogs: [] });
      
      const settings = await this.getMergedVideoHostSettings();
      const udropService = getConfiguredVideoUploadServices(settings).find(s => s.key === 'udrop');
      
      if (!udropService) {
        throw new Error('UDrop is not configured. Please set UDrop API keys in settings.');
      }

      // Reconstruct Blobs from plain arrays (ArrayBuffers get zeroed in MV3 messaging)
      const spzBlob = new Blob([new Uint8Array(data.spzArray)], { type: 'application/octet-stream' });
      const textureBlob = new Blob([new Uint8Array(data.textureArray)], { type: data.textureMimeType || 'image/webp' });

      if (spzBlob.size <= 0) {
        throw new Error('SPZ file is empty.');
      }
      if (textureBlob.size <= 0) {
        throw new Error('Texture file is empty.');
      }

      await this.updateStatusWithLog('☁️ Uploading SPZ to UDrop...');
      console.log('📦 [SCENE] UDrop keys present:', Boolean(settings.udropKey1 && settings.udropKey2), 'key1 length:', settings.udropKey1?.length, 'key2 length:', settings.udropKey2?.length);
      const uploader = new UDropUploader();
      const spzResult = await uploader.upload(
        spzBlob,
        settings.udropKey1,
        settings.udropKey2,
        data.spzFileName || 'scene.spz'
      );
      await this.appendUploadLog(`SPZ uploaded: ${spzResult.url}`);

      await this.updateStatusWithLog('☁️ Uploading texture to UDrop...');
      const textureResult = await uploader.upload(
        textureBlob,
        settings.udropKey1,
        settings.udropKey2,
        data.textureFileName || 'texture.webp'
      );
      await this.appendUploadLog(`Texture uploaded: ${textureResult.url}`);

      await this.updateStatusWithLog('💾 Saving scene to database...');

      let creationDate = null;
      let creationDateSource = '';
      if (data.fileLastModified) {
        creationDate = new Date(data.fileLastModified).toISOString();
        creationDateSource = 'OS lastModified';
      } else {
        creationDate = new Date().toISOString();
        creationDateSource = 'Current timestamp';
      }

      const sceneMetadata = {
        kind: 'scene',
        pageTitle: data.pageTitle || '',
        description: data.description || '',
        tags: data.tags || [],
        collectionId: data.collectionId || null,
        sourcePageUrl: data.pageUrl || '',
        fileName: data.spzFileName || 'scene.spz',
        fileSize: data.spzFileSize || spzBlob.size,
        fileType: 'application/octet-stream',
        fileTypeSource: 'File object',
        creationDate,
        creationDateSource,
        spzUrl: spzResult.url,
        spzFileSize: data.spzFileSize || spzBlob.size,
        textureUrl: textureResult.url,
        textureFileSize: data.textureFileSize || textureBlob.size,
        configJson: data.sceneConfig ? JSON.stringify(flattenSceneConfig(data.sceneConfig)) : null,
        extraMetadata: {
          sceneSpzFileId: spzResult.fileId || '',
          sceneSpzWatchUrl: spzResult.watchUrl || '',
          sceneSpzShortUrl: spzResult.shortUrl || '',
          sceneTextureFileId: textureResult.fileId || '',
          sceneTextureWatchUrl: textureResult.watchUrl || '',
        },
      };

      const savedId = await this.storage.saveImage(sceneMetadata);

      // Cache file bytes in IndexedDB so the viewer doesn't depend on UDrop URLs
      try {
        const { cacheSceneFiles } = await import('../utils/sceneFileCache.js');
        await cacheSceneFiles(savedId, {
          spzBytes: await spzBlob.arrayBuffer(),
          textureBytes: await textureBlob.arrayBuffer(),
        });
        await this.appendUploadLog('Scene files cached in IndexedDB');
      } catch (e) {
        console.warn('[Scene] Failed to cache files:', e.message);
      }

      await this.updateStatusWithLog('✅ 3D Scene saved successfully!', 'success');

      return {
        id: savedId,
        ...sceneMetadata,
      };
    } catch (error) {
      await this.updateStatusWithLog(`❌ Scene upload failed: ${error.message}`, 'error');
      throw error;
    }
  }

  async regenerateUdropDirectUrl(fileId) {
    try {
      const settings = await this.getMergedVideoHostSettings();
      if (!settings.udropKey1 || !settings.udropKey2) {
        console.warn('[Fetcher] Cannot regenerate UDrop URL: keys not configured');
        return null;
      }
      const uploader = new UDropUploader();
      const auth = await uploader.authorize(settings.udropKey1, settings.udropKey2);
      const formData = new FormData();
      formData.append('access_token', auth.access_token);
      formData.append('account_id', auth.account_id);
      formData.append('file_id', fileId);
      const resp = await fetch('https://www.udrop.com/api/v2/file/download', {
        method: 'POST',
        body: formData,
      });
      if (!resp.ok) return null;
      const result = await resp.json();
      if (result._status === 'success' && result.data?.download_url) {
        console.log('[Fetcher] Regenerated UDrop direct URL:', result.data.download_url);
        return result.data.download_url;
      }
      return null;
    } catch (e) {
      console.warn('[Fetcher] Failed to regenerate UDrop URL:', e.message);
      return null;
    }
  }
}

// Service Worker Lifecycle: activate immediately without waiting for old clients to close
self.addEventListener('install', () => {
  self.skipWaiting();
});

self.addEventListener('activate', (event) => {
  event.waitUntil(self.clients.claim());
});

// Initialize service worker
const serviceWorker = new ImgVaultServiceWorker();

// Any download that was still in flight when the previous service worker
// context died is stale — settle it as interrupted on startup.
serviceWorker.reconcileStaleNativeDownload();

// Same idea for uploads. An upload that was still marked running when its
// context died used to leave the UI stuck on "Uploading..." forever, because
// nothing ever settled the flag. The run record carries the browser session
// it started in, so a run from a previous browser session is provably dead.
// Rows that were finalised but still carry the "pending upload" flag make
// the resolve page offer to re-upload a file that is already saved - that is
// how one video ended up on TeraBox twice. The flag is cleared for the rows
// that provably were finalised (they carry their host links).
//
// The two repairs run in SEQUENCE: they both append to the upload log, and
// two concurrent read-modify-write writes on chrome.storage.local lose one
// of the two entries.
(async () => {
  try {
    await serviceWorker.reconcileStaleUploadRuns();
    await serviceWorker.repairStalePendingUploadFlags();
  } catch (error) {
    console.error('[STARTUP REPAIR] failed:', error);
  }
})();

// Event listeners
chrome.runtime.onInstalled.addListener(async () => {
  serviceWorker.init();
  serviceWorker.createContextMenu();
  serviceWorker.refreshActionIconForActiveTab();
  // Auto-reload existing extension tabs so they immediately reconnect to the fresh service worker
  try {
    const extPrefix = chrome.runtime.getURL('');
    const tabs = await chrome.tabs.query({});
    for (const tab of tabs) {
      if (tab.url && tab.url.startsWith(extPrefix) && !tab.url.includes('reload.html')) {
        chrome.tabs.reload(tab.id).catch(() => {});
      }
    }
  } catch (_) {}
});

// Create context menu on browser startup
chrome.runtime.onStartup.addListener(async () => {
  // A new browser session means every run recorded under the previous one
  // died with the old browser process. Rotate first, then reconcile, so the
  // mismatch is visible to the reconciliation.
  await rotateBrowserSessionId();
  await serviceWorker.reconcileStaleUploadRuns();
  serviceWorker.init();
  serviceWorker.createContextMenu();
  serviceWorker.refreshActionIconForActiveTab();
});

// Cookie sync (extension -> phone app, 2.19.57): a login changes many
// cookies at once, so an allowlisted change only schedules one debounced
// push; the daily alarm pushes if a key exists.
if (chrome.cookies?.onChanged) {
  chrome.cookies.onChanged.addListener((changeInfo) => {
    try {
      if (changeInfo?.cookie && isSyncCookieChange(changeInfo.cookie)) {
        serviceWorker.scheduleCookieSyncPush();
      }
    } catch (error) {
      console.error('[cookie-sync] onChanged handler failed:', error.message);
    }
  });
}

if (chrome.alarms?.onAlarm) {
  chrome.alarms.onAlarm.addListener(async (alarm) => {
    if (alarm?.name !== COOKIE_SYNC_ALARM_NAME) return;
    try {
      await serviceWorker.pushCookieSyncNow();
    } catch (error) {
      console.error('[cookie-sync] daily push failed:', error.message);
    }
  });
}

// Pages that own a running upload hold a port open for its lifetime, so the
// worker can tell "the tab was closed mid-upload" from "the upload is fine".
chrome.runtime.onConnect.addListener((port) => {
  if (port?.name === UPLOAD_OWNER_PORT) {
    serviceWorker.handleUploadOwnerPort(port);
  }
});

chrome.tabs.onActivated.addListener(async ({ tabId }) => {
  try {
    const tab = await chrome.tabs.get(tabId);
    await serviceWorker.updateActionIconForTab(tabId, tab.url || '');
    await serviceWorker.resumePendingAutoUploadOnFocus();
  } catch (error) {
    console.debug('Failed to update action icon on tab activation:', error);
  }
});

chrome.tabs.onUpdated.addListener(async (tabId, changeInfo, tab) => {
  if (!changeInfo.url && changeInfo.status !== 'complete') {
    return;
  }

  try {
    await serviceWorker.updateActionIconForTab(tabId, changeInfo.url || tab.url || '');
    await serviceWorker.resumePendingAutoUploadOnFocus();
  } catch (error) {
    console.debug('Failed to update action icon on tab update:', error);
  }
});

chrome.windows.onFocusChanged.addListener(async () => {
  await serviceWorker.resumePendingAutoUploadOnFocus();
});

if (chrome.notifications?.onClicked) {
  chrome.notifications.onClicked.addListener(async (notificationId) => {
    try {
      if (notificationId) {
        await chrome.notifications.clear(notificationId).catch(() => {});
      }
    } catch (_) {}
    await serviceWorker.openOrFocusApp('/gallery');
    await serviceWorker.resumePendingAutoUploadOnFocus();
  });
}

chrome.contextMenus.onClicked.addListener((info, tab) => {
  serviceWorker.handleContextMenuClick(info, tab);
});

chrome.runtime.onMessage.addListener((request, sender, sendResponse) => {
  // dev self-reload (tools/reload-extension.ps1 -> public/reload.html):
  // Extensions Reloader never re-reads manifest.json, so manifest bumps go
  // through chrome.runtime.reload() here - the real disk re-load.
  if (request && request.type === 'selfReload') {
    sendResponse({ ok: true });
    try {
      if (sender && sender.tab && sender.tab.id !== undefined) {
        chrome.tabs.update(sender.tab.id, { url: 'about:blank' }).catch(() => {});
      }
    } catch {}
    chrome.runtime.reload();
    return true;
  }
  return serviceWorker.handleMessage(request, sender, sendResponse);
});

// Handle extension icon click
chrome.action.onClicked.addListener(async (tab) => {
  const currentUrl = tab?.url || '';

  if (serviceWorker.isSupportedVideoPage(currentUrl)) {
    await serviceWorker.openOrFocusApp(`/host?url=${encodeURIComponent(currentUrl)}`, { reload: true });
    return;
  }

  await serviceWorker.openOrFocusApp('/gallery', { reload: true });
});

// Vault streaming endpoint: serve DECRYPTED media with HTTP Range support by
// decrypting only the chunks covering the requested byte range (rclone-crypt
// style). URL: chrome-extension://<id>/vault-stream/<itemId>
self.addEventListener('fetch', (event) => {
  const url = new URL(event.request.url);
  const extensionOrigin = chrome.runtime.getURL('').replace(/\/$/, '');
  if (url.origin !== extensionOrigin) return; // only our own extension origin
  const tgMatch = url.pathname.match(/^\/telegram-media\/([^/]+)$/);
  if (tgMatch) {
    console.log('[Telegram-media] fetch intercepted:', url.pathname, 'range:', event.request.headers.get('range'));
    event.respondWith(
      serviceWorker
        .handleTelegramMediaRequest(event.request, decodeURIComponent(tgMatch[1]), url)
        .catch((err) => {
          console.error('[Telegram-media] handler error:', err);
          return new Response('Telegram media error: ' + err.message, { status: 500 });
        })
    );
    return;
  }
  const match = url.pathname.match(/^\/vault-stream\/([^/]+)$/);
  if (!match) return;
  console.log('[Vault-stream] fetch intercepted:', url.pathname, 'range:', event.request.headers.get('range'));
  // terabox dm-d dlinks are CDN-throttled ~30KB/s — an 8MiB encrypted chunk
  // takes ~280s, so the outer safety race must be generous when terabox copies
  // are involved (the per-chunk timeout inside the handler still fails loudly
  // on a truly stalled host). udrop stays fast.
  let isTeraBox = false;
  try {
    const parsed = url.searchParams.get('copies');
    if (parsed) {
      const arr = JSON.parse(parsed);
      if (Array.isArray(arr)) isTeraBox = arr.some((c) => String(c.host || '').toLowerCase() === 'terabox');
    }
  } catch (_) { /* fall through */ }
  const outerTimeoutMs = isTeraBox ? 20 * 60 * 1000 : 300000; // 20min terabox, 5min default
  const timeout = new Promise((resolve) => setTimeout(() => resolve(new Response(`Vault stream timed out after ${Math.round(outerTimeoutMs / 1000)}s`, { status: 504 })), outerTimeoutMs));
  event.respondWith(
    Promise.race([
      serviceWorker.handleVaultStreamRequest(event.request, decodeURIComponent(match[1]))
        .catch((err) => {
          console.error('[Vault-stream] handler error:', err);
          return new Response('Vault stream error: ' + err.message, { status: 500 });
        }),
      timeout,
    ])
  );
});

// Export for testing
export default serviceWorker;

