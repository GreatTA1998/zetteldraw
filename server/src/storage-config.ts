/**
 * Single SoT for ink / tip / backup backends.
 * Projections: Render INK_*, CloudBackup.BASE, web apk mirrors, wrangler.
 */

export type InkBackend =
  | { kind: "worker-http"; baseUrl: string; token: string }
  | { kind: "s3-legacy" }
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
  if (env.BLOB_STORE === "memory") {
    ink = { kind: "memory" };
  } else if (inkWorkerUrl || inkToken) {
    if (!inkWorkerUrl || !inkToken) {
      throw new Error("INK_WORKER_URL and INK_TOKEN must be set together");
    }
    ink = { kind: "worker-http", baseUrl: inkWorkerUrl.replace(/\/$/, ""), token: inkToken };
  } else {
    ink = { kind: "s3-legacy" };
  }
  return {
    ink,
    tipBaseUrl,
    backupBaseUrl,
    inkBucket: env.S3_BUCKET?.trim() || "zetteldraw-ink",
    tipBucket: "zetteldraw-tip",
    backupBucket: "zetteldraw-backup",
  };
}
