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

// Quota guards (2.19.58): every Neon write is one upsert on ONE row, so
// storage never grows — but a write is still a billed Neon operation, and
// Instagram's csrftoken rotates on nearly every navigation. Three guards
// keep the sync automatic without ever spamming:
//  1. value-compare — skip when the filtered cookie set is unchanged;
//  2. min interval 15 min between writes, unless a session cookie appeared
//     or disappeared (login/logout pushes promptly — the phone needs it);
//  3. hard daily cap of 100 pushes (UTC day). Legit use is a handful/day
//     (logins + the daily alarm); 100 only ever binds a runaway.
export const COOKIE_SYNC_MIN_INTERVAL_MS = 15 * 60 * 1000;
export const COOKIE_SYNC_DAILY_CAP = 100;
export const COOKIE_SYNC_LAST_PUSHED_HASH_KEY = 'cookieSyncLastPushedHash';
export const COOKIE_SYNC_LAST_PUSHED_KEY_HASH_KEY = 'cookieSyncLastPushedKeyHash';
export const COOKIE_SYNC_LAST_PUSHED_IDENTITIES_KEY = 'cookieSyncLastPushedIdentities';
export const COOKIE_SYNC_PUSHES_TODAY_KEY = 'cookieSyncPushesToday';
export const COOKIE_SYNC_LAST_SKIP_KEY = 'cookieSyncLastSkip';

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
 * UTC day string ("YYYY-MM-DD") — the daily cap resets at UTC midnight.
 */
export function utcDayString(nowMs = Date.now()) {
  return new Date(nowMs).toISOString().slice(0, 10);
}

function cookieIdentity(cookie) {
  return `${cookie.domain}|${cookie.name}|${cookie.path}`;
}

function cookieIdentitySet(cookies) {
  return new Set((Array.isArray(cookies) ? cookies : []).map(cookieIdentity));
}

/**
 * True when a session cookie appeared or disappeared vs the last pushed
 * set (login/logout). A pure value change (e.g. csrftoken rotating) is
 * NOT a session change — it waits out the min interval.
 * @param {Array<string>|null} prevIdentities - stored identity strings, or null
 * @param {Array} nextCookies - normalized filtered cookies
 */
export function sessionKeysChanged(prevIdentities, nextCookies) {
  const prev = new Set(Array.isArray(prevIdentities) ? prevIdentities : []);
  const next = cookieIdentitySet(nextCookies);
  if (prev.size !== next.size) return true;
  for (const id of next) if (!prev.has(id)) return true;
  return false;
}

async function sha256Hex(bytes) {
  const digest = await globalThis.crypto.subtle.digest('SHA-256', bytes);
  return [...new Uint8Array(digest)].map((b) => b.toString(16).padStart(2, '0')).join('');
}

/**
 * Fingerprint of the filtered cookie set (values included — a value change
 * must push). A hash is stored, never the cookie values.
 */
export function fingerprintCookieSet(cookies) {
  return sha256Hex(enc.encode(JSON.stringify(Array.isArray(cookies) ? cookies : [])));
}

/**
 * Fingerprint of the sync key — detects key rotation. A new key means the
 * phone cannot read the old blob, so the first push under it never skips.
 */
export function fingerprintKeyBytes(keyBytes) {
  return sha256Hex(keyBytes);
}

/**
 * Pure push/skip decision (no I/O — unit-tested directly).
 * Order is deliberate: the hard cap binds everything; an unchanged set
 * skips before the clock is consulted; a session appear/disappear bypasses
 * the min interval; anything else inside the interval waits.
 */
