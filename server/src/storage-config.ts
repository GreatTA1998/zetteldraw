/**
 * Single SoT for ink / tip / backup backends.
 * Projections: Render INK_*, CloudBackup.BASE, web apk mirrors, wrangler.
 */

export type InkBackend =
  | { kind: "r2-s3"; accountId: string; accessKeyId: string; secretAccessKey: string; bucket: string; sessionToken?: string }
  | { kind: "dir"; root: string }
  | { kind: "worker-http"; baseUrl: string; token: string }
  | { kind: "memory" };

export interface StoragePortfolio {
  ink: InkBackend;
  tipBaseUrl: string;
  backupBaseUrl: string;
  inkBucket: string;
  tipBucket: string;
  backupBucket: string;
}

export const DEFAULT_TIP_BASE = "https://zetteldraw-tip.eltonlin1998.workers.dev";
export const DEFAULT_BACKUP_BASE = "https://zetteldraw-backup.eltonlin1998.workers.dev";

export function loadStoragePortfolio(env: NodeJS.ProcessEnv = process.env): StoragePortfolio {
  const tipBaseUrl = (env.TIP_BASE_URL ?? env.ZD_APK_MIRROR_BASE ?? DEFAULT_TIP_BASE).replace(/\/$/, "");
  const backupBaseUrl = (env.BACKUP_BASE_URL ?? DEFAULT_BACKUP_BASE).replace(/\/$/, "");
  const inkWorkerUrl = env.INK_WORKER_URL?.trim();
  const inkToken = env.INK_TOKEN?.trim();
  let ink: InkBackend;
  const r2Key = env.R2_ACCESS_KEY_ID?.trim();
  const r2Secret = env.R2_SECRET_ACCESS_KEY?.trim();
  const r2Account = env.R2_ACCOUNT_ID?.trim();
  if (env.BLOB_STORE === "memory") {
    ink = { kind: "memory" };
  } else if (env.BLOB_STORE === "dir" || env.BLOB_DIR?.trim()) {
    const root = env.BLOB_DIR?.trim();
    if (!root) throw new Error("BLOB_DIR is required when BLOB_STORE=dir");
    ink = { kind: "dir", root };
  } else if (r2Key || r2Secret || r2Account) {
    if (!r2Key || !r2Secret || !r2Account) {
      throw new Error("R2_ACCOUNT_ID, R2_ACCESS_KEY_ID, and R2_SECRET_ACCESS_KEY must be set together");
    }
    ink = {
      kind: "r2-s3",
      accountId: r2Account,
      accessKeyId: r2Key,
      secretAccessKey: r2Secret,
      bucket: env.R2_BUCKET?.trim() || env.INK_BUCKET?.trim() || "zetteldraw-ink",
      sessionToken: env.R2_SESSION_TOKEN?.trim() || undefined,
    };
  } else if (inkWorkerUrl || inkToken) {
    if (!inkWorkerUrl || !inkToken) {
      throw new Error("INK_WORKER_URL and INK_TOKEN must be set together");
    }
    ink = { kind: "worker-http", baseUrl: inkWorkerUrl.replace(/\/$/, ""), token: inkToken };
  } else {
    throw new Error(
      "Ink blob backend unset: set R2 S3 keys, INK_WORKER_URL+INK_TOKEN, BLOB_DIR, or BLOB_STORE=memory",
    );
  }
  return {
    ink,
    tipBaseUrl,
    backupBaseUrl,
    inkBucket: env.INK_BUCKET?.trim() || "zetteldraw-ink",
    tipBucket: "zetteldraw-tip",
    backupBucket: "zetteldraw-backup",
  };
}
