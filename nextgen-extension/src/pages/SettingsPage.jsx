import React, { useState, useEffect, useCallback } from 'react';
import { useNavigate } from 'react-router-dom';
import { motion, AnimatePresence } from 'framer-motion';
import {
  Save, Check, Download, Key, Image, Film, HardDrive, Box,
  Cloud, Database, FolderOpen, Settings2, Sparkles,
  ExternalLink, Loader2, Shield, Zap, CheckCircle2, AlertCircle,
  Eye, EyeOff, Clipboard, ClipboardPaste, Trash2, Send, QrCode
} from 'lucide-react';
import QRCode from 'qrcode';
import { encodeSyncKeyBase64Url, generateSyncKeyBytes } from '../utils/vaultCrypto.js';
import { useChromeStorage } from '../hooks/useChromeExtension';
import GalleryNavbar from '../components/GalleryNavbar';
import {
  IMAGE_SOURCE_OPTIONS,
  THREE_D_SOURCE_OPTIONS,
  VIDEO_SOURCE_OPTIONS,
} from '../config/providerCatalog';

const NAV = [
  { id: 'keys', label: 'API Keys', icon: Key },
  { id: 'cloud', label: 'Cloud & Database', icon: Cloud },
  { id: 'cookies', label: 'Cookie Sync', icon: Shield },
  { id: 'prefs', label: 'Preferences', icon: Sparkles },
  { id: 'links', label: 'Resources', icon: ExternalLink },
];

