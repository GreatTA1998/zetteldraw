import "server-only";
import { BOOX_WEB_CLIENT_ID } from "@/lib/session-api";

/** Where the sync server is, as seen from the Next.js server (not the browser). */
export function serverUrl(): string {
  return (process.env.ZD_SERVER_URL ?? "http://127.0.0.1:8787").replace(/\/+$/, "");
}

/** Public web client id. Same value the Boox build bakes when no override is passed. */
export function googleClientId(): string | null {
  return process.env.NEXT_PUBLIC_GOOGLE_CLIENT_ID?.trim() || BOOX_WEB_CLIENT_ID;
}

