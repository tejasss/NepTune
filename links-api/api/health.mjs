import { db } from '../lib/db.mjs';

/** Whether the function runs and the database answers. Says nothing else. */
export async function GET() {
  try { await db('select 1'); return Response.json({ ok: true }, { headers: { 'cache-control': 'no-store' } }); } catch (e) {
    console.error('links-api', e?.message);
    return Response.json({ ok: false }, { status: 503, headers: { 'cache-control': 'no-store' } });
  }
}
