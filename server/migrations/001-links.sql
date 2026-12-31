-- Short links. Every card is sealed by the app before it comes here, and its key stays in the link
-- after the "#", so what's in this table can't be read by whoever runs it.
create table if not exists links (
  id          text primary key,
  data        text not null check (length(data) between 40 and 4096),
  delete_hash text not null,
  created_at  timestamptz not null default now(),
  expires_at  timestamptz not null
);
create index if not exists links_expires_at on links (expires_at);

-- For every feature: how often someone asked in the current hour. The key can't be turned back into an address, and goes within a day.
create table if not exists rate (
  key        text primary key,
  n          integer not null,
  expires_at timestamptz not null
);
create index if not exists rate_expires_at on rate (expires_at);
