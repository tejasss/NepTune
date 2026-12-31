// Runs what's new in migrations/, in order, each once: node --env-file=.env.local lib/migrate.mjs
import { readFile, readdir } from 'node:fs/promises';
import { fileURLToPath } from 'node:url';
import { db } from './db.mjs';

const FOLDER = new URL('../migrations/', import.meta.url);

/** The names of the files that were run. One that fails part way runs again from its start, so each statement must bear repeating. */
export async function migrate() {
  await db('create table if not exists migrations (name text primary key, ran_at timestamptz not null default now())');
  const done = new Set((await db('select name from migrations')).map((r) => r.name));
  const ran = [];
  for (const name of (await readdir(FOLDER)).filter((n) => n.endsWith('.sql') && !done.has(n)).sort()) {
    const text = await readFile(new URL(name, FOLDER), 'utf8');
    // One at a time: the HTTP driver takes no more. So no ";" inside a statement.
    for (const s of text.replace(/--.*$/gm, '').split(';').map((x) => x.trim()).filter(Boolean)) await db(s);
    await db('insert into migrations (name) values ($1)', [name]);
    ran.push(name);
  }
  return ran;
}

if (process.argv[1] === fileURLToPath(import.meta.url)) console.log('Ran:', (await migrate()).join(', ') || 'nothing new');
