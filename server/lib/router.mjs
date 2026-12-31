import { Refusal, answer } from './http.mjs';

/** '/v1/things/:id' as an expression that names its parts. A part is one step of the path, never empty. */
const pattern = (path) => new RegExp(`^${path.replace(/:(\w+)/g, '(?<$1>[^/]+)')}$`);

/**
 * Finds the route for a request and runs it. A route is ['GET', '/v1/things/:id', (request, { id }) => Response].
 * What a feature throws by accident is a plain 500: the reason stays in the server's own log.
 */
export const router = (routes) => {
  const known = routes.map(([method, path, run]) => ({ method, path, run, pattern: pattern(path) }));
  return async (request) => {
    const { pathname } = new URL(request.url);
    const here = known.filter((r) => r.pattern.test(pathname));
    const route = here.find((r) => r.method === request.method);
    if (!here.length) return answer(404, { error: 'not_found' });
    if (!route) return answer(405, { error: 'wrong_method' }, { allow: here.map((r) => r.method).join(', ') });
    try { return await route.run(request, route.pattern.exec(pathname).groups ?? {}); } catch (e) {
      if (e instanceof Refusal) return answer(e.status, { error: e.message }, e.headers);
      console.error(route.method, route.path, e?.message);
      return answer(500, { error: 'unavailable' });
    }
  };
};
