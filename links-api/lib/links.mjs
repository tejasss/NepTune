import { createHash, createHmac, randomBytes, timingSafeEqual } from 'node:crypto';
import { db } from './db.mjs';

export const KEEP_DAYS = 30;
const MOST_BYTES = 6_000;
/** An hour's worth for one address. A family or an office behind one address still fits. */
const LIMITS = { make: 30, read: 300 };
const LETTERS = 'ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789';
const ID = /^[A-Za-z0-9]{10}$/;
const SEALED = /^[A-Za-z0-9_-]{40,4096}$/;

const answer = (status, body, headers = {}) => new Response(body === undefined ? null : JSON.stringify(body), {
  status,
  headers: { ...(body === undefined ? {} : { 'content-type': 'application/json; charset=utf-8' }), 'cache-control': 'no-store', 'x-content-type-options': 'nosniff', ...headers },
});
const hash = (s) => createHash('sha256').update(s).digest('hex');

/** Ten letters and digits without the ones that look alike: far too many to guess through. */
function newId() {
  let id = '';
  while (id.length < 10) for (const b of randomBytes(16)) if (b < 256 - (256 % LETTERS.length) && id.length < 10) id += LETTERS[b % LETTERS.length];
  return id;
}

/** Whether this address has asked too often this hour. Only a keyed hash of it is kept, and a new one each hour. */
async function tooMany(request, what) {
  const secret = process.env.RATE_SECRET;
  if (!secret) throw new Error('RATE_SECRET is not set');
  const address = request.headers.get('x-real-ip') ?? 'unknown';
  const hour = Math.floor(Date.now() / 3_600_000);
  const key = createHmac('sha256', secret).update(`${what}|${hour}|${address}`).digest('hex').slice(0, 32);
  const [row] = await db(
    "insert into rate (key, n, expires_at) values ($1, 1, now() + interval '2 hours') on conflict (key) do update set n = rate.n + 1 returning n", [key]);
  return row.n > LIMITS[what];
}

/** Anything that goes wrong is a plain 500; what it was stays in the server's own log. */
const guarded = (f) => async (request) => {
  try { return await f(request); } catch (e) {
    console.error('links-api', e?.message);
    return answer(500, { error: 'unavailable' });
  }
};

const idIn = (request) => new URL(request.url).pathname.split('/').pop();

/** Keeps a sealed card: { data } in, { id, deleteToken, expiresAt } out. The token is the only way to take it down early. */
export const make = guarded(async (request) => {
  if (await tooMany(request, 'make')) return answer(429, { error: 'too_many' }, { 'retry-after': '3600' });
  if (Number(request.headers.get('content-length') ?? 0) > MOST_BYTES) return answer(413, { error: 'too_large' });
  const text = await request.text();
  if (text.length > MOST_BYTES) return answer(413, { error: 'too_large' });
  let data;
  try { data = JSON.parse(text)?.data; } catch { /* not JSON: refused below */ }
  if (typeof data !== 'string' || !SEALED.test(data)) return answer(400, { error: 'bad_data' });

  // What's run out goes as new ones come, a few at a time, so no timer is needed.
  await db('delete from links where id in (select id from links where expires_at < now() limit 100)');
  await db('delete from rate where key in (select key from rate where expires_at < now() limit 500)');

  const deleteToken = randomBytes(24).toString('base64url');
  const id = newId();
  const [row] = await db(
    'insert into links (id, data, delete_hash, expires_at) values ($1, $2, $3, now() + make_interval(days => $4)) returning expires_at',
    [id, data, hash(deleteToken), KEEP_DAYS]);
  return answer(201, { id, deleteToken, expiresAt: new Date(row.expires_at).toISOString() });
});

/** The sealed card behind an id, for whoever has the rest of the link to open it with. */
export const read = guarded(async (request) => {
  const id = idIn(request);
  if (!ID.test(id)) return answer(404, { error: 'not_found' });
  if (await tooMany(request, 'read')) return answer(429, { error: 'too_many' }, { 'retry-after': '3600' });
  const [row] = await db('select data, expires_at from links where id = $1 and expires_at > now()', [id]);
  return row ? answer(200, { data: row.data, expiresAt: new Date(row.expires_at).toISOString() }) : answer(404, { error: 'not_found' });
});

/** Takes a link down: only with the token its maker was given. */
export const remove = guarded(async (request) => {
  const id = idIn(request);
  const token = request.headers.get('authorization')?.match(/^Bearer ([A-Za-z0-9_-]{32})$/)?.[1];
  if (!ID.test(id) || !token) return answer(404, { error: 'not_found' });
  if (await tooMany(request, 'read')) return answer(429, { error: 'too_many' }, { 'retry-after': '3600' });
  const [row] = await db('select delete_hash from links where id = $1', [id]);
  if (!row || !timingSafeEqual(Buffer.from(row.delete_hash), Buffer.from(hash(token)))) return answer(404, { error: 'not_found' });
  await db('delete from links where id = $1', [id]);
  return answer(204);
});