const CSS = `
.s-page { font-family: 'Outfit', system-ui, sans-serif; }

.s-orb{position:absolute;border-radius:50%;filter:blur(90px);pointer-events:none;will-change:transform}
.s-orb-a{width:520px;height:520px;background:oklch(from var(--color-primary) l c h / 0.07);top:-12%;right:-8%;animation:s-drift-a 26s ease-in-out infinite}
.s-orb-b{width:420px;height:420px;background:oklch(from var(--color-secondary) l c h / 0.06);bottom:-14%;left:-6%;animation:s-drift-b 32s ease-in-out infinite}
.s-orb-c{width:320px;height:320px;background:oklch(from var(--color-primary) l c h / 0.04);top:38%;left:28%;animation:s-drift-c 22s ease-in-out infinite}
@keyframes s-drift-a{0%,100%{transform:translate(0,0) scale(1)}25%{transform:translate(-50px,40px) scale(1.06)}50%{transform:translate(25px,-55px) scale(.94)}75%{transform:translate(35px,25px) scale(1.03)}}
@keyframes s-drift-b{0%,100%{transform:translate(0,0) scale(1)}25%{transform:translate(40px,-30px) scale(1.04)}50%{transform:translate(-30px,50px) scale(.96)}75%{transform:translate(-40px,-15px) scale(1.02)}}
@keyframes s-drift-c{0%,100%{transform:translate(0,0) scale(1)}33%{transform:translate(60px,-40px) scale(1.1)}66%{transform:translate(-40px,60px) scale(.9)}}

.s-grid{position:fixed;inset:0;pointer-events:none;background-image:radial-gradient(circle,oklch(from var(--color-base-content) l c h / 0.03) 1px,transparent 1px);background-size:28px 28px;z-index:0}

.s-glass{background:oklch(from var(--color-base-100) l c h / 0.45);backdrop-filter:blur(24px) saturate(1.4);-webkit-backdrop-filter:blur(24px) saturate(1.4);border:1px solid oklch(from var(--color-base-content) l c h / 0.06);border-radius:16px;position:relative;overflow:hidden;transition:border-color .3s,box-shadow .3s}
.s-glass:hover{border-color:oklch(from var(--color-base-content) l c h / 0.1)}
.s-glass::before{content:'';position:absolute;top:0;left:12%;right:12%;height:1px;background:linear-gradient(90deg,transparent,oklch(from var(--color-primary) l c h / 0.2),oklch(from var(--color-secondary) l c h / 0.15),transparent);z-index:2}
.s-glass::after{content:'';position:absolute;inset:0;border-radius:inherit;background-image:url("data:image/svg+xml,%3Csvg viewBox='0 0 256 256' xmlns='http://www.w3.org/2000/svg'%3E%3Cfilter id='n'%3E%3CfeTurbulence type='fractalNoise' baseFrequency='.7' numOctaves='4' stitchTiles='stitch'/%3E%3C/filter%3E%3Crect width='100%25' height='100%25' filter='url(%23n)'/%3E%3C/svg%3E");opacity:.018;pointer-events:none;mix-blend-mode:overlay;z-index:1}

.s-inp{width:100%;height:40px;padding:0 14px;font-size:13px;font-family:'Outfit',system-ui,sans-serif;color:var(--color-base-content);background:oklch(from var(--color-base-100) l c h / 0.35);border:1px solid oklch(from var(--color-base-content) l c h / 0.07);border-radius:10px;outline:none;transition:all .2s ease}
.s-inp:focus{border-color:oklch(from var(--color-primary) l c h / 0.4);background:oklch(from var(--color-base-100) l c h / 0.65);box-shadow:0 0 0 3px oklch(from var(--color-primary) l c h / 0.07),0 0 24px oklch(from var(--color-primary) l c h / 0.04)}
.s-inp::placeholder{color:oklch(from var(--color-base-content) l c h / 0.2)}
.s-inp::-ms-reveal{filter:brightness(0)}

.s-ta{width:100%;padding:12px 14px;font-size:13px;font-family:'Outfit',system-ui,sans-serif;color:var(--color-base-content);background:oklch(from var(--color-base-100) l c h / 0.35);border:1px solid oklch(from var(--color-base-content) l c h / 0.07);border-radius:10px;outline:none;resize:none;transition:all .2s ease;line-height:1.6}
.s-ta:focus{border-color:oklch(from var(--color-primary) l c h / 0.4);background:oklch(from var(--color-base-100) l c h / 0.65);box-shadow:0 0 0 3px oklch(from var(--color-primary) l c h / 0.07),0 0 24px oklch(from var(--color-primary) l c h / 0.04)}
.s-ta::placeholder{color:oklch(from var(--color-base-content) l c h / 0.2)}

.s-secret-preview{min-height:144px;width:100%;padding:12px 14px;font-size:12px;font-family:'Outfit',monospace;color:oklch(from var(--color-base-content) l c h / 0.62);background:oklch(from var(--color-base-100) l c h / 0.28);border:1px solid oklch(from var(--color-base-content) l c h / 0.06);border-radius:10px;line-height:1.6;white-space:pre-wrap;word-break:break-word;user-select:none}
.s-mini-btn{display:inline-flex;align-items:center;gap:6px;height:30px;padding:0 10px;border-radius:8px;font-size:11px;font-weight:600;font-family:'Outfit',system-ui,sans-serif;color:oklch(from var(--color-base-content) l c h / 0.62);background:oklch(from var(--color-base-content) l c h / 0.035);border:1px solid oklch(from var(--color-base-content) l c h / 0.065);cursor:pointer;transition:all .15s ease}
.s-mini-btn:hover{color:var(--color-base-content);background:oklch(from var(--color-base-content) l c h / 0.06)}
.s-mini-btn-danger{color:var(--color-error);background:oklch(from var(--color-error) l c h / 0.07);border-color:oklch(from var(--color-error) l c h / 0.12)}
.s-mini-btn-danger:hover{background:oklch(from var(--color-error) l c h / 0.11)}

.s-sel{width:100%;height:40px;padding:0 36px 0 14px;font-size:13px;font-family:'Outfit',system-ui,sans-serif;color:var(--color-base-content);background:oklch(from var(--color-base-100) l c h / 0.35);border:1px solid oklch(from var(--color-base-content) l c h / 0.07);border-radius:10px;outline:none;appearance:none;cursor:pointer;transition:all .2s ease;background-image:url("data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg' width='12' height='12' viewBox='0 0 24 24' fill='none' stroke='%23888' stroke-width='2' stroke-linecap='round' stroke-linejoin='round'%3E%3Cpolyline points='6 9 12 15 18 9'/%3E%3C/svg%3E");background-repeat:no-repeat;background-position:right 12px center}
.s-sel:focus{border-color:oklch(from var(--color-primary) l c h / 0.4);background-color:oklch(from var(--color-base-100) l c h / 0.65);box-shadow:0 0 0 3px oklch(from var(--color-primary) l c h / 0.07),0 0 24px oklch(from var(--color-primary) l c h / 0.04)}

.s-save{display:inline-flex;align-items:center;justify-content:center;gap:8px;height:42px;padding:0 28px;font-size:13px;font-weight:600;font-family:'Outfit',system-ui,sans-serif;letter-spacing:-.01em;color:var(--color-primary-content);background:linear-gradient(135deg,var(--color-primary),var(--color-secondary));border:none;border-radius:10px;cursor:pointer;position:relative;overflow:hidden;transition:all .2s ease;box-shadow:0 2px 20px oklch(from var(--color-primary) l c h / 0.3);min-width:150px}
.s-save:hover{transform:translateY(-1px);box-shadow:0 6px 28px oklch(from var(--color-primary) l c h / 0.4);filter:brightness(1.1)}
.s-save:active{transform:translateY(0) scale(.98)}
.s-save::after{content:'';position:absolute;inset:0;background:linear-gradient(90deg,transparent,hsl(0 0% 100%/.12),transparent);transform:translateX(-100%);animation:s-shimmer 3s infinite}
.s-save-ok{background:var(--color-success);box-shadow:0 2px 20px oklch(from var(--color-success) l c h / 0.3)}
.s-save-ok::after{display:none}
@keyframes s-shimmer{0%{transform:translateX(-100%)}100%{transform:translateX(100%)}}

.s-nav-btn{display:flex;align-items:center;gap:10px;padding:8px 12px 8px 16px;border-radius:10px;font-size:13px;font-weight:500;color:oklch(from var(--color-base-content) l c h / 0.4);cursor:pointer;transition:all .15s ease;position:relative;border:none;background:none;width:100%;text-align:left;font-family:'Outfit',system-ui,sans-serif}
.s-nav-btn:hover{color:oklch(from var(--color-base-content) l c h / 0.75);background:oklch(from var(--color-base-content) l c h / 0.03)}
.s-nav-on{color:var(--color-base-content)!important;background:oklch(from var(--color-base-content) l c h / 0.04)!important}

.s-pill{display:inline-flex;align-items:center;gap:5px;padding:4px 10px;border-radius:8px;font-size:11px;font-weight:500;font-family:'Outfit',system-ui,sans-serif}
.s-pill-ok{color:var(--color-success);background:oklch(from var(--color-success) l c h / 0.07)}
.s-pill-err{color:var(--color-error);background:oklch(from var(--color-error) l c h / 0.07)}
.s-pill-load{color:var(--color-info);background:oklch(from var(--color-info) l c h / 0.07)}
.s-pill-muted{color:oklch(from var(--color-base-content) l c h / 0.45);background:oklch(from var(--color-base-content) l c h / 0.04)}

.s-scroll{scrollbar-width:thin;scrollbar-color:oklch(from var(--color-base-content) l c h / 0.06) transparent}
.s-scroll::-webkit-scrollbar{width:5px}
.s-scroll::-webkit-scrollbar-track{background:transparent}
.s-scroll::-webkit-scrollbar-thumb{background:oklch(from var(--color-base-content) l c h / 0.06);border-radius:3px}
.s-scroll::-webkit-scrollbar-thumb:hover{background:oklch(from var(--color-base-content) l c h / 0.12)}

.s-divider{height:1px;background:linear-gradient(90deg,transparent,oklch(from var(--color-base-content) l c h / 0.06),transparent);margin:20px 0}

.s-link{display:flex;align-items:center;justify-content:between;padding:10px 12px;border-radius:10px;transition:all .15s;text-decoration:none;color:inherit}
.s-link:hover{background:oklch(from var(--color-base-content) l c h / 0.03)}

.s-kbd{display:inline-flex;align-items:center;justify-content:center;min-width:22px;height:20px;padding:0 5px;font-size:10px;font-family:'Outfit',system-ui,sans-serif;font-weight:600;color:oklch(from var(--color-base-content) l c h / 0.3);background:oklch(from var(--color-base-content) l c h / 0.04);border:1px solid oklch(from var(--color-base-content) l c h / 0.07);border-radius:5px;line-height:1}

.s-label{display:flex;align-items:center;gap:6px;margin-bottom:6px}
.s-label-text{font-size:13px;font-weight:500;color:oklch(from var(--color-base-content) l c h / 0.65)}
.s-label-icon{color:oklch(from var(--color-base-content) l c h / 0.25)}
.s-label-req{font-size:9px;font-weight:700;letter-spacing:.08em;text-transform:uppercase;color:oklch(from var(--color-primary) l c h / 0.6);background:oklch(from var(--color-primary) l c h / 0.07);padding:2px 6px;border-radius:4px}

.s-hint{font-size:11px;color:oklch(from var(--color-base-content) l c h / 0.3);line-height:1.6;margin-top:6px}

.s-backdrop{position:fixed;inset:0;z-index:0;overflow:hidden;pointer-events:none}
`;

const ease = [0.25, 0.46, 0.45, 0.94];

const stagger = {
  hidden: {},
  show: { transition: { staggerChildren: 0.04 } },
};
const fadeUp = {
  hidden: { opacity: 0, y: 10 },
  show: { opacity: 1, y: 0, transition: { duration: 0.3, ease } },
};

