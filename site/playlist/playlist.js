'use strict';
// A playlist sent from NepTune: unlocked here (../assets/sealed.js) and shown as its songs, for anyone
// without the app. What's in it came from someone else, so it's only ever put on the page as text.
const code = location.hash.slice(1);
const byId = (id) => document.getElementById(id);
const say = (text) => { byId('message').textContent = text; };
const MOST_BYTES = 1000000;

async function unpack(text) {
  const reader = new Blob([fromBase64(text)]).stream().pipeThrough(new DecompressionStream('deflate')).getReader();
  const parts = [];
  let size = 0;
  for (let next = await reader.read(); !next.done; next = await reader.read()) {
    size += next.value.length;
    if (size > MOST_BYTES) throw new Error('too large');
    parts.push(next.value);
  }
  return JSON.parse(await new Blob(parts).text());
}

async function show() {
  if (!isShortLink(code)) return say('This link is incomplete. Ask your friend to send it again.');
  const { text, why } = await openSealed(code, 'opentune/playlist/link/1');
  if (why === 'gone') return say('This link has run out. Ask your friend to send a new one.');
  if (why === 'no-answer') {
    say('This page couldn’t reach NepTune’s server. Check your connection and open the link again, or try it in the app.');
    return offerApp(byId('open'), 'playlist', code);
  }
  try {
    const list = await unpack(text);
    const songs = list.s.filter((s) => Array.isArray(s) && /^[A-Za-z0-9_-]{11}$/.test(s[0]) && s[1]).slice(0, 500);
    if (!songs.length) throw new Error('no songs');
    if (list.n) byId('name').textContent = String(list.n).slice(0, 200);
    say(songs.length === 1 ? '1 song. Open it in NepTune to play it or keep it.' : `${songs.length} songs. Open it in NepTune to play it or keep it.`);
    for (const [id, title, artist] of songs) {
      const link = document.createElement('a');
      link.href = `https://music.youtube.com/watch?v=${id}`;
      link.rel = 'noreferrer';
      const name = document.createElement('b'); name.textContent = String(title).slice(0, 200);
      const by = document.createElement('span'); by.textContent = String(artist ?? '').slice(0, 200);
      link.append(name, by);
      const row = document.createElement('li'); row.append(link);
      byId('songs').append(row);
    }
    byId('songs').hidden = byId('help').hidden = false;
    offerApp(byId('open'), 'playlist', code);
  } catch { say('This link is incomplete. Ask your friend to send it again.'); }
}
show();
