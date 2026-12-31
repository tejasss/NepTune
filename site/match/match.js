'use strict';
// A long link holds the whole card. A short one is opened here (../assets/sealed.js) and the app is handed
// the card itself, so versions that don't know short links can take it.
const code = location.hash.slice(1);
const byId = (id) => document.getElementById(id);
const say = (text) => { byId('message').textContent = text; };
const INCOMPLETE = 'This link is incomplete. Ask your friend to send their Taste Match again.';
const isCard = (s) => /^[A-Za-z0-9_-]{16,2000}$/.test(s);

async function short() {
  const invitation = byId('message').textContent;
  say('Opening your friend’s link…');
  const { text, why } = await openSealed(code, 'opentune/taste/link/1');
  if (why === 'gone') return say('This link has run out. Ask your friend to send a new one.');
  if (why === 'no-answer') {
    // The app may still get through.
    say('This page couldn’t reach NepTune’s server. Check your connection and open the link again, or try it in the app.');
    return offerApp(byId('open'), 'match', code);
  }
  if (why || !isCard(text)) return say(INCOMPLETE);
  say(invitation);
  byId('help').textContent = 'The card was locked on your friend’s phone, and only this link unlocks it.';
  byId('help').hidden = false;
  offerApp(byId('open'), 'match', text);
}

// A whole card is always longer than 32 characters.
if (isShortLink(code)) short();
else if (isCard(code)) { offerApp(byId('open'), 'match', code); byId('help').hidden = false; }
else say(INCOMPLETE);
