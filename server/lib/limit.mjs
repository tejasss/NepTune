import { createHmac } from 'node:crypto';
import { db } from './db.mjs';
import { Refusal } from './http.mjs';

/** Refuses an address that has done [what] more than [most] times this hour. Only a keyed hash of it is kept, and a new one each hour. */
export async function limit(request, what, most) {
  const secret = process.env.RATE_SECRET;
  if (!secret) throw new Error('RATE_SECRET is not set');
  const hour = Math.floor(Date.now() / 3_600_000);
  const key = createHmac('sha256', secret).update(`${what}|${hour}|${request.headers.get('x-real-ip') ?? 'unknown'}`).digest('hex').slice(0, 32);
  const [row] = await db(
    "insert into rate (key, n, expires_at) values ($1, 1, now() + interval '2 hours') on conflict (key) do update set n = rate.n + 1 returning n", [key]);
  // Old counts go as new ones come, so no timer is needed.
  if (row.n === 1) await db('delete from rate where key in (select key from rate where expires_at < now() limit 500)');
  if (row.n > most) throw new Refusal(429, 'too_many', { 'retry-after': '3600' });
}
