import { endpoint, type Addon } from '@opentune/shared/addons';

export type Published = { id: string; name: string; url: string; enabled?: boolean };

/** OpenTune's own servers. Their /monochrome/ manifest, and the root one that aliases it, are no longer offered. */
const OWN_HOSTS = ['addon-opentune.rethinknow.in', 'opentune-lossless-addon.create-a-new-site-with-sites.workers.dev'];

/** A Monochrome source saved before it was removed: dropped from the list, so songs play from the others. */
export function isRetiredSource(url: string): boolean {
  try {
    const u = new URL(url);
    return u.protocol === 'https:' && OWN_HOSTS.includes(u.hostname) && (u.pathname === '/monochrome/manifest.json' || u.pathname === '/manifest.json');
  } catch {
    return false;
  }
}

/** The published list, checked: at most 20 sources, each with a plain id, a name and a public HTTPS manifest. */
export function publishedOf(value: unknown): Published[] {
  const list = (value as { sources?: unknown })?.sources;
  if (!Array.isArray(list) || list.length > 20) throw new Error('Invalid source catalog');
  return list.flatMap((item) => {
    const { id, name, url, enabled } = (item ?? {}) as Record<string, unknown>;
    if (typeof id !== 'string' || !/^[A-Za-z0-9_-]{1,64}$/.test(id) || typeof name !== 'string' || typeof url !== 'string') return [];
    try {
      return [{ id, name: name.trim().slice(0, 80) || 'Source', url: endpoint(url, 'manifest.json'), ...(typeof enabled === 'boolean' ? { enabled } : {}) }];
    } catch {
      return [];
    }
  });
}

/**
 * The listener's sources with the published ones folded in, as Android's
 * `syncCommunity` does: their own stay as they are; a published source keeps
 * the place and on/off the listener gave it, takes the catalog's current name
 * and address, and goes when it's no longer published; a new one joins at the end, on.
 */
export function mergeCatalog(local: Addon[], published: Published[]): Addon[] {
  const incoming = new Map(published.filter((p) => !isRetiredSource(p.url)).map((p) => [`admin:${p.id}`, p]));
  const kept = local.flatMap((source) => {
    if (!source.admin) return [source];
    const update = incoming.get(source.id);
    if (!update) return [];
    incoming.delete(source.id);
    return [{ ...source, name: update.name, url: update.url, ownerOff: update.enabled === false }];
  });
  return [...kept, ...[...incoming.entries()].map(([id, p]) => ({ id, name: p.name, url: p.url, enabled: true, admin: true, ownerOff: p.enabled === false }))];
}

/** No catalog is published: sources an earlier version added from one are dropped. */
export async function fetchPublished(_force = false): Promise<Published[] | null> {
  return [];
}
