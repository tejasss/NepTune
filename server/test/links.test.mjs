import assert from 'node:assert/strict';
import { beforeEach, test } from 'node:test';
import { PGlite } from '@electric-sql/pglite';
import { useDatabase } from '../lib/db.mjs';
import { migrate } from '../lib/migrate.mjs';
import { DELETE, GET, POST } from '../api/index.mjs';

const card = 'Ab_-'.repeat(150);
const pg = new PGlite();
const rows = async (t, p = []) => (await pg.query(t, p)).rows;
const at = (path, init = {}, ip = '203.0.113.7') => new Request(`https://server.test/v1/${path}`, { ...init, headers: { 'x-real-ip': ip, ...init.headers } });
const health = () => GET(at('health'));
const make = (body, ip) => POST(at('links', { method: 'POST', body: typeof body === 'string' ? body : JSON.stringify(body) }, ip));

beforeEach(async () => {
  process.env.RATE_SECRET = 'test';
  useDatabase(rows);
  await migrate();
  await pg.query('truncate links, rate');
});

test('a card goes in and comes back as it was, for thirty days', async () => {
  const made = await make({ data: card });
  assert.equal(made.status, 201);
  const { id, deleteToken, expiresAt } = await made.json();
  assert.match(id, /^[A-Za-z0-9]{10}$/);
  assert.ok(Math.abs(new Date(expiresAt) - Date.now() - 30 * 86_400_000) < 3_700_000);
  const read = await GET(at(`links/${id}`));
  assert.deepEqual([read.status, (await read.json()).data], [200, card]);
  assert.equal(read.headers.get('cache-control'), 'no-store');
  const [kept] = await rows('select * from links');
  assert.ok(!JSON.stringify(kept).includes(deleteToken), 'the token itself is not kept');
});

test('only its maker takes it down', async () => {
  const { id, deleteToken } = await (await make({ data: card })).json();
  const del = (h) => DELETE(at(`links/${id}`, { method: 'DELETE', headers: h }));
  assert.equal((await del({})).status, 404);
  assert.equal((await del({ authorization: `Bearer ${'A'.repeat(32)}` })).status, 404);
  assert.equal((await GET(at(`links/${id}`))).status, 200);
  assert.equal((await del({ authorization: `Bearer ${deleteToken}` })).status, 204);
  assert.equal((await GET(at(`links/${id}`))).status, 404);
});

test('what has run out is gone, and is cleared as new ones come', async () => {
  const { id } = await (await make({ data: card })).json();
  await pg.query("update links set expires_at = now() - interval '1 minute'");
  assert.equal((await GET(at(`links/${id}`))).status, 404);
  await make({ data: card });
  assert.equal((await rows('select count(*)::int n from links'))[0].n, 1);
});

test('anything but a sealed card is refused', async () => {
  for (const bad of ['', 'x', '[]', 'null', {}, { data: 5 }, { data: 'short' }, { data: `${card} ` }, { data: '<script>'.repeat(20) }, { data: 'a'.repeat(4_097) }]) assert.equal((await make(bad)).status, 400);
  assert.equal((await make({ data: 'a'.repeat(9_000) })).status, 413);
  for (const id of ['', 'short', "1' or '1'='1", 'a'.repeat(11)]) assert.equal((await GET(at(`links/${encodeURIComponent(id)}`))).status, 404);
  assert.equal((await rows('select count(*)::int n from links'))[0].n, 0);
});

test('one address can only make so many an hour, and its address is not kept', async () => {
  for (let i = 0; i < 30; i++) assert.equal((await make({ data: card })).status, 201);
  const over = await make({ data: card });
  assert.deepEqual([over.status, over.headers.get('retry-after')], [429, '3600']);
  assert.equal((await make({ data: card }, '198.51.100.9')).status, 201);
  assert.ok(!JSON.stringify(await rows('select * from rate')).includes('203.0.113'));
});

test('a database that fails says so without saying why', async (t) => {
  t.mock.method(console, 'error', () => {});
  assert.equal((await health()).status, 200);
  useDatabase(async () => { throw new Error('password authentication failed for neondb_owner'); });
  for (const r of [await make({ data: card }), await GET(at('links/AAAAAAAAAA')), await health()]) {
    assert.ok(r.status >= 500);
    assert.doesNotMatch(await r.text(), /password|neondb/);
  }
});

test('an unknown path, a wrong method, and tables already made', async () => {
  assert.equal((await GET(at('nothing'))).status, 404);
  assert.equal((await GET(new Request('https://server.test/'))).status, 404);
  const wrong = await GET(at('links'));
  assert.deepEqual([wrong.status, wrong.headers.get('allow')], [405, 'POST']);
  assert.deepEqual(await migrate(), [], 'a second run has nothing to do');
});
