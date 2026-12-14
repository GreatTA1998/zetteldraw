import { serverUrl } from "@/lib/server-config";
import { sessionResponse } from "@/lib/session-api";

/** next dev. Production is handled in the door before this route runs. */
export function GET(request: Request): Promise<Response> {
  return sessionResponse(request, (path, init) => fetch(`${serverUrl()}${path}`, { ...init, cache: "no-store" }));
}

export const POST = GET;
export const DELETE = GET;
