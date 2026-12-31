import { createHash, randomBytes, timingSafeEqual } from 'node:crypto';
import { db } from '../lib/db.mjs';
import { Refusal, answer, json } from '../lib/http.mjs';
import { limit } from '../lib/limit.mjs';

const KEEP_DAYS = 30;
const MOST = 6_000;
/** An hour's worth for one address. A family or an office behind one address still fits. */
const LIMITS = { make: 30, read: 300 };
const LETTERS = 'ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789';
const ID = /^[A-Za-z0-9]{10}$/;
const SEALED = /^[A-Za-z0-9_-]{40,4096}$/;

const hash = (s) => createHash('sha256').update(s).digest('hex');

/** Ten letters and digits without the ones that look alike: far too many to guess through. */
function newId() {
  let id = '';
  while (id.length < 10) for (const b of randomBytes(16)) if (b < 256 - (256 % LETTERS.length) && id.length < 10) id += LETTERS[b % LETTERS.length];
  return id;
}

const gone = () => new Refusal(404, 'not_found');

/** Keeps a sealed card: { data } in, { id, deleteToken, expiresAt } out. The token is the only way to take it down early. */
async function make(request) {
  await limit(request, 'links.make', LIMITS.make);
  const data = (await json(request, MOST))?.data;
  if (typeof data !== 'string' || !SEALED.test(data)) throw new Refusal(400, 'bad_data');
  // What's run out goes as new ones come, a few at a time.
  await db('delete from links where id in (select id from links where expires_at < now() limit 100)');
  const deleteToken = randomBytes(24).toString('base64url');
  const id = newId();
  const [row] = await db(
    'insert into links (id, data, delete_hash, expires_at) values ($1, $2, $3, now() + make_interval(days => $4)) returning expires_at',
    [id, data, hash(deleteToken), KEEP_DAYS]);
  return answer(201, { id, deleteToken, expiresAt: new Date(row.expires_at).toISOString() });
}

/** The sealed card behind an id, for whoever has the rest of the link to open it with. */
async function read(request, { id }) {
  if (!ID.test(id)) throw gone();
  await limit(request, 'links.read', LIMITS.read);
  const [row] = await db('select data, expires_at from links where id = $1 and expires_at > now()', [id]);
  if (!row) throw gone();
  return answer(200, { data: row.data, expiresAt: new Date(row.expires_at).toISOString() });
}

/** Takes a link down: only with the token its maker was given. */
async function remove(request, { id }) {
  const token = request.headers.get('authorization')?.match(/^Bearer ([A-Za-z0-9_-]{32})$/)?.[1];
  if (!ID.test(id) || !token) throw gone();
  await limit(request, 'links.read', LIMITS.read);
  const [row] = await db('select delete_hash from links where id = $1', [id]);
  if (!row || !timingSafeEqual(Buffer.from(row.delete_hash), Buffer.from(hash(token)))) throw gone();
  await db('delete from links where id = $1', [id]);
  return answer(204);
}

export default [
  ['POST', '/v1/links', make],
  ['GET', '/v1/links/:id', read],
  ['DELETE', '/v1/links/:id', remove],
];
