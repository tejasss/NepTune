# NepTune's server

A small server for what the app can't do from phone to phone: one Vercel function with a Neon database.
Short links are its first feature. The app doesn't use it yet.

| Folder | What's in it |
|---|---|
| `features/` | One file a feature: its rules, and its list of routes |
| `lib/` | What they share: the router, answers, limits per address, the database |
| `migrations/` | The tables, in numbered files, each run once |
| `api/index.mjs` | The way in: lists the features |

**To add a feature:** write `features/<name>.mjs` ending in its routes, add it to `api/index.mjs`, put its tables in
the next numbered file in `migrations/`, and test it in `test/`. Call `limit()` first in anything open to the public.

**What to keep out:** listening history, tastes and names in a form this server can read. NepTune says it doesn't
collect them (`site/privacy/`), so a feature that needs one is encrypted by the app first, or changes that page.

## Routes

| Request | Body | Answer |
|---|---|---|
| `GET /v1/health` | | `200 {"ok": true}`, or `503` |
| `POST /v1/links` | `{"data": "<base64url, 40 to 4096 characters>"}` | `201 {"id", "deleteToken", "expiresAt"}` |
| `GET /v1/links/<id>` | | `200 {"data", "expiresAt"}`, or `404` |
| `DELETE /v1/links/<id>` | `Authorization: Bearer <deleteToken>` | `204`, or `404` |

Links last 30 days. The app is to encrypt what's in one, with the key only in the link after the `#`, which browsers
never send. One address can make 30 and read 300 an hour, then gets `429`; only a keyed hash of the address
is stored, and a new one each hour.

## Setting it up

Two settings, on Vercel and in `.env.local` for this folder (see `.env.example`). Never commit either.

- `DATABASE_URL`: Neon's pooled address.
- `RATE_SECRET`: 64 random characters.

```sh
npm install
npm test                                         # its own database, in memory
node --env-file=.env.local lib/migrate.mjs       # runs new migrations
vercel link && vercel --prod                     # from this folder
```
