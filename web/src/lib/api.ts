/** Sign-in only. Notebook state goes through @/engine. */
export class ApiError extends Error {
  constructor(
    readonly status: number,
    message: string,
  ) {
    super(message);
  }
}

/** Error text for a failed session call. A 500 keeps the server's error text. */
export function libraryError(status: number, body: { error?: string; message?: string } | null): string {
  const detail = body?.message || body?.error;
  if (status === 401) return detail ? `401: ${detail}` : "Sign-in expired or was not accepted. Sign in again.";
  if (status === 502 || status === 504) return detail ? `${status}: ${detail}` : "The zetteldraw server is not responding.";
  return detail ? `${status}: ${detail}` : `Request failed (${status}).`;
}

async function request<T>(path: string, init?: RequestInit): Promise<T> {
  let res: Response;
  try {
    res = await fetch(path, {
      ...init,
      signal: AbortSignal.timeout(90_000),
      headers: init?.body ? { "content-type": "application/json" } : undefined,
      cache: "no-store",
    });
  } catch {
    throw new ApiError(0, "Can't reach zetteldraw. Check your connection.");
  }
  const body = (await res.json().catch(() => null)) as ({ error?: string; message?: string } & T) | null;
  if (!res.ok || body === null) throw new ApiError(res.status, libraryError(res.status, body));
  return body;
}

type Session = { authenticated: boolean; shared?: boolean; google?: boolean };

export const fetcher = <T,>(path: string) => request<T>(path);

export const api = {
  session: () => request<Session>("/api/session"),
  signInWithGoogle: (idToken: string) => request<Session>("/api/session", { method: "POST", body: JSON.stringify({ id_token: idToken }) }),
  /** Legacy device-token sign-in (only when Google client id is unset). */
  signIn: (token: string) => request<Session>("/api/session", { method: "POST", body: JSON.stringify({ token }) }),
  signOut: () => request<Session>("/api/session", { method: "DELETE" }),
};
