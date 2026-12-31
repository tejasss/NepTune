# Short links

A small Vercel project with a Neon database that keeps a Taste Match card for 30 days, so a link to it
can be short. The app doesn't use it yet.

The card is to be encrypted by the app before it's sent, with the key only in the link after the `#`, which
browsers never send. What's stored here can't be read by whoever runs it.

| Request | Body | Answer |
|---|---|---|
| `POST /api/links` | `{"data": "<base64url, 40 to 4096 characters>"}` | `201 {"id", "deleteToken", "expiresAt"}` |
| `GET /api/links/<id>` | | `200 {"data", "expiresAt"}`, or `404` |
| `DELETE /api/links/<id>` | `Authorization: Bearer <deleteToken>` | `204`, or `404` |
| `GET /api/health` | | `200 {"ok": true}`, or `503` |

One address can make 30 links and ask 300 times an hour, then gets `429`. Addresses aren't stored: only a
keyed hash that changes every hour. Links and counts that have run out are cleared as new links are made.

## Setting it up

Two settings, on Vercel and in `.env.local` for this folder (see `.env.example`). Never commit either.

- `DATABASE_URL`: Neon's pooled address.
- `RATE_SECRET`: 64 random characters.

```sh
npm install
npm test                                         # its own database, in memory
node --env-file=.env.local lib/migrate.mjs       # makes the tables; safe to run again
vercel link && vercel --prod                     # from this folder
```
