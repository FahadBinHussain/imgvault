/**
 * @fileoverview Cookie sync (extension -> phone app).
 *
 * The phone app downloads shared links with yt-dlp but holds no logged-in
 * sessions, so restricted Instagram/Facebook reels hit a login wall. The
 * extension holds the real browser sessions (chrome.cookies); this module
 * encrypts the allowlisted session cookies into one opaque blob and writes
 * it to a single mailbox row in the user's own Neon DB, which the phone app
 * reads and decrypts with the same sync key.
 *
 * NEVER push a full cookie dump — only the allowlisted session cookies
 * below, and never log a cookie value, the sync key, or the Neon string.
 * Errors in the sync path throw loudly; a missing key or an unconfigured
 * Neon is a silent no-op (logged, never a fake "synced" status).
 */

import {
  decryptCookieBlob,
  encryptCookieBlob,
  parseSyncKey,
} from './vaultCrypto.js';

export const COOKIE_SYNC_TABLE = 'imgvault_cookie_sync';
export const COOKIE_SYNC_ROW_ID = 'default';
export const COOKIE_SYNC_KEY_STORAGE_KEY = 'cookieSyncKey';
export const COOKIE_SYNC_LAST_PUSH_AT_KEY = 'cookieSyncLastPushAt';
export const COOKIE_SYNC_LAST_PUSH_COUNT_KEY = 'cookieSyncLastPushCount';
export const COOKIE_SYNC_LAST_PUSH_STATUS_KEY = 'cookieSyncLastPushStatus';
export const COOKIE_SYNC_ALARM_NAME = 'cookie-sync-daily';
export const COOKIE_SYNC_DEBOUNCE_MS = 60 * 1000;

// One collect URL per sync family. The background's getCookiesForYtDlp
// expands each URL via cookieDomainsForUrl, which also adds .google.com
// for the youtube.com call — no cookie-domain logic is duplicated here.
export const COOKIE_SYNC_COLLECT_URLS = [
  'https://www.instagram.com/',
  'https://www.facebook.com/',
  'https://www.youtube.com/',
];

// Allowlist: base domain -> session cookie names. Anything else never
// leaves the browser.
export const COOKIE_SYNC_ALLOWLIST = {
  'instagram.com': ['sessionid', 'ds_user_id', 'csrftoken'],
  'facebook.com': ['c_user', 'xs', 'sb'],
  'youtube.com': ['SID', 'HSID', 'SSID', 'APISID', 'SAPISID'],
  'google.com': ['SID', 'HSID', 'SSID', 'APISID', 'SAPISID'],
};

const enc = new TextEncoder();
const dec = new TextDecoder();

const toB64 = (bytes) => {
  const buf = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
  let bin = '';
  for (let i = 0; i < buf.length; i++) bin += String.fromCharCode(buf[i]);
  return btoa(bin);
};

const fromB64 = (b64) => {
  const bin = atob(b64);
  const bytes = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
  return bytes;
};

/**
 * True when a cookie domain belongs to an allowlisted base domain
 * (the domain itself or any subdomain of it).
 */
export function isSyncDomain(domain) {
  const d = String(domain || '').toLowerCase();
  if (!d) return false;
  return Object.keys(COOKIE_SYNC_ALLOWLIST).some((base) => d === base || d.endsWith(`.${base}`));
}

/**
 * True when a chrome.cookies.onChanged cookie is one we sync — an
 * allowlisted name on an allowlisted domain. The background listener uses
 * this so unrelated cookie churn never schedules a push.
 */
export function isSyncCookieChange(cookie) {
  if (!cookie || typeof cookie.name !== 'string') return false;
  const domain = String(cookie.domain || '').toLowerCase().replace(/^\./, '');
  const names = COOKIE_SYNC_ALLOWLIST[domain];
  if (names) return names.includes(cookie.name);
  return Object.entries(COOKIE_SYNC_ALLOWLIST).some(
    ([base, allowed]) =>
      (domain === base || domain.endsWith(`.${base}`)) && allowed.includes(cookie.name),
  );
}

