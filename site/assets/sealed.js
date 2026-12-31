'use strict';
// Opens NepTune's short links in the browser, as the app does (SealedLinks.kt). What comes after the # is
// where something waits, sealed, on NepTune's server (10 characters) and the key to it (22). The browser
// never sends that part to this website; only the first ten are asked for, and it's unlocked here.
const SEALED_SERVER = 'https://neptune-server-pi.vercel.app/v1/links/';
const isShortLink = (code) => /^[A-Za-z0-9]{32}$/.test(code);
const fromBase64 = (s) => Uint8Array.from(atob(s.replace(/-/g, '+').replace(/_/g, '/')), (c) => c.charCodeAt(0));

/** { text }, or { why }: 'gone', 'no-answer' or 'broken'. */
async function openSealed(code, label) {
  let sealed;
  try {
    const reply = await fetch(SEALED_SERVER + code.slice(0, 10), { credentials: 'omit', referrerPolicy: 'no-referrer', signal: AbortSignal.timeout(12000) });
    if (reply.status === 404) return { why: 'gone' };
    if (!reply.ok) return { why: 'no-answer' };
    sealed = (await reply.json()).data;
  } catch { return { why: 'no-answer' }; }
  try {
    const text = new TextEncoder();
    const bytes = fromBase64(sealed);
    const base = await crypto.subtle.importKey('raw', text.encode(code.slice(10)), 'HKDF', false, ['deriveKey']);
    const key = await crypto.subtle.deriveKey({ name: 'HKDF', hash: 'SHA-256', salt: new Uint8Array(32), info: text.encode(label) }, base, { name: 'AES-GCM', length: 256 }, false, ['decrypt']);
    const plain = await crypto.subtle.decrypt({ name: 'AES-GCM', iv: bytes.slice(0, 12), additionalData: text.encode(label) }, key, bytes.slice(12));
    return { text: new TextDecoder().decode(plain) };
  } catch { return { why: 'broken' }; }
}

/** Points the page's button at the app: opentune://<page>/<code>. */
function offerApp(link, page, code) {
  link.href = /Android/i.test(navigator.userAgent)
    ? `intent://${page}/${code}#Intent;scheme=opentune;package=com.opentune;end`
    : `opentune://${page}/${code}`;
  link.hidden = false;
}
