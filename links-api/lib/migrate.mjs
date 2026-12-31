// Makes the tables, or leaves them as they are: node --env-file=.env.local lib/migrate.mjs
import { readFile } from 'node:fs/promises';
import { fileURLToPath } from 'node:url';
import { db } from './db.mjs';

/** The schema's statements, one at a time: the HTTP driver takes no more than one. */
export async function statements() {
  const text = await readFile(new URL('../schema.sql', import.meta.url), 'utf8');
  return text.replace(/^--.*$/gm, '').split(';').map((s) => s.trim()).filter(Boolean);
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  for (const s of await statements()) await db(s);
  const rows = await db("select table_name from information_schema.tables where table_schema = 'public' order by 1");
  console.log('Tables:', rows.map((r) => r.table_name).join(', '));
}