/**
 * Normalize one cookie to the blob shape. Accepts both the chrome.cookies
 * shape ({hostOnly, expirationDate}) and the yt-dlp shape returned by
 * getCookiesForYtDlp ({host_only, expiration_date}).
 */
function normalizeCookie(cookie) {
  const domain = String(cookie.domain || '');
  return {
    name: String(cookie.name || ''),
    value: String(cookie.value || ''),
    domain,
    path: String(cookie.path || '/'),
    secure: Boolean(cookie.secure),
    hostOnly:
      typeof cookie.hostOnly === 'boolean'
        ? cookie.hostOnly
        : typeof cookie.host_only === 'boolean'
          ? cookie.host_only
          : !domain.startsWith('.'),
    expirationDate:
      typeof cookie.expirationDate === 'number'
        ? cookie.expirationDate
        : typeof cookie.expiration_date === 'number'
          ? cookie.expiration_date
          : 0,
  };
}

/**
 * Keep only allowlisted session cookies. Expired cookies are dropped,
 * except session cookies (expirationDate 0), which have no expiry.
 * @param {Array} cookies - chrome- or yt-dlp-shaped cookies
 * @param {number} [nowMs=Date.now()] - injectable clock (tests)
 * @returns {Array} normalized blob-shaped cookies, sorted for stable output
 */
export function filterSessionCookies(cookies, nowMs = Date.now()) {
  const nowSeconds = nowMs / 1000;
  const kept = [];
  for (const raw of Array.isArray(cookies) ? cookies : []) {
    if (!raw || typeof raw.name !== 'string' || !raw.name) continue;
    if (!isSyncCookieChange(raw)) continue;
    const cookie = normalizeCookie(raw);
    if (cookie.expirationDate > 0 && cookie.expirationDate < nowSeconds) continue;
    kept.push(cookie);
  }
  kept.sort((a, b) =>
    a.domain.localeCompare(b.domain) ||
    a.name.localeCompare(b.name) ||
    a.path.localeCompare(b.path),
  );
  return kept;
}

/**
 * Build the blob plaintext: UTF-8 JSON
 * {"v":1,"pushedAt":"<ISO-8601>","cookies":[...]}.
 */
export function buildCookieBlobPlaintext(cookies, pushedAt = new Date().toISOString()) {
  return JSON.stringify({
    v: 1,
    pushedAt,
    cookies: filterSessionCookies(cookies),
  });
}

/**
 * Encrypt plaintext (string) under the sync key and wrap it in the stored
 * blob envelope: base64(UTF-8 JSON {"v":1,"nonce":b64,"ciphertext":b64}).
 * @param {Uint8Array} keyBytes - 32-byte sync key
 * @param {string} plaintext
 * @param {Uint8Array} [nonceBytes] - fixed nonce, tests only (pinned vector)
 * @returns {Promise<string>} stored blob string
 */
export async function encryptCookieBlobString(keyBytes, plaintext, nonceBytes) {
  const { nonceB64, ciphertextB64 } = await encryptCookieBlob(
    keyBytes,
    enc.encode(plaintext),
    nonceBytes,
  );
  return toB64(enc.encode(JSON.stringify({ v: 1, nonce: nonceB64, ciphertext: ciphertextB64 })));
}

/**
 * Reverse of encryptCookieBlobString. Throws loudly on a bad envelope,
 * a wrong key, or tampered ciphertext — never returns partial plaintext.
 * @returns {Promise<string>} plaintext JSON string
 */