function Sidebar({ active, onChange }) {
  return (
    <nav className="w-52 flex-shrink-0 hidden lg:block">
      <div className="sticky top-28 space-y-0.5">
        {NAV.map(item => {
          const on = active === item.id;
          return (
            <button
              key={item.id}
              onClick={() => onChange(item.id)}
              className={`s-nav-btn ${on ? 's-nav-on' : ''}`}
            >
              {on && (
                <motion.div
                  layoutId="s-glow"
                  className="absolute left-0 top-1/2 -translate-y-1/2 w-[3px] h-4 rounded-full"
                  style={{
                    background: 'var(--color-primary)',
                    boxShadow: '0 0 10px oklch(from var(--color-primary) l c h / 0.45), 0 0 3px oklch(from var(--color-primary) l c h / 0.6)',
                  }}
                  transition={{ type: 'spring', stiffness: 500, damping: 32 }}
                />
              )}
              <item.icon className="w-4 h-4 flex-shrink-0" style={on ? { color: 'var(--color-primary)' } : undefined} />
              <span>{item.label}</span>
            </button>
          );
        })}
        <div className="mt-8 px-3 flex items-center gap-1.5">
          <span className="s-kbd">{navigator.platform?.includes('Mac') ? '⌘' : 'Ctrl'}</span>
          <span className="s-kbd">S</span>
          <span className="text-[10px] ml-1" style={{ color: 'oklch(from var(--color-base-content) l c h / 0.2)' }}>save</span>
        </div>
      </div>
    </nav>
  );
}

function MobileTabs({ active, onChange }) {
  return (
    <div className="flex lg:hidden gap-1 overflow-x-auto pb-3 mb-5 -mx-0.5 px-0.5" style={{ borderBottom: '1px solid oklch(from var(--color-base-content) l c h / 0.05)' }}>
      {NAV.map(item => {
        const on = active === item.id;
        return (
          <button
            key={item.id}
            onClick={() => onChange(item.id)}
            className="flex items-center gap-1.5 px-3 py-1.5 rounded-lg text-xs font-medium whitespace-nowrap transition-all duration-150"
            style={{
              color: on ? 'var(--color-primary)' : 'oklch(from var(--color-base-content) l c h / 0.4)',
              background: on ? 'oklch(from var(--color-primary) l c h / 0.08)' : 'transparent',
            }}
          >
            <item.icon className="w-3.5 h-3.5" />
            <span>{item.label}</span>
          </button>
        );
      })}
    </div>
  );
}

function Field({ label, hint, required, icon: Icon, children }) {
  return (
    <motion.div variants={fadeUp} className="space-y-1.5">
      <div className="s-label">
        {Icon && <Icon className="w-3.5 h-3.5 s-label-icon" />}
        <span className="s-label-text">{label}</span>
        {required && <span className="s-label-req">Required</span>}
      </div>
      {children}
      {hint && <p className="s-hint">{hint}</p>}
    </motion.div>
  );
}

function StatusPill({ status }) {
  if (!status) return null;
  const ok = status.includes('✅') || status.includes('✓');
  const err = status.includes('❌') || status.includes('⚠');
  const load = status.includes('...') || status.includes('Connecting') || status.includes('Syncing');
  const cls = ok ? 's-pill-ok' : err ? 's-pill-err' : load ? 's-pill-load' : 's-pill-muted';
  return (
    <motion.div initial={{ opacity: 0, y: -4 }} animate={{ opacity: 1, y: 0 }} exit={{ opacity: 0 }} className={`s-pill ${cls}`}>
      {load && <Loader2 className="w-3 h-3 animate-spin" />}
      {ok && <CheckCircle2 className="w-3 h-3" />}
      {err && <AlertCircle className="w-3 h-3" />}
      <span>{status}</span>
    </motion.div>
  );
}

function ResourceLink({ icon: Icon, label, href }) {
  return (
    <a href={href} target="_blank" rel="noopener noreferrer" className="s-link group">
      <div className="flex items-center gap-2.5 flex-1 min-w-0">
        <Icon className="w-4 h-4 flex-shrink-0 transition-colors" style={{ color: 'oklch(from var(--color-base-content) l c h / 0.25)' }} />
        <span className="text-[13px] truncate transition-colors" style={{ color: 'oklch(from var(--color-base-content) l c h / 0.55)' }}>{label}</span>
      </div>
      <ExternalLink className="w-3 h-3 flex-shrink-0 transition-colors" style={{ color: 'oklch(from var(--color-base-content) l c h / 0.15)' }} />
    </a>
  );
}

function maskFirebaseValue(value) {
  if (value === null || value === undefined || value === '') return value;
  if (Array.isArray(value)) return value.map(maskFirebaseValue);
  if (typeof value === 'object') {
    return Object.fromEntries(
      Object.entries(value).map(([key, childValue]) => [key, maskFirebaseValue(childValue)])
    );
  }
  return '••••••••';
}

