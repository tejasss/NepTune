import { neon } from '@neondatabase/serverless';

let query;

/** Runs one statement and gives its rows. Over HTTP, which suits a function: nothing to keep open between requests. */
export function db(text, params = []) {
  if (!query) {
    const url = process.env.DATABASE_URL;
    if (!url) throw new Error('DATABASE_URL is not set');
    const sql = neon(url);
    query = (t, p) => sql.query(t, p);
  }
  return query(text, params);
}

/** Tests put their own database here. */
export function useDatabase(q) { query = q; }