export function shouldPushCookieSync({
  prevFingerprint,
  nextFingerprint,
  keyChanged,
  sessionChanged,
  lastPushAtMs,
  nowMs,
  pushesToday,
  cap = COOKIE_SYNC_DAILY_CAP,
  minIntervalMs = COOKIE_SYNC_MIN_INTERVAL_MS,
}) {
  if (typeof pushesToday === 'number' && pushesToday >= cap) {
    return { decision: 'skip', reason: 'cap-hit' };
  }
  if (!keyChanged && prevFingerprint && prevFingerprint === nextFingerprint) {
    return { decision: 'skip', reason: 'unchanged' };
  }
  if (
    !keyChanged &&
    !sessionChanged &&
    typeof lastPushAtMs === 'number' &&
    typeof nowMs === 'number' &&
    nowMs - lastPushAtMs < minIntervalMs
  ) {
    return { decision: 'skip', reason: 'too-soon' };
  }
  return { decision: 'push' };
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

/**
 * Guard-state store: chrome.storage.local in the extension, an injected
 * {get, set} in tests. Null when no persistence exists (plain Node without
 * a fake store) — the guards then degrade to "no prior state", i.e. push,
 * which is exactly the first-push behaviour.
 */
function getGuardStore(deps) {
  if (deps.guardStore) return deps.guardStore;
  if (typeof chrome !== 'undefined' && chrome.storage?.local) {
    return {
      get: (keys) => chrome.storage.local.get(keys),
      set: (obj) => chrome.storage.local.set(obj),
    };
  }
  return null;
}

/**
 * Record a skipped push (status-only, shown in Settings). Never fails the
 * sync path on a bookkeeping write.
 */
async function recordSyncSkip(store, at, reason) {
  if (!store) return;
  try {
    await store.set({ [COOKIE_SYNC_LAST_SKIP_KEY]: { at, reason } });
  } catch {
    // Status-only; the skip itself already happened.
  }
}

/**
 * Record the guard state after a successful Neon write: the fingerprint +
 * identities of what was pushed, the key hash, the day's counter, and the
 * last-push time/count/status the Settings page shows. A lost write only
 * risks one extra push next time, never a false status.
 */
async function recordSyncPushGuard(
  store,
  { fingerprint, keyHash, identities, day, pushesToday, pushedAt, cookieCount },
) {
  if (!store) return;
  try {
    await store.set({
      [COOKIE_SYNC_LAST_PUSHED_HASH_KEY]: fingerprint,
      [COOKIE_SYNC_LAST_PUSHED_KEY_HASH_KEY]: keyHash,
      [COOKIE_SYNC_LAST_PUSHED_IDENTITIES_KEY]: identities,
      [COOKIE_SYNC_PUSHES_TODAY_KEY]: { day, count: pushesToday },
      [COOKIE_SYNC_LAST_PUSH_AT_KEY]: pushedAt,
      [COOKIE_SYNC_LAST_PUSH_COUNT_KEY]: cookieCount,
      [COOKIE_SYNC_LAST_PUSH_STATUS_KEY]: 'pushed',
    });
  } catch {
    // The Neon write already happened; do not report it as failed.
  }
}

/**
 * Collect the allowlisted session cookies via the existing
 * getCookiesForYtDlp flow, encrypt them, and upsert the mailbox row.
 *
 * Quota guards (2.19.58) run before the Neon write: unchanged cookie set,
 * a write less than 15 min after the last one (unless a session cookie
 * appeared/disappeared), or 100 pushes already today all skip the write
 * and return {status:'skipped', reason} — the skip is recorded in storage
 * so Settings can show it. The first push after key setup never skips.
 *
 * Silent no-op (logged, {status:'skipped'}) when there is no sync key or
 * Neon is not configured — never throw into unrelated flows. Any other
 * failure (collect / encrypt / Neon write) throws loudly.
 *
 * @param {object} storage - StorageManager (ensureNeonReady() -> neon sql tag)
 * @param {Uint8Array|null} keyBytes - 32-byte sync key, or null to skip
 * @param {object} [deps] - injectable for tests / background wiring:
 *   getCookiesForYtDlp(url) collector, sql tag override, pushedAt override,
 *   nowMs clock override, guardStore {get, set} override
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
  const filtered = JSON.parse(plaintext).cookies;
  const cookieCount = filtered.length;

  // Quota guards (2.19.58) — the Neon write below is the only billed
  // operation in this function, so the decision happens here, before any
  // encrypt/write. Skips are recorded, never silent: Settings shows the
  // last skip reason, and a cap-hit also errors loudly to the console.
  const nowMs = deps.nowMs ?? Date.parse(pushedAt);
  const store = getGuardStore(deps);
  const guard = store
    ? await store.get([
        COOKIE_SYNC_LAST_PUSHED_HASH_KEY,
        COOKIE_SYNC_LAST_PUSHED_KEY_HASH_KEY,
        COOKIE_SYNC_LAST_PUSHED_IDENTITIES_KEY,
        COOKIE_SYNC_PUSHES_TODAY_KEY,
        COOKIE_SYNC_LAST_PUSH_AT_KEY,
      ])
    : {};
  const today = utcDayString(nowMs);
  const pushesTodayRaw = guard[COOKIE_SYNC_PUSHES_TODAY_KEY];
  const pushesToday = pushesTodayRaw?.day === today ? pushesTodayRaw.count || 0 : 0;
  const nextFingerprint = await fingerprintCookieSet(filtered);
  const keyHash = await fingerprintKeyBytes(keyBytes);
  const prevKeyHash = guard[COOKIE_SYNC_LAST_PUSHED_KEY_HASH_KEY] || null;
  const keyChanged = !prevKeyHash || prevKeyHash !== keyHash;
  const sessionChanged = sessionKeysChanged(
    guard[COOKIE_SYNC_LAST_PUSHED_IDENTITIES_KEY],
    filtered,
  );
  const lastPushAtMs = guard[COOKIE_SYNC_LAST_PUSH_AT_KEY]
    ? Date.parse(guard[COOKIE_SYNC_LAST_PUSH_AT_KEY])
    : null;
  const decision = shouldPushCookieSync({
    prevFingerprint: guard[COOKIE_SYNC_LAST_PUSHED_HASH_KEY] || null,
    nextFingerprint,
    keyChanged,
    sessionChanged,
    lastPushAtMs,
    nowMs,
    pushesToday,
  });
  if (decision.decision === 'skip') {
    if (decision.reason === 'cap-hit') {
      console.error(
        `[cookie-sync] daily cap hit (${COOKIE_SYNC_DAILY_CAP} pushes) — refusing to push. ` +
          'The cap resets at UTC midnight; check Settings if pushes keep hitting it.',
      );
    } else {
      console.log(`[cookie-sync] skipped: ${decision.reason}.`);
    }
    await recordSyncSkip(store, pushedAt, decision.reason);
    return { status: 'skipped', reason: decision.reason, cookieCount };
  }

  const blob = await encryptCookieBlobString(keyBytes, plaintext);

  await sql`CREATE TABLE IF NOT EXISTS imgvault_cookie_sync (id text PRIMARY KEY, blob text NOT NULL, updated_at timestamptz NOT NULL DEFAULT now())`;
  await sql`INSERT INTO imgvault_cookie_sync (id, blob, updated_at) VALUES ('default', ${blob}, now()) ON CONFLICT (id) DO UPDATE SET blob = EXCLUDED.blob, updated_at = now()`;

  await recordSyncPushGuard(store, {
    fingerprint: nextFingerprint,
    keyHash,
    identities: filtered.map(cookieIdentity),
    day: today,
    pushesToday: pushesToday + 1,
    pushedAt,
    cookieCount,
  });
  console.log(`[cookie-sync] pushed ${cookieCount} session cookies.`);
  return { status: 'pushed', pushedAt, cookieCount };
}

export { parseSyncKey };
