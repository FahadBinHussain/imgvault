// node:test suite for the cookie sync (extension -> phone app, 2.19.53).
// Covers the pinned test vector, the allowlist, sync-key parsing, and the
// Neon mailbox push (with a fake sql tag — no live DB). Fake cookie values
// only; nothing here is a real session.
import { describe, test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import {
  decryptCookieBlob,
  encryptCookieBlob,
  encodeSyncKeyBase64Url,
  generateSyncKeyBytes,
  parseSyncKey,
} from '../../packages/shared/vaultCrypto.js';
import {
  buildCookieBlobPlaintext,
  decryptCookieBlobString,
  encryptCookieBlobString,
  filterSessionCookies,
  isSyncCookieChange,
  pushCookieSync,
} from '../src/utils/cookieSync.js';

const dir = dirname(fileURLToPath(import.meta.url));
const extDir = join(dir, '..');

// --- pinned test vector (fixed spec; the Android side is built against it) ---
const KEY_HEX = '000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f';
const KEY_B64URL = 'AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8';
const NONCE_B64 = 'ICEiIyQlJicoKSor';
const PLAINTEXT = '{"v":1,"pushedAt":"2026-12-04T00:00:00.000Z","cookies":[{"name":"sessionid","value":"abc123","domain":".instagram.com","path":"/","secure":true,"hostOnly":false,"expirationDate":0}]}';
const CIPHERTEXT_B64 = 'qRjQUlapNixqCTGmpHy1jfJzzq63slXDXcRBIn3ebjlPvtU+vhUb6iTNNLB0K3ynjUGF6+keFzq1QBF8Idco5/pVqHjl/or44g7LC5krWA2g8hE+lZrkff598Qg2PvqzbzVHOOp+vN2g8tdzwpG/ch2/7C38/IMvIJNzZ9e9oAceyF/tXo12wwCtmB58SnmK9aJERqfXtOZJKodJ67+iqPXXWVesmgXtld6m0uJLb86JiYz5FL7TMUQ57Roy/eOLRrLAeKhE';
const BLOB = 'eyJ2IjoxLCJub25jZSI6IklDRWlJeVFsSmljb0tTb3IiLCJjaXBoZXJ0ZXh0IjoicVJqUVVsYXBOaXhxQ1RHbXBIeTFqZkp6enE2M3NsWERYY1JCSW4zZWJqbFB2dFUrdmhVYjZpVE5OTEIwSzN5bmpVR0Y2K2tlRnpxMVFCRjhJZGNvNS9wVnFIamwvb3I0NGc3TEM1a3JXQTJnOGhFK2xacmtmZjU5OFFnMlB2cXpielZIT09wK3ZOMmc4dGR6d3BHL2NoMi83QzM4L0lNdklKTnpaOWU5b0FjZXlGL3RYbzEyd3dDdG1CNThTbm1LOWFKRVJxZlh0T1pKS29kSjY3K2lxUFhYV1Zlc21nWHRsZDZtMHVKTGI4NkppWXo1Rkw3VE1VUTU3Um95L2VPTFJyTEFlS2hFIn0=';

const keyBytes = () => Uint8Array.from(Buffer.from(KEY_HEX, 'hex'));
const nonceBytes = () => Uint8Array.from(Buffer.from(NONCE_B64, 'base64'));

describe('sync key', () => {
  test('generateSyncKeyBytes yields 32 unique random bytes', () => {
    const a = generateSyncKeyBytes();
    const b = generateSyncKeyBytes();
    assert.equal(a.length, 32);
    assert.notDeepEqual(a, b);
  });

  test('the pinned key encodes to the pinned base64url and parses back', () => {
    assert.equal(encodeSyncKeyBase64Url(keyBytes()), KEY_B64URL);
    assert.deepEqual(parseSyncKey(KEY_B64URL), keyBytes());
  });

  test('parseSyncKey rejects bad base64url / wrong length / padding', () => {
    // too short (31 bytes)
    assert.throws(() => parseSyncKey(KEY_B64URL.slice(0, 41)), /43 base64url/);
    // too long
    assert.throws(() => parseSyncKey(`${KEY_B64URL}AA`), /43 base64url/);
    // padding is not base64url-no-padding
    assert.throws(() => parseSyncKey(`${KEY_B64URL}=`), /43 base64url/);
    // illegal chars (+ and / are base64, not base64url)
    assert.throws(() => parseSyncKey('AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh+'), /43 base64url/);
    assert.throws(() => parseSyncKey('AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh/'), /43 base64url/);
    // non-strings
    assert.throws(() => parseSyncKey(null), /43 base64url/);
    assert.throws(() => parseSyncKey(12345), /43 base64url/);
    assert.throws(() => parseSyncKey(''), /43 base64url/);
  });
});

describe('pinned test vector', () => {
  test('decryptCookieBlob with the fixed key + nonce yields the plaintext exactly', async () => {
    const plain = await decryptCookieBlob(keyBytes(), NONCE_B64, CIPHERTEXT_B64);
    assert.equal(new TextDecoder().decode(plain), PLAINTEXT);
  });

  test('encryptCookieBlob with the fixed key + nonce yields the ciphertext exactly', async () => {
    const { nonceB64, ciphertextB64 } = await encryptCookieBlob(
      keyBytes(),
      new TextEncoder().encode(PLAINTEXT),
      nonceBytes(),
    );
    assert.equal(nonceB64, NONCE_B64);
    assert.equal(ciphertextB64, CIPHERTEXT_B64);
  });

  test('decryptCookieBlobString(BLOB) yields the plaintext exactly', async () => {
    assert.equal(await decryptCookieBlobString(keyBytes(), BLOB), PLAINTEXT);
  });

  test('encryptCookieBlobString with the fixed nonce yields the blob exactly', async () => {
    assert.equal(await encryptCookieBlobString(keyBytes(), PLAINTEXT, nonceBytes()), BLOB);
  });

  test('decrypting the blob with a wrong key fails', async () => {
    const other = generateSyncKeyBytes();
    await assert.rejects(() => decryptCookieBlobString(other, BLOB));
  });

  test('a tampered blob fails (bad envelope / bad base64)', async () => {
    await assert.rejects(() => decryptCookieBlobString(keyBytes(), BLOB.slice(0, -4) + 'AAAA'));
    await assert.rejects(() => decryptCookieBlobString(keyBytes(), 'not-base64!!!'));
    await assert.rejects(() => decryptCookieBlobString(keyBytes(), Buffer.from('{"v":2}').toString('base64')));
  });
});

describe('blob round-trip', () => {
  test('encrypt then decrypt returns the plaintext', async () => {
    const key = generateSyncKeyBytes();
    const plaintext = buildCookieBlobPlaintext(
      [{ name: 'sessionid', value: 'fake-session', domain: '.instagram.com', path: '/', secure: true, hostOnly: false, expirationDate: 0 }],
      '2026-12-04T00:00:00.000Z',
    );
    const blob = await encryptCookieBlobString(key, plaintext);
    assert.equal(await decryptCookieBlobString(key, blob), plaintext);
  });

  test('the same plaintext encrypts differently each time (random nonce)', async () => {
    const key = generateSyncKeyBytes();
    const a = await encryptCookieBlobString(key, PLAINTEXT);
    const b = await encryptCookieBlobString(key, PLAINTEXT);
    assert.notEqual(a, b);
    assert.equal(await decryptCookieBlobString(key, a), PLAINTEXT);
    assert.equal(await decryptCookieBlobString(key, b), PLAINTEXT);
  });
});

describe('filterSessionCookies (allowlist)', () => {
  const nowMs = new Date('2026-12-04T00:00:00.000Z').getTime();

  test('keeps only allowlisted names per domain', () => {
    const kept = filterSessionCookies([
      { name: 'sessionid', value: 'a', domain: '.instagram.com', path: '/', secure: true, hostOnly: false, expirationDate: 0 },
      { name: 'ds_user_id', value: 'b', domain: '.instagram.com', path: '/', secure: true, hostOnly: false, expirationDate: 0 },
      { name: 'csrftoken', value: 'c', domain: '.instagram.com', path: '/', secure: true, hostOnly: false, expirationDate: 0 },
      { name: 'rur', value: 'd', domain: '.instagram.com', path: '/', secure: true, hostOnly: false, expirationDate: 0 },
      { name: 'mid', value: 'e', domain: '.instagram.com', path: '/', secure: true, hostOnly: false, expirationDate: 0 },
      { name: 'c_user', value: 'f', domain: '.facebook.com', path: '/', secure: true, hostOnly: false, expirationDate: 0 },
      { name: 'xs', value: 'g', domain: '.facebook.com', path: '/', secure: true, hostOnly: false, expirationDate: 0 },
      { name: 'sb', value: 'h', domain: '.facebook.com', path: '/', secure: true, hostOnly: false, expirationDate: 0 },
      { name: 'datr', value: 'i', domain: '.facebook.com', path: '/', secure: true, hostOnly: false, expirationDate: 0 },
      { name: 'SID', value: 'j', domain: '.youtube.com', path: '/', secure: true, hostOnly: false, expirationDate: 0 },
      { name: 'SID', value: 'k', domain: '.google.com', path: '/', secure: true, hostOnly: false, expirationDate: 0 },
      { name: 'NID', value: 'l', domain: '.google.com', path: '/', secure: true, hostOnly: false, expirationDate: 0 },
      { name: 'sessionid', value: 'm', domain: '.example.com', path: '/', secure: true, hostOnly: false, expirationDate: 0 },
    ], nowMs);
    assert.deepEqual(
      kept.map((c) => `${c.domain}:${c.name}`),
      [
        '.facebook.com:c_user',
        '.facebook.com:sb',
        '.facebook.com:xs',
        '.google.com:SID',
        '.instagram.com:csrftoken',
        '.instagram.com:ds_user_id',
        '.instagram.com:sessionid',
        '.youtube.com:SID',
      ],
    );
  });

  test('a non-allowlisted cookie never lands in the blob', () => {
    const plaintext = buildCookieBlobPlaintext(
      [
        { name: 'rur', value: 'secret-rur', domain: '.instagram.com', path: '/', secure: true, hostOnly: false, expirationDate: 0 },
        { name: 'sessionid', value: 'ok', domain: '.instagram.com', path: '/', secure: true, hostOnly: false, expirationDate: 0 },
      ],
      '2026-12-04T00:00:00.000Z',
    );
    assert.ok(!plaintext.includes('secret-rur'));
    assert.ok(!plaintext.includes('"rur"'));
    assert.ok(plaintext.includes('"sessionid"'));
  });

  test('expired cookies are dropped, session cookies (expirationDate 0) are kept', () => {
    const kept = filterSessionCookies([
      { name: 'sessionid', value: 'expired', domain: '.instagram.com', path: '/', secure: true, hostOnly: false, expirationDate: 1700000000 },
      { name: 'sessionid', value: 'session', domain: '.instagram.com', path: '/', secure: true, hostOnly: false, expirationDate: 0 },
      { name: 'c_user', value: 'future', domain: '.facebook.com', path: '/', secure: true, hostOnly: false, expirationDate: 2000000000 },
    ], nowMs);
    assert.deepEqual(kept.map((c) => c.value), ['future', 'session']);
  });

  test('accepts the yt-dlp shape (host_only / expiration_date) from getCookiesForYtDlp', () => {
    const kept = filterSessionCookies([
      { name: 'sessionid', value: 'ytdlp', domain: '.instagram.com', path: '/', secure: true, host_only: false, expiration_date: 0 },
      { name: 'datr', value: 'nope', domain: '.facebook.com', path: '/', secure: true, host_only: false, expiration_date: 0 },
    ], nowMs);
    assert.equal(kept.length, 1);
    assert.equal(kept[0].name, 'sessionid');
    assert.equal(kept[0].hostOnly, false);
    assert.equal(kept[0].expirationDate, 0);
  });

  test('subdomains are covered (www.instagram.com matches the instagram.com allowlist)', () => {
    assert.equal(isSyncCookieChange({ name: 'sessionid', domain: '.www.instagram.com' }), true);
    assert.equal(isSyncCookieChange({ name: 'sessionid', domain: 'instagram.com' }), true);
    assert.equal(isSyncCookieChange({ name: 'other', domain: '.instagram.com' }), false);
    assert.equal(isSyncCookieChange({ name: 'SID', domain: '.google.com' }), true);
    assert.equal(isSyncCookieChange({ name: 'SID', domain: '.evilgoogle.com' }), false);
    assert.equal(isSyncCookieChange({ name: 'sessionid', domain: '.notinstagram.com' }), false);
  });
});

describe('pushCookieSync (fake Neon sql tag)', () => {
  function fakeSqlRecorder({ fail = false } = {}) {
    const calls = [];
    const sql = async (strings, ...values) => {
      calls.push({ text: strings.join('?'), values });
      if (fail) throw new Error('Neon write failed (test).');
      return [];
    };
    return { sql, calls };
  }

  const collectorCookies = (url) => {
    if (url.includes('instagram')) {
      return Promise.resolve([
        { name: 'sessionid', value: 'ig-session', domain: '.instagram.com', path: '/', secure: true, host_only: false, expiration_date: 0 },
        { name: 'rur', value: 'must-not-sync', domain: '.instagram.com', path: '/', secure: true, host_only: false, expiration_date: 0 },
      ]);
    }
    if (url.includes('facebook')) {
      return Promise.resolve([
        { name: 'c_user', value: 'fb-user', domain: '.facebook.com', path: '/', secure: true, host_only: false, expiration_date: 0 },
      ]);
    }
    return Promise.resolve([]);
  };

  test('ensures the table, upserts row default, and the stored blob decrypts to the allowlisted cookies', async () => {
    const { sql, calls } = fakeSqlRecorder();
    const result = await pushCookieSync(
      { ensureNeonReady: () => sql },
      keyBytes(),
      { getCookiesForYtDlp: collectorCookies, pushedAt: '2026-12-04T00:00:00.000Z' },
    );
    assert.equal(result.status, 'pushed');
    assert.equal(result.cookieCount, 2);
    assert.equal(result.pushedAt, '2026-12-04T00:00:00.000Z');
    assert.equal(calls.length, 2);
    assert.match(calls[0].text, /CREATE TABLE IF NOT EXISTS imgvault_cookie_sync/);
    assert.match(calls[1].text, /INSERT INTO imgvault_cookie_sync/);
    assert.match(calls[1].text, /ON CONFLICT \(id\) DO UPDATE/);
    const storedBlob = calls[1].values[0];
    const plaintext = await decryptCookieBlobString(keyBytes(), storedBlob);
    const parsed = JSON.parse(plaintext);
    assert.equal(parsed.v, 1);
    assert.equal(parsed.pushedAt, '2026-12-04T00:00:00.000Z');
    assert.deepEqual(parsed.cookies.map((c) => c.name), ['c_user', 'sessionid']);
    assert.ok(!plaintext.includes('must-not-sync'));
  });

  test('no sync key is a silent no-op (logged, never throws, no sql calls)', async () => {
    const { sql, calls } = fakeSqlRecorder();
    const result = await pushCookieSync(
      { ensureNeonReady: () => sql },
      null,
      { getCookiesForYtDlp: collectorCookies },
    );
    assert.deepEqual(result, { status: 'skipped', reason: 'no-sync-key' });
    assert.equal(calls.length, 0);
  });

  test('Neon not configured is a silent no-op (ensureNeonReady throws, like the real one)', async () => {
    const result = await pushCookieSync(
      { ensureNeonReady: () => { throw new Error('Neon DB not configured.'); } },
      keyBytes(),
      { getCookiesForYtDlp: collectorCookies },
    );
    assert.deepEqual(result, { status: 'skipped', reason: 'neon-not-configured' });
  });

  test('a Neon write failure throws loudly — never a fake synced status', async () => {
    const { sql } = fakeSqlRecorder({ fail: true });
    await assert.rejects(
      () => pushCookieSync(
        { ensureNeonReady: () => sql },
        keyBytes(),
        { getCookiesForYtDlp: collectorCookies },
      ),
      /Neon write failed/,
    );
  });
});

describe('background + manifest wiring (source pins)', () => {
  const background = readFileSync(join(extDir, 'src/background/background.js'), 'utf8');
  const manifest = JSON.parse(readFileSync(join(extDir, 'public/manifest.json'), 'utf8'));

  test('manifest carries the alarms permission and is at least 2.19.53', () => {
    // Floor, not an exact pin: the vault-modal agent shares this repo and
    // bumps the version on its own releases — 2.19.53 was this feature's
    // version, 2.19.54 is already on disk from their bump on top of it.
    const [maj, min, patch] = manifest.version.split('.').map(Number);
    assert.ok(
      maj > 2 || (maj === 2 && min > 19) || (maj === 2 && min === 19 && patch >= 53),
      `expected manifest >= 2.19.53, got ${manifest.version}`,
    );
    assert.ok(manifest.permissions.includes('alarms'));
    assert.ok(manifest.permissions.includes('cookies'));
  });

  test('background listens to chrome.cookies.onChanged via isSyncCookieChange and debounces', () => {
    assert.match(background, /chrome\.cookies\?\.onChanged/);
    assert.match(background, /isSyncCookieChange\(changeInfo\.cookie\)/);
    assert.match(background, /scheduleCookieSyncPush/);
    assert.match(background, /COOKIE_SYNC_DEBOUNCE_MS/);
  });

  test('background creates the daily cookie-sync alarm and handles it', () => {
    const cookieSync = readFileSync(join(extDir, 'src/utils/cookieSync.js'), 'utf8');
    assert.match(cookieSync, /COOKIE_SYNC_ALARM_NAME = 'cookie-sync-daily'/);
    assert.match(background, /COOKIE_SYNC_ALARM_NAME/);
    assert.match(background, /periodInMinutes: 24 \* 60/);
    assert.match(background, /chrome\.alarms\?\.onAlarm/);
    assert.match(background, /pushCookieSyncNow\(\)/);
  });

  test('background exposes pushCookieSync / getCookieSyncStatus message actions', () => {
    assert.match(background, /case 'pushCookieSync'/);
    assert.match(background, /case 'getCookieSyncStatus'/);
  });

  test('the settings page has the cookie sync section', () => {
    const settings = readFileSync(join(extDir, 'src/pages/SettingsPage.jsx'), 'utf8');
    assert.match(settings, /id: 'cookies', label: 'Cookie Sync'/);
    assert.match(settings, /section === 'cookies'/);
    assert.match(settings, /Generate sync key/);
    assert.match(settings, /Push now/);
    assert.match(settings, /shown only once/);
    assert.match(settings, /QRCode\.toDataURL/);
    assert.match(settings, /useChromeStorage\('cookieSyncKey', '', 'local'\)/);
  });
});
