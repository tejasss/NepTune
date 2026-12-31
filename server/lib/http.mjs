/** A JSON answer that nothing on the way keeps. */
export const answer = (status, body, headers = {}) => new Response(body === undefined ? null : JSON.stringify(body), {
  status,
  headers: { ...(body === undefined ? {} : { 'content-type': 'application/json; charset=utf-8' }), 'cache-control': 'no-store', 'x-content-type-options': 'nosniff', ...headers },
});

/** A reason to stop with this answer, thrown from anywhere in a feature. */
export class Refusal extends Error {
  constructor(status, error, headers) { super(error); Object.assign(this, { status, headers }); }
}

/** The request's JSON, refused when it's more than [most] characters or isn't JSON. */
export async function json(request, most) {
  if (Number(request.headers.get('content-length') ?? 0) > most) throw new Refusal(413, 'too_large');
  const text = await request.text();
  if (text.length > most) throw new Refusal(413, 'too_large');
  try { return JSON.parse(text); } catch { throw new Refusal(400, 'bad_data'); }
}