function getMaskedFirebaseConfigText(value) {
  const text = String(value || '').trim();
  if (!text) return 'No Firebase config saved.';

  try {
    return JSON.stringify(maskFirebaseValue(JSON.parse(text)), null, 2);
  } catch {
    return text.replace(/(["']?[\w-]+["']?\s*:\s*["'])([^"']*)(["'])/g, (_match, prefix, rawValue, suffix) =>
      `${prefix}${rawValue ? '••••••••' : ''}${suffix}`
    );
  }
}

export default function SettingsPage() {
  const navigate = useNavigate();
  const [section, setSection] = useState('keys');

  const [pixvidApiKey, setPixvidApiKey] = useChromeStorage('pixvidApiKey', '', 'sync');
  const [imgbbApiKey, setImgbbApiKey] = useChromeStorage('imgbbApiKey', '', 'sync');
  const [filemoonApiKey, setFilemoonApiKey] = useChromeStorage('filemoonApiKey', '', 'sync');
  const [udropKey1, setUdropKey1] = useChromeStorage('udropKey1', '', 'sync');
  const [udropKey2, setUdropKey2] = useChromeStorage('udropKey2', '', 'sync');
  const [teraboxCookie, setTeraboxCookie] = useChromeStorage('teraboxCookie', '', 'sync');
  const [telegramBotToken, setTelegramBotToken] = useChromeStorage('telegramBotToken', '', 'sync');
  const [telegramChannel, setTelegramChannel] = useChromeStorage('telegramChannel', '', 'sync');
  const [firebaseConfigRaw] = useChromeStorage('firebaseConfigRaw', '', 'sync');
  const [neonDatabaseUrl, setNeonDatabaseUrl] = useChromeStorage('neonDatabaseUrl', '', 'sync');
  const [defaultGallerySource, setDefaultGallerySource] = useChromeStorage('defaultGallerySource', 'imgbb', 'sync');
  const [defaultVideoSource, setDefaultVideoSource] = useChromeStorage('defaultVideoSource', 'filemoon', 'sync');
  const [default3DSource, setDefault3DSource] = useChromeStorage('default3DSource', 'udrop', 'sync');
  const [downloadFolder, setDownloadFolder] = useChromeStorage('downloadFolder', '', 'sync');

  const [f, setF] = useState({
    pixvid: '', imgbb: '', filemoon: '', udrop1: '', udrop2: '', terabox: '',
    tgToken: '', tgChannel: '',
    firebase: '', neon: '', gallerySrc: 'imgbb', videoSrc: 'filemoon', threeDSrc: 'udrop', dlFolder: '',
  });
  const [saved, setSaved] = useState(false);
  const [saving, setSaving] = useState(false);
  const [cloudStatus, setCloudStatus] = useState('');
  const [exporting, setExporting] = useState(false);
  const [exportStatus, setExportStatus] = useState('');
  const [navH, setNavH] = useState(0);
  const [showFirebaseConfig, setShowFirebaseConfig] = useState(false);

  // Cookie sync (extension -> phone app, 2.19.57). The key lives in
  // chrome.storage.local only — never sync — and is shown exactly once.
  const [cookieSyncKey, setCookieSyncKey] = useChromeStorage('cookieSyncKey', '', 'local');
  const [cookieSyncLastPushAt] = useChromeStorage('cookieSyncLastPushAt', '', 'local');
  const [cookieSyncLastPushCount] = useChromeStorage('cookieSyncLastPushCount', null, 'local');
  const [cookieSyncLastPushStatus] = useChromeStorage('cookieSyncLastPushStatus', '', 'local');
  const [cookieSyncPushesToday] = useChromeStorage('cookieSyncPushesToday', null, 'local');
  const [cookieSyncLastSkip] = useChromeStorage('cookieSyncLastSkip', null, 'local');
  const [newSyncKey, setNewSyncKey] = useState('');
  const [showNewSyncKey, setShowNewSyncKey] = useState(false);
  const [syncKeyQr, setSyncKeyQr] = useState('');
  const [syncKeyCopied, setSyncKeyCopied] = useState(false);
  const [pushingSync, setPushingSync] = useState(false);
  const [pushSyncStatus, setPushSyncStatus] = useState('');

  const handleGenerateSyncKey = useCallback(async () => {
    const key = encodeSyncKeyBase64Url(generateSyncKeyBytes());
    setCookieSyncKey(key);
    setNewSyncKey(key);
    setShowNewSyncKey(true);
    setSyncKeyCopied(false);
    setPushSyncStatus('');
    try {
      setSyncKeyQr(await QRCode.toDataURL(key, { width: 200, margin: 1 }));
    } catch {
      setSyncKeyQr('');
    }
  }, [setCookieSyncKey]);

  const handleCopySyncKey = useCallback(async () => {
    if (!newSyncKey) return;
    try {
      await navigator.clipboard.writeText(newSyncKey);
      setSyncKeyCopied(true);
    } catch {}
  }, [newSyncKey]);

  const handlePushCookieSync = useCallback(async () => {
    setPushingSync(true);
    setPushSyncStatus('');
    try {
      const r = await chrome.runtime.sendMessage({ action: 'pushCookieSync' });
      if (r?.success) {
        setPushSyncStatus(
          r.data?.status === 'pushed'
            ? `Pushed ${r.data.cookieCount} session cookies.`
            : `Skipped: ${{
                unchanged: 'unchanged — same sessions as the last push.',
                'too-soon': 'too-soon — pushed less than 15 minutes ago.',
                'cap-hit': 'cap-hit — daily cap of 100 pushes reached.',
              }[r.data?.reason] || `${r.data?.reason || 'not ready'}.`}`,
        );
      } else {
        setPushSyncStatus(`Push failed: ${r?.error || 'unknown error'}`);
      }
    } catch (e) {
      setPushSyncStatus(`Push failed: ${e.message}`);
    } finally {
      setPushingSync(false);
    }
  }, []);

  const set = (k, v) => setF(prev => ({ ...prev, [k]: v }));

  useEffect(() => {
    setF({
      pixvid: pixvidApiKey || '', imgbb: imgbbApiKey || '', filemoon: filemoonApiKey || '',
      udrop1: udropKey1 || '', udrop2: udropKey2 || '', terabox: teraboxCookie || '',
      tgToken: telegramBotToken || '', tgChannel: telegramChannel || '',
      firebase: firebaseConfigRaw || '',
      neon: neonDatabaseUrl || '', gallerySrc: defaultGallerySource || 'imgbb',
      videoSrc: defaultVideoSource || 'filemoon', threeDSrc: default3DSource || 'udrop', dlFolder: downloadFolder || '',
    });
  }, [pixvidApiKey, imgbbApiKey, filemoonApiKey, udropKey1, udropKey2, teraboxCookie, telegramBotToken, telegramChannel, firebaseConfigRaw, neonDatabaseUrl, defaultGallerySource, defaultVideoSource, default3DSource, downloadFolder]);

  useEffect(() => {
    if ((downloadFolder || '').trim()) return;
    let stop = false;
    (async () => {
      try {
        const r = await chrome.runtime.sendMessage({ action: 'nativeHostCommand', command: 'get_default_video_directory', data: {} });
        if (!r?.success) return;
        const dir = (r.data?.filePath || r.data?.message || '').trim();
        if (!dir || stop) return;
        set('dlFolder', dir);
        setDownloadFolder(dir);
      } catch {}
    })();
    return () => { stop = true; };
  }, [downloadFolder, setDownloadFolder]);

  useEffect(() => {
    (async () => {
      try {
        const fc = await new Promise(r => chrome.storage.sync.get(['firebaseConfig'], r)).then(r => r.firebaseConfig);
        const hasNeon = Boolean((neonDatabaseUrl || '').trim());
        if (!fc && !hasNeon) return;
        setCloudStatus('Connecting...');
        const { StorageManager } = await import('../utils/storage.js');
        const sm = new StorageManager(); await sm.init();
        const cloud = await sm.getUserSettings();
        if (cloud) {
          let up = false;
          if (!f.pixvid && cloud.pixvidApiKey?.trim()) { set('pixvid', cloud.pixvidApiKey); setPixvidApiKey(cloud.pixvidApiKey); up = true; }
          if (!f.imgbb && cloud.imgbbApiKey?.trim()) { set('imgbb', cloud.imgbbApiKey); setImgbbApiKey(cloud.imgbbApiKey); up = true; }
          if (!f.filemoon && cloud.filemoonApiKey?.trim()) { set('filemoon', cloud.filemoonApiKey); setFilemoonApiKey(cloud.filemoonApiKey); up = true; }
          if (!f.udrop1 && cloud.udropKey1?.trim()) { set('udrop1', cloud.udropKey1); setUdropKey1(cloud.udropKey1); up = true; }
          if (!f.udrop2 && cloud.udropKey2?.trim()) { set('udrop2', cloud.udropKey2); setUdropKey2(cloud.udropKey2); up = true; }
          if (!f.terabox && cloud.teraboxCookie?.trim()) { set('terabox', cloud.teraboxCookie); setTeraboxCookie(cloud.teraboxCookie); up = true; }
          if (!f.tgToken && cloud.telegramBotToken?.trim()) { set('tgToken', cloud.telegramBotToken); setTelegramBotToken(cloud.telegramBotToken); up = true; }
          if (!f.tgChannel && cloud.telegramChannel?.trim()) { set('tgChannel', cloud.telegramChannel); setTelegramChannel(cloud.telegramChannel); up = true; }
          if (cloud.defaultGallerySource?.trim()) { set('gallerySrc', cloud.defaultGallerySource); setDefaultGallerySource(cloud.defaultGallerySource); up = true; }
          if (cloud.defaultVideoSource?.trim()) { set('videoSrc', cloud.defaultVideoSource); setDefaultVideoSource(cloud.defaultVideoSource); up = true; }
          if (cloud.default3DSource?.trim()) { set('threeDSrc', cloud.default3DSource); setDefault3DSource(cloud.default3DSource); up = true; }
          setCloudStatus(up ? '✅ Synced from cloud' : '✓ Up to date');
        } else {
          setCloudStatus('No cloud settings found');
        }
      } catch { setCloudStatus('❌ Sync failed'); }
    })();
    // eslint-disable-next-line react-hooks/exhaustive-deps -- intentionally runs only when cloud credentials change; form state f is a one-time snapshot used to fill only empty fields, re-running on every keystroke would refetch cloud settings
  }, [firebaseConfigRaw, neonDatabaseUrl, setDefault3DSource, setDefaultGallerySource, setDefaultVideoSource, setFilemoonApiKey, setImgbbApiKey, setPixvidApiKey, setTelegramBotToken, setTelegramChannel, setTeraboxCookie, setUdropKey1, setUdropKey2]);

  const handleSave = useCallback(async () => {
    setSaving(true);
    try {
      if (f.firebase) {
        let cfg;
        try { cfg = JSON.parse(f.firebase); } catch {
          const ex = k => { const m = f.firebase.match(new RegExp(`["']?${k}["']?\\s*:\\s*["']([^"']+)["']`, 'i')); return m?.[1]; };
          cfg = { apiKey: ex('apiKey'), authDomain: ex('authDomain'), projectId: ex('projectId'), storageBucket: ex('storageBucket'), messagingSenderId: ex('messagingSenderId'), appId: ex('appId'), measurementId: ex('measurementId') };
          Object.keys(cfg).forEach(k => { if (!cfg[k]) delete cfg[k]; });
        }
        if (!cfg.apiKey || !cfg.projectId) { alert('Firebase config missing critical fields'); setSaving(false); return; }
        await chrome.storage.sync.set({ firebaseConfig: cfg, firebaseConfigRaw: f.firebase });
      }
      const nUrl = f.neon.trim();
      await chrome.storage.sync.set({ neonDatabaseUrl: nUrl });
      setPixvidApiKey(f.pixvid); setImgbbApiKey(f.imgbb); setFilemoonApiKey(f.filemoon);
      setUdropKey1(f.udrop1); setUdropKey2(f.udrop2); setTeraboxCookie(f.terabox);
      setTelegramBotToken(f.tgToken); setTelegramChannel(f.tgChannel);
      setDefaultGallerySource(f.gallerySrc); setDefaultVideoSource(f.videoSrc); setDefault3DSource(f.threeDSrc);
      setDownloadFolder(f.dlFolder); setNeonDatabaseUrl(nUrl);
      try {
        const fc = await new Promise(r => chrome.storage.sync.get(['firebaseConfig'], r)).then(r => r.firebaseConfig);
        if ((nUrl || fc) && (f.pixvid || f.imgbb || f.filemoon || f.udrop1 || f.udrop2 || f.terabox || f.tgToken || f.tgChannel || f.gallerySrc || f.videoSrc || f.threeDSrc)) {
          setCloudStatus('Syncing...');
          const { StorageManager } = await import('../utils/storage.js');
          const sm = new StorageManager(); await sm.init();
          const s = {};
          if (f.pixvid) s.pixvidApiKey = f.pixvid;
          if (f.imgbb) s.imgbbApiKey = f.imgbb;
          if (f.filemoon) s.filemoonApiKey = f.filemoon;
          if (f.udrop1) s.udropKey1 = f.udrop1;
          if (f.udrop2) s.udropKey2 = f.udrop2;
          if (f.terabox) s.teraboxCookie = f.terabox;
          if (f.tgToken) s.telegramBotToken = f.tgToken;
          if (f.tgChannel) s.telegramChannel = f.tgChannel;
          if (f.gallerySrc) s.defaultGallerySource = f.gallerySrc;
          if (f.videoSrc) s.defaultVideoSource = f.videoSrc;
          if (f.threeDSrc) s.default3DSource = f.threeDSrc;
          if (Object.keys(s).length) { await sm.saveUserSettings(s); setCloudStatus('✅ Synced to cloud'); }
          else setCloudStatus('Nothing to sync');
        }
      } catch { setCloudStatus('⚠️ Local saved, cloud sync failed'); }
      setSaved(true); setTimeout(() => setSaved(false), 2500);
    } finally { setSaving(false); }
  }, [f, setDefault3DSource, setDefaultGallerySource, setDefaultVideoSource, setDownloadFolder, setFilemoonApiKey, setImgbbApiKey, setNeonDatabaseUrl, setPixvidApiKey, setTelegramBotToken, setTelegramChannel, setTeraboxCookie, setUdropKey1, setUdropKey2]);

  // The source dropdowns save the moment they change: a dropdown is a
  // single-click choice, and the old Save-only flow silently dropped the
  // change when the user navigated away — 2026-11-25, the user set the
  // video source to terabox, never pressed Save, and playback kept using
  // telegram. The cloud copy is updated too, or the next visit's
  // cloud-load would overwrite the local choice back.
  const saveSourcePref = useCallback(async (field, setter, cloudKey, value) => {
    set(field, value);
    setter(value);
    setSaved(true);
    setTimeout(() => setSaved(false), 2500);
    try {
      const fc = await new Promise(r => chrome.storage.sync.get(['firebaseConfig'], r)).then(r => r.firebaseConfig);
      const nUrl = (neonDatabaseUrl || '').trim();
      if (nUrl || fc) {
        const { StorageManager } = await import('../utils/storage.js');
        const sm = new StorageManager(); await sm.init();
        await sm.saveUserSettings({ [cloudKey]: value });
        setCloudStatus('✅ Synced to cloud');
      }
    } catch { setCloudStatus('⚠️ Saved locally, cloud sync failed'); }
  }, [neonDatabaseUrl]);

  useEffect(() => {
    const onKey = e => { if ((e.ctrlKey || e.metaKey) && e.key === 's') { e.preventDefault(); if (!saving && section !== 'links') handleSave(); } };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [handleSave, saving, section]);

  const handleExport = async () => {
    setExporting(true); setExportStatus('Preparing...');
    try {
      const r = await chrome.runtime.sendMessage({ action: 'exportFirestoreBackup' });
      if (!r?.success || !r?.data) throw new Error(r?.error || 'Export failed');
      const ts = new Date().toISOString().replace(/[:.]/g, '-');
      const name = `imgvault-backup-${ts}.json`;
      const blob = new Blob([JSON.stringify(r.data, null, 2)], { type: 'application/json' });
      const url = URL.createObjectURL(blob);
      const a = Object.assign(document.createElement('a'), { href: url, download: name });
      document.body.appendChild(a); a.click(); a.remove(); URL.revokeObjectURL(url);
      setExportStatus(`Exported ${name}`);
    } catch (e) { setExportStatus(`Failed: ${e.message}`); }
    finally { setExporting(false); }
  };

  const handlePasteFirebaseConfig = async () => {
    try {
      const text = await navigator.clipboard.readText();
      set('firebase', text);
      setShowFirebaseConfig(true);
      setCloudStatus('Firebase config pasted');
    } catch {
      setCloudStatus('⚠️ Clipboard read failed');
    }
  };

  const handleCopyFirebaseConfig = async () => {
    try {
      await navigator.clipboard.writeText(f.firebase || '');
      setCloudStatus('Firebase config copied');
    } catch {
      setCloudStatus('⚠️ Clipboard copy failed');
    }
  };

  const sectionContent = (
    <AnimatePresence mode="wait">
      <motion.div
        key={section}
        initial={{ opacity: 0, y: 10, filter: 'blur(4px)' }}
        animate={{ opacity: 1, y: 0, filter: 'blur(0px)', transition: { duration: 0.3, ease } }}
        exit={{ opacity: 0, y: -8, filter: 'blur(4px)', transition: { duration: 0.15 } }}
      >
        {section === 'keys' && (
          <motion.div variants={stagger} initial="hidden" animate="show" className="space-y-5">
            <motion.div variants={fadeUp}>
              <h2 className="text-[17px] font-semibold tracking-tight" style={{ color: 'var(--color-base-content)' }}>API Keys</h2>
              <p className="text-[13px] mt-1" style={{ color: 'oklch(from var(--color-base-content) l c h / 0.35)' }}>Authentication credentials for upload services</p>
            </motion.div>
            <div className="s-divider" />
            <Field label="Pixvid API Key" icon={Zap} hint="Image host for compressed-quality uploads">
              <input className="s-inp" type="password" value={f.pixvid} onChange={e => set('pixvid', e.target.value)} placeholder="Enter your Pixvid API key" />
            </Field>
            <Field label="ImgBB API Key" icon={Image} hint="Optional fallback image host for original quality uploads">
              <input className="s-inp" type="password" value={f.imgbb} onChange={e => set('imgbb', e.target.value)} placeholder="Enter your ImgBB API key" />
            </Field>
            <div className="s-divider" />
            <div className="grid grid-cols-1 sm:grid-cols-2 gap-4">
              <Field label="Filemoon API Key" icon={Film}>
                <input className="s-inp" type="password" value={f.filemoon} onChange={e => set('filemoon', e.target.value)} placeholder="For video uploads" />
              </Field>
              <Field label="UDrop Key 1" icon={HardDrive}>
                <input className="s-inp" type="password" value={f.udrop1} onChange={e => set('udrop1', e.target.value)} placeholder="64 characters" />
              </Field>
            </div>
            <Field label="UDrop Key 2" icon={HardDrive}>
              <input className="s-inp" type="password" value={f.udrop2} onChange={e => set('udrop2', e.target.value)} placeholder="64 characters" />
            </Field>
            <Field label="TeraBox Cookie" icon={HardDrive} hint="Optional. If blank, ImgVault reads your logged-in TeraBox session cookie from the browser automatically. Paste only if you want to override it (e.g. from another device).">
              <input className="s-inp" style={{ fontFamily: "'Outfit', monospace", fontSize: 12 }} type="password" value={f.terabox} onChange={e => set('terabox', e.target.value)} placeholder="ndus=...; browserid=...; lang=..." />
            </Field>
            <div className="grid grid-cols-1 sm:grid-cols-2 gap-4">
              <Field label="Telegram Bot Token" icon={Send} hint="Bot API token. Never stored in media rows or in a URL.">
                <input className="s-inp" type="password" value={f.tgToken} onChange={e => set('tgToken', e.target.value)} placeholder="123456789:AA..." />
              </Field>
              <Field label="Telegram Channel" icon={Send} hint="Public channel username, no @. The bot must be an admin there (post + delete rights).">
                <input className="s-inp" type="text" value={f.tgChannel} onChange={e => set('tgChannel', e.target.value)} placeholder="channelusername" />
              </Field>
            </div>
            <div className="s-divider" />
            <Field label="Video Download Folder" icon={FolderOpen} hint="Leave blank to auto-detect your Windows Videos folder. Use double backslashes if setting manually.">
              <input className="s-inp" style={{ fontFamily: "'Outfit', monospace", fontSize: 12 }} type="text" value={f.dlFolder} onChange={e => set('dlFolder', e.target.value)} placeholder="C:\Users\You\Videos" />
            </Field>
          </motion.div>
        )}

        {section === 'cloud' && (
          <motion.div variants={stagger} initial="hidden" animate="show" className="space-y-5">
            <motion.div variants={fadeUp} className="flex items-start justify-between gap-3 flex-wrap">
              <div>
                <h2 className="text-[17px] font-semibold tracking-tight" style={{ color: 'var(--color-base-content)' }}>Cloud & Database</h2>
                <p className="text-[13px] mt-1" style={{ color: 'oklch(from var(--color-base-content) l c h / 0.35)' }}>Sync settings across devices</p>
              </div>
              <AnimatePresence><StatusPill status={cloudStatus} /></AnimatePresence>
            </motion.div>
            <div className="s-divider" />
            <Field label="Firebase Config" icon={Shield} hint="Paste JSON from Firebase Console → Project Settings → General → Your apps">
              <div className="flex flex-wrap gap-2 mb-2">
                <button type="button" className="s-mini-btn" onClick={() => setShowFirebaseConfig(value => !value)}>
                  {showFirebaseConfig ? <EyeOff className="w-3.5 h-3.5" /> : <Eye className="w-3.5 h-3.5" />}
                  {showFirebaseConfig ? 'Hide' : 'Reveal'}
                </button>
                <button type="button" className="s-mini-btn" onClick={handlePasteFirebaseConfig}>
                  <ClipboardPaste className="w-3.5 h-3.5" />
                  Paste
                </button>
                <button type="button" className="s-mini-btn" onClick={handleCopyFirebaseConfig} disabled={!f.firebase}>
                  <Clipboard className="w-3.5 h-3.5" />
                  Copy
                </button>
                <button type="button" className="s-mini-btn s-mini-btn-danger" onClick={() => set('firebase', '')} disabled={!f.firebase}>
                  <Trash2 className="w-3.5 h-3.5" />
                  Clear
                </button>
              </div>
              {showFirebaseConfig ? (
                <textarea className="s-ta" rows={6} value={f.firebase} onChange={e => set('firebase', e.target.value)} placeholder={'{ "apiKey": "...", "projectId": "...", ... }'} style={{ fontFamily: "'Outfit', monospace", fontSize: 12 }} />
              ) : (
                <pre className="s-secret-preview">{getMaskedFirebaseConfigText(f.firebase)}</pre>
              )}
            </Field>
            <Field label="Neon Database URL" icon={Database} hint="If set, ImgVault uses Neon DB. Otherwise falls back to Firebase.">
              <input className="s-inp" type="password" value={f.neon} onChange={e => set('neon', e.target.value)} placeholder="postgresql://user:pass@ep-xxx.neon.tech/db" style={{ fontFamily: "'Outfit', monospace", fontSize: 12 }} />
            </Field>
            <div className="s-divider" />
            <motion.div variants={fadeUp} className="flex items-center justify-between gap-4 p-4 rounded-xl" style={{ background: 'oklch(from var(--color-base-content) l c h / 0.02)', border: '1px solid oklch(from var(--color-base-content) l c h / 0.05)' }}>
              <div>
                <p className="text-[13px] font-medium" style={{ color: 'oklch(from var(--color-base-content) l c h / 0.65)' }}>Full Firestore Backup</p>
                <p className="text-[11px] mt-0.5" style={{ color: 'oklch(from var(--color-base-content) l c h / 0.3)' }}>Export all collections to a local JSON file</p>
              </div>
              <button
                onClick={handleExport}
                disabled={exporting}
                className="flex items-center gap-1.5 h-8 px-3 rounded-lg text-[12px] font-medium transition-all duration-150"
                style={{
                  background: 'oklch(from var(--color-base-content) l c h / 0.04)',
                  border: '1px solid oklch(from var(--color-base-content) l c h / 0.07)',
                  color: 'oklch(from var(--color-base-content) l c h / 0.55)',
                  opacity: exporting ? 0.5 : 1,
                }}
              >
                {exporting ? <Loader2 className="w-3.5 h-3.5 animate-spin" /> : <Download className="w-3.5 h-3.5" />}
                <span>{exporting ? 'Exporting...' : 'Export'}</span>
              </button>
            </motion.div>
            {exportStatus && <motion.p variants={fadeUp} className="text-[11px] font-medium" style={{ color: 'oklch(from var(--color-base-content) l c h / 0.35)' }}>{exportStatus}</motion.p>}
          </motion.div>
        )}

        {section === 'cookies' && (
          <motion.div variants={stagger} initial="hidden" animate="show" className="space-y-5">
            <motion.div variants={fadeUp} className="flex items-start justify-between gap-3 flex-wrap">
              <div>
                <h2 className="text-[17px] font-semibold tracking-tight" style={{ color: 'var(--color-base-content)' }}>Cookie sync</h2>
                <p className="text-[13px] mt-1" style={{ color: 'oklch(from var(--color-base-content) l c h / 0.35)' }}>Send your logged-in Instagram / Facebook / YouTube sessions to the phone app, so it can download restricted reels</p>
              </div>
            </motion.div>
            <div className="s-divider" />
            <Field label="Sync key" icon={Key} hint="One key for this browser and your phone. Only the allowlisted session cookies are ever pushed (Instagram sessionid, ds_user_id, csrftoken; Facebook c_user, xs, sb; YouTube/Google SID, HSID, SSID, APISID, SAPISID) — never a full cookie dump. Neon only ever sees an opaque encrypted blob.">
              <div className="flex flex-wrap gap-2 mb-2">
                <button type="button" className="s-mini-btn" onClick={handleGenerateSyncKey}>
                  <Key className="w-3.5 h-3.5" />
                  {cookieSyncKey ? 'Generate a new key' : 'Generate sync key'}
                </button>
                <button type="button" className="s-mini-btn" onClick={handlePushCookieSync} disabled={pushingSync || !cookieSyncKey}>
                  {pushingSync ? <Loader2 className="w-3.5 h-3.5 animate-spin" /> : <Send className="w-3.5 h-3.5" />}
                  {pushingSync ? 'Pushing...' : 'Push now'}
                </button>
              </div>
              <p className="text-[12px] mt-1" style={{ color: cookieSyncKey ? 'var(--color-success)' : 'oklch(from var(--color-base-content) l c h / 0.45)' }}>
                {cookieSyncKey ? 'Sync key is set. Sessions push automatically when they change (at most every 15 minutes, max 100/day), and once a day.' : 'No sync key yet — generate one to start syncing.'}
              </p>
              {newSyncKey && (
                <div className="mt-3 p-4 rounded-xl" style={{ background: 'oklch(from var(--color-error) l c h / 0.06)', border: '1px solid oklch(from var(--color-error) l c h / 0.15)' }}>
                  <p className="text-[13px] font-semibold" style={{ color: 'var(--color-error)' }}>Save this key NOW — it is shown only once.</p>
                  <p className="text-[12px] mt-1 leading-relaxed" style={{ color: 'oklch(from var(--color-base-content) l c h / 0.55)' }}>Scan the QR code in the phone app, or copy the key and paste it there. Anyone holding this key can decrypt your sessions — it is as powerful as your logins. Never send it anywhere except to your own phone.</p>
                  <div className="flex flex-wrap gap-2 mt-3">
                    <button type="button" className="s-mini-btn" onClick={() => setShowNewSyncKey(value => !value)}>
                      {showNewSyncKey ? <EyeOff className="w-3.5 h-3.5" /> : <Eye className="w-3.5 h-3.5" />}
                      {showNewSyncKey ? 'Hide' : 'Show'}
                    </button>
                    <button type="button" className="s-mini-btn" onClick={handleCopySyncKey} disabled={!showNewSyncKey}>
                      <Clipboard className="w-3.5 h-3.5" />
                      {syncKeyCopied ? 'Copied' : 'Copy'}
                    </button>
                    <button type="button" className="s-mini-btn" onClick={() => { setNewSyncKey(''); setSyncKeyQr(''); }}>
                      I&apos;ve saved it
                    </button>
                  </div>
                  {showNewSyncKey && (
                    <pre className="s-secret-preview mt-3" style={{ userSelect: 'text' }}>{newSyncKey}</pre>
                  )}
                  {syncKeyQr && (
                    <div className="mt-3 flex items-center gap-3">
                      <img src={syncKeyQr} alt="Sync key QR code" width={200} height={200} style={{ background: '#fff', borderRadius: 8, padding: 4 }} />
                      <p className="text-[12px] leading-relaxed" style={{ color: 'oklch(from var(--color-base-content) l c h / 0.55)' }}><QrCode className="w-3.5 h-3.5 inline-block mr-1" />Scan this in the phone app to enter the key without typing it.</p>
                    </div>
                  )}
                </div>
              )}
            </Field>
            <div className="s-divider" />
            <motion.div variants={fadeUp}>
              <p className="text-[13px] font-medium" style={{ color: 'oklch(from var(--color-base-content) l c h / 0.65)' }}>Last push</p>
              <p className="text-[12px] mt-1" style={{ color: 'oklch(from var(--color-base-content) l c h / 0.45)' }}>
                {cookieSyncLastPushAt
                  ? `${new Date(cookieSyncLastPushAt).toLocaleString()} — ${cookieSyncLastPushCount ?? '?'} session cookies (${cookieSyncLastPushStatus || 'pushed'})`
                  : 'Never pushed yet.'}
              </p>
              <p className="text-[12px] mt-1" style={{ color: 'oklch(from var(--color-base-content) l c h / 0.45)' }}>
                {`Pushes today: ${cookieSyncPushesToday?.day === new Date().toISOString().slice(0, 10) ? cookieSyncPushesToday.count || 0 : 0} / 100 — unchanged sessions never push.`}
              </p>
              {cookieSyncLastSkip?.reason && (
                <p className="text-[12px] mt-1" style={{ color: 'oklch(from var(--color-base-content) l c h / 0.45)' }}>
                  {`Last skipped ${cookieSyncLastSkip.at ? new Date(cookieSyncLastSkip.at).toLocaleString() : ''} — ${cookieSyncLastSkip.reason}.`}
                </p>
              )}
              {pushSyncStatus && <p className="text-[12px] font-medium mt-2" style={{ color: 'oklch(from var(--color-base-content) l c h / 0.55)' }}>{pushSyncStatus}</p>}
            </motion.div>
          </motion.div>
        )}

        {section === 'prefs' && (
          <motion.div variants={stagger} initial="hidden" animate="show" className="space-y-5">
            <motion.div variants={fadeUp}>
              <h2 className="text-[17px] font-semibold tracking-tight" style={{ color: 'var(--color-base-content)' }}>Preferences</h2>
              <p className="text-[13px] mt-1" style={{ color: 'oklch(from var(--color-base-content) l c h / 0.35)' }}>Default sources for gallery display</p>
            </motion.div>
            <div className="s-divider" />
            <Field label="Default Image Source" icon={Image}>
              <select className="s-sel" value={f.gallerySrc} onChange={e => saveSourcePref('gallerySrc', setDefaultGallerySource, 'defaultGallerySource', e.target.value)}>
                {IMAGE_SOURCE_OPTIONS.map((option) => (
                  <option key={option.value} value={option.value}>
                    {option.label}
                  </option>
                ))}
              </select>
            </Field>
            <Field label="Default Video Source" icon={Film}>
              <select className="s-sel" value={f.videoSrc} onChange={e => saveSourcePref('videoSrc', setDefaultVideoSource, 'defaultVideoSource', e.target.value)}>
                {VIDEO_SOURCE_OPTIONS.map((option) => (
                  <option key={option.value} value={option.value}>
                    {option.label}
                  </option>
                ))}
              </select>
            </Field>
            <Field label="Default 3D Source" icon={Box} hint="Which host the 3D viewer and Resolve 3D tab prefer when a scene is on both UDrop and TeraBox.">
              <select className="s-sel" value={f.threeDSrc} onChange={e => saveSourcePref('threeDSrc', setDefault3DSource, 'default3DSource', e.target.value)}>
                {THREE_D_SOURCE_OPTIONS.map((option) => (
                  <option key={option.value} value={option.value}>
                    {option.label}
                  </option>
                ))}
              </select>
            </Field>
          </motion.div>
        )}

        {section === 'links' && (
          <motion.div variants={stagger} initial="hidden" animate="show" className="space-y-4">
            <motion.div variants={fadeUp}>
              <h2 className="text-[17px] font-semibold tracking-tight" style={{ color: 'var(--color-base-content)' }}>Resources</h2>
              <p className="text-[13px] mt-1" style={{ color: 'oklch(from var(--color-base-content) l c h / 0.35)' }}>Where to get API keys and credentials</p>
            </motion.div>
            <div className="s-divider" />
            <motion.div variants={fadeUp} className="space-y-0.5">
              <ResourceLink icon={Zap} label="Get Pixvid API Key" href="https://pixvid.org/settings/api" />
              <ResourceLink icon={Image} label="Get ImgBB API Key" href="https://api.imgbb.com" />
              <ResourceLink icon={Film} label="Get Filemoon API Key" href="https://byse.sx/settings" />
              <ResourceLink icon={HardDrive} label="Get UDrop API Keys" href="https://www.udrop.com/account/edit" />
              <ResourceLink icon={Cloud} label="Firebase Console" href="https://console.firebase.google.com" />
            </motion.div>
          </motion.div>
        )}
      </motion.div>
    </AnimatePresence>
  );

  return (
    <div className="min-h-screen s-page" style={{ background: 'var(--color-base-200)', color: 'var(--color-base-content)' }}>
      <style>{CSS}</style>

      {/* ── Background ── */}
      <div className="s-backdrop">
        <div className="s-grid" />
        <div className="s-orb s-orb-a" />
        <div className="s-orb s-orb-b" />
        <div className="s-orb s-orb-c" />
      </div>

      {/* ── Navbar ── */}
      <GalleryNavbar
        navigate={navigate} images={[]} reload={() => {}} toggleSelectionMode={() => {}}
        selectionMode={false} collectionsLoading={false} collections={[]} trashLoading={false}
        trashedImages={[]} openUploadModal={() => {}} searchQuery="" setSearchQuery={() => {}}
        selectedImages={new Set()} selectAll={() => {}} filteredImages={[]} deselectAll={() => {}}
        setShowBulkDeleteConfirm={() => {}} isDeleting={false} onHeightChange={setNavH} isSettingsPage={true}
      />
      <div style={{ height: navH ? `${navH + 8}px` : '90px' }} />

      {/* ── Page ── */}
      <div className="relative z-10 max-w-4xl mx-auto w-full px-4 sm:px-6 lg:px-8 pb-20">
        {/* Header */}
        <motion.div
          initial={{ opacity: 0, y: -6 }}
          animate={{ opacity: 1, y: 0, transition: { duration: 0.5, ease } }}
          className="pt-2 pb-7"
        >
          <div className="flex items-center gap-3">
            <div
              className="flex items-center justify-center w-9 h-9 rounded-xl"
              style={{
                background: 'linear-gradient(135deg, oklch(from var(--color-primary) l c h / 0.15), oklch(from var(--color-secondary) l c h / 0.12))',
                border: '1px solid oklch(from var(--color-primary) l c h / 0.1)',
              }}
            >
              <Settings2 className="w-[18px] h-[18px]" style={{ color: 'var(--color-primary)' }} />
            </div>
            <h1
              className="text-[18px] font-bold tracking-tight"
              style={{
                background: 'linear-gradient(135deg, var(--color-primary), var(--color-secondary))',
                WebkitBackgroundClip: 'text',
                WebkitTextFillColor: 'transparent',
              }}
            >
              Settings
            </h1>
          </div>
        </motion.div>

        {/* Body */}
        <div className="flex gap-8">
          <Sidebar active={section} onChange={setSection} />

          <motion.div
            className="flex-1 min-w-0"
            initial={{ opacity: 0, y: 12 }}
            animate={{ opacity: 1, y: 0, transition: { duration: 0.4, delay: 0.1, ease } }}
          >
            <MobileTabs active={section} onChange={setSection} />

            <div className="s-glass p-6 sm:p-8 s-scroll">
              {sectionContent}

              {section !== 'links' && (
                <div className="mt-8 pt-5" style={{ borderTop: '1px solid oklch(from var(--color-base-content) l c h / 0.05)' }}>
                  <button
                    onClick={handleSave}
                    disabled={saving}
                    className={`s-save ${saved ? 's-save-ok' : ''}`}
                  >
                    <AnimatePresence mode="wait">
                      {saving ? (
                        <motion.span key="saving" initial={{ opacity: 0 }} animate={{ opacity: 1 }} exit={{ opacity: 0 }} className="flex items-center gap-1.5">
                          <Loader2 className="w-4 h-4 animate-spin" /> Saving...
                        </motion.span>
                      ) : saved ? (
                        <motion.span key="saved" initial={{ opacity: 0, scale: 0.9 }} animate={{ opacity: 1, scale: 1 }} exit={{ opacity: 0 }} className="flex items-center gap-1.5">
                          <Check className="w-4 h-4" /> Saved
                        </motion.span>
                      ) : (
                        <motion.span key="save" initial={{ opacity: 0 }} animate={{ opacity: 1 }} exit={{ opacity: 0 }} className="flex items-center gap-1.5">
                          <Save className="w-4 h-4" /> Save Changes
                        </motion.span>
                      )}
                    </AnimatePresence>
                  </button>
                </div>
              )}
            </div>
          </motion.div>
        </div>
      </div>
    </div>
  );
}
