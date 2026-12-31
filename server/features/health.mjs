import { db } from '../lib/db.mjs';
import { answer } from '../lib/http.mjs';

/** Whether the server runs and the database answers. Says nothing else. */
async function health() {
  try { await db('select 1'); return answer(200, { ok: true }); } catch (e) {
    console.error('health', e?.message);
    return answer(503, { ok: false });
  }
}

export default [['GET', '/v1/health', health]];
