'use strict';
// The card stays in the fragment: it is never sent to the website server.
const card = location.hash.slice(1);
if (/^[A-Za-z0-9_-]{16,2000}$/.test(card)) {
  const link = document.getElementById('open');
  link.href = /Android/i.test(navigator.userAgent)
    ? `intent://match/${card}#Intent;scheme=opentune;package=com.opentune;end`
    : `opentune://match/${card}`;
  link.hidden = false;
  document.getElementById('help').hidden = false;
} else {
  document.getElementById('message').textContent = 'This link is incomplete. Ask your friend to send their Taste Match again.';
}
