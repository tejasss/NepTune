'use strict';
// What comes after the # is never sent to the website server. A long link holds the whole card. A short
// one holds where the card waits, sealed, on NepTune's server (10 characters) and the key to it (22):
// only the first part is asked for, and the card is unlocked here. The app does the same (TasteLinks.kt);
// it's done here too so versions that don't know short links are handed the card itself.
const SERVER = 'https://neptune-server-pi.vercel.app/v1/links/';
const LABEL = 'opentune/taste/link/1';
const code = location.hash.slice(1);
const byId = (id) => document.getElementById(id);
const say = (text) => { byId('message').textContent = text; };

function offer(card) {
  const link = byId('open');
  link.href = /Android/i.test(navigator.userAgent)
    ? `intent://match/${card}#Intent;scheme=opentune;package=com.opentune;end`
    : `opentune://match/${card}`;
  link.hidden = false;
}

async function unlock(sealed, secret) {
  const text = new TextEncoder();
  const bytes = Uint8Array.from(atob(sealed.replace(/-/g, '+').replace(/_/g, '/')), (c) => c.charCodeAt(0));
  const base = await crypto.subtle.importKey('raw', text.encode(secret), 'HKDF', false, ['deriveKey']);
  const key = await crypto.subtle.deriveKey({ name: 'HKDF', hash: 'SHA-256', salt: new Uint8Array(32), info: text.encode(LABEL) }, base, { name: 'AES-GCM', length: 256 }, false, ['decrypt']);
  const plain = await crypto.subtle.decrypt({ name: 'AES-GCM', iv: bytes.slice(0, 12), additionalData: text.encode(LABEL) }, key, bytes.slice(12));
  return new TextDecoder().decode(plain);
}

const INCOMPLETE = 'This link is incomplete. Ask your friend to send their Taste Match again.';
const isCard = (s) => /^[A-Za-z0-9_-]{16,2000}$/.test(s);

async function short() {
  const invitation = byId('message').textContent;
  say('Opening your friend’s link…');
  let reply;
  try {
    reply = await fetch(SERVER + code.slice(0, 10), { credentials: 'omit', referrerPolicy: 'no-referrer', signal: AbortSignal.timeout(12000) });
    if (reply.status === 404) return say('This link has run out. Ask your friend to send a new one.');
    if (!reply.ok) throw new Error(String(reply.status));
    reply = await reply.json();
  } catch {
    // The app may still get through.
    say('This page couldn’t reach NepTune’s server. Check your connection and open the link again, or try it in the app.');
    return offer(code);
  }
  try {
    const card = await unlock(reply.data, code.slice(10));
    if (!isCard(card)) throw new Error('not a card');
    say(invitation);
    byId('help').textContent = 'The card was locked on your friend’s phone, and only this link unlocks it.';
    byId('help').hidden = false;
    offer(card);
  } catch { say(INCOMPLETE); }
}

// A whole card is always longer than 32 characters.
if (/^[A-Za-z0-9]{32}$/.test(code)) short();
else if (isCard(code)) { offer(code); byId('help').hidden = false; }
else say(INCOMPLETE);