export async function decryptCookieBlobString(keyBytes, blob) {
  let envelope;
  try {
    envelope = JSON.parse(dec.decode(fromB64(blob)));
  } catch {
    throw new Error('Cookie sync blob is not valid base64 JSON.');
  }
  if (envelope?.v !== 1 || typeof envelope.nonce !== 'string' || typeof envelope.ciphertext !== 'string') {
    throw new Error('Cookie sync blob has an unsupported envelope (expected {v:1, nonce, ciphertext}).');
  }
  const plain = await decryptCookieBlob(keyBytes, envelope.nonce, envelope.ciphertext);
  return dec.decode(plain);
}

function recordLastPush(pushedAt, cookieCount, status) {
  try {
    if (typeof chrome !== 'undefined' && chrome.storage?.local) {
      chrome.storage.local.set({
        [COOKIE_SYNC_LAST_PUSH_AT_KEY]: pushedAt,
        [COOKIE_SYNC_LAST_PUSH_COUNT_KEY]: cookieCount,
        [COOKIE_SYNC_LAST_PUSH_STATUS_KEY]: status,
      });
    }
  } catch {
    // Recording the push time must never fail the push itself.
  }
}

/**
 * Collect the allowlisted session cookies via the existing
 * getCookiesForYtDlp flow, encrypt them, and upsert the mailbox row.
 *
 * Silent no-op (logged, {status:'skipped'}) when there is no sync key or
 * Neon is not configured — never throw into unrelated flows. Any other
 * failure (collect / encrypt / Neon write) throws loudly.
 *
 * @param {object} storage - StorageManager (ensureNeonReady() -> neon sql tag)
 * @param {Uint8Array|null} keyBytes - 32-byte sync key, or null to skip
 * @param {object} [deps] - injectable for tests / background wiring:
 *   getCookiesForYtDlp(url) collector, sql tag override, pushedAt override
 * @returns {Promise<{status:string, reason?:string, pushedAt?:string, cookieCount?:number}>}
 */
export async function pushCookieSync(storage, keyBytes, deps = {}) {
  if (!keyBytes) {
    console.log('[cookie-sync] skipped: no sync key set.');
    return { status: 'skipped', reason: 'no-sync-key' };
  }

  let sql = deps.sql || null;
  if (!sql) {
    try {
      sql = storage?.ensureNeonReady?.();
    } catch {
      sql = null;
    }
  }
  if (!sql) {
    console.log('[cookie-sync] skipped: Neon is not configured.');
    return { status: 'skipped', reason: 'neon-not-configured' };
  }

  const getCookies = deps.getCookiesForYtDlp;
  if (typeof getCookies !== 'function') {
    throw new Error('pushCookieSync needs a getCookiesForYtDlp collector.');
  }

  const collected = [];
  for (const url of COOKIE_SYNC_COLLECT_URLS) {
    const list = await getCookies(url);
    if (Array.isArray(list)) collected.push(...list);
  }
  const seen = new Set();
  const deduped = collected.filter((c) => {
    const k = `${c?.domain || ''}|${c?.path || '/'}|${c?.name || ''}`;
    if (seen.has(k)) return false;
    seen.add(k);
    return true;
  });

  const pushedAt = deps.pushedAt || new Date().toISOString();
  const plaintext = buildCookieBlobPlaintext(deduped, pushedAt);
  const cookieCount = JSON.parse(plaintext).cookies.length;
  const blob = await encryptCookieBlobString(keyBytes, plaintext);

  await sql`CREATE TABLE IF NOT EXISTS imgvault_cookie_sync (id text PRIMARY KEY, blob text NOT NULL, updated_at timestamptz NOT NULL DEFAULT now())`;
  await sql`INSERT INTO imgvault_cookie_sync (id, blob, updated_at) VALUES ('default', ${blob}, now()) ON CONFLICT (id) DO UPDATE SET blob = EXCLUDED.blob, updated_at = now()`;

  recordLastPush(pushedAt, cookieCount, 'pushed');
  console.log(`[cookie-sync] pushed ${cookieCount} session cookies.`);
  return { status: 'pushed', pushedAt, cookieCount };
}

export { parseSyncKey };
