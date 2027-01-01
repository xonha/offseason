// The JSON API. Everything answers with a document or throws ApiError.

export class ApiError extends Error {
  constructor(message, status) {
    super(message);
    // 0 when the TV did not answer at all.
    this.status = status;
  }
}

function signIn() {
  const next = location.pathname.startsWith('/logs') ? '/logs' : '/settings';
  location.assign('/login?next=' + encodeURIComponent(next));
}

export async function request(method, path, body) {
  // no-store: a request that hangs must not hold back the next one for the same address.
  const options = { method, cache: 'no-store', credentials: 'same-origin', headers: { Accept: 'application/json' } };
  if (body !== undefined) {
    options.headers['Content-Type'] = 'application/json';
    options.body = JSON.stringify(body);
  }
  // Writes may take a while on a slow drive; reads tell us whether the TV is there.
  options.signal = AbortSignal.timeout(method === 'GET' ? 8000 : 60000);

  let response;
  let text;
  try {
    response = await fetch(path, options);
    text = await response.text();
  } catch {
    throw new ApiError('The TV did not answer.', 0);
  }
  if (response.status === 401) {
    signIn();
    throw new ApiError('Sign in again.', 401);
  }
  let data;
  try {
    data = JSON.parse(text);
  } catch {
    throw new ApiError('The answer from the TV could not be read.', response.status);
  }
  if (!response.ok) throw new ApiError(data.error || 'The request failed.', response.status);
  return data;
}
