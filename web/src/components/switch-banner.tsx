"use client";

import { AlertCircle, CheckCircle2, TriangleAlert } from "lucide-react";
import { Alert, AlertDescription, AlertTitle } from "@/components/ui/alert";
import type { BackupStatus, WriterStatus } from "@/lib/api";
import { cn } from "@/lib/utils";

function stamp(ms: number) {
  return new Date(ms).toLocaleString(undefined, {
    month: "short",
    day: "numeric",
    hour: "numeric",
    minute: "2-digit",
  });
}

function age(ms: number) {
  const d = Math.max(0, Date.now() - ms);
  if (d < 60_000) return "just now";
  if (d < 3_600_000) return `${Math.floor(d / 60_000)} min ago`;
  if (d < 86_400_000) return `${Math.floor(d / 3_600_000)} h ago`;
  return `${Math.floor(d / 86_400_000)} d ago`;
}

/** SAFE / NOT-safe cutover banner driven by explicit server lease_state (never clock heuristics). */
export function SwitchBanner({ backup, writer }: { backup: BackupStatus; writer?: WriterStatus }) {
  const ready = backup.ready_for_device_restore && backup.missing.length === 0;
  const leaseState =
    writer?.lease_state ??
    (writer?.state === "handoff_open"
      ? "handoff_open"
      : writer?.state === "cloud_live"
        ? "cloud_live"
        : writer?.transfer_prepared || writer?.lost_device_ack
          ? "device_prepared"
          : writer?.state === "live"
            ? "device_live"
            : "none");
  const preparedAt = writer?.transfer_prepared_at ?? null;
  const lastSeen = writer?.last_seen_at ?? null;

  let tone: "safe" | "warn" | "danger" = "danger";
  let headline = "NOT safe yet";
  let line: string;
  if (leaseState === "handoff_open" && ready) {
    tone = "safe";
    headline = "SAFE to switch devices";
    line = "Hand off open: sign in on the new Boox to pull and claim.";
  } else if (leaseState === "cloud_live" && ready) {
    tone = "safe";
    headline = "Cloud is live writer";
    line = "Devices are read-only. Tap Hand back to let a Boox pull and claim.";
  } else if (!ready) {
    const why =
      backup.boards_with_ink > 0
        ? `${backup.boards_with_ink} uncovered page blob(s)`
        : backup.missing.length > 0
          ? `${backup.missing.length} blob(s) missing from storage`
          : "Cloud backup incomplete";
    line = `${why}. Next: Run Prepare transfer on the Boox.`;
  } else if (leaseState === "device_prepared" && writer?.can_hand_off) {
    tone = "warn";
    line = "Ready to Hand off. Next: Tap Hand off.";
  } else if (leaseState === "device_live") {
    line = "Prepare not done (or newer Boox edits cleared Prepare). Next: Run Prepare transfer on the Boox.";
  } else {
    tone = "warn";
    line = writer?.note ?? "Waiting on live-writer status.";
  }

  const Icon = tone === "safe" ? CheckCircle2 : tone === "warn" ? TriangleAlert : AlertCircle;
  return (
    <Alert
      variant={tone === "danger" ? "destructive" : "default"}
      className={cn(
        "mb-3",
        tone === "safe" && "border-emerald-600/40 text-emerald-800 dark:text-emerald-300",
        tone === "warn" && "border-amber-600/40 text-amber-900 dark:text-amber-200",
      )}
    >
      <Icon />
      <AlertTitle>{headline}</AlertTitle>
      <AlertDescription>
        <p>{line}</p>
        <p className="mt-1 text-xs tabular-nums">
          {preparedAt != null
            ? `Prepared ${stamp(preparedAt)} (${age(preparedAt)})`
            : writer?.lost_device_ack_at != null
              ? `Lost-device confirmed ${stamp(writer.lost_device_ack_at)}`
              : "Prepare not recorded"}
          {" · "}
          {lastSeen != null ? `Last seen: ${stamp(lastSeen)}` : "Last seen: —"}
        </p>
        <details className="mt-1 text-xs">
          <summary className="cursor-pointer select-none text-muted-foreground">Details</summary>
          <p className="mt-1 text-muted-foreground">
            {backup.logs_with_ink} notebook log(s), {backup.boards_with_ink} uncovered page blob(s)
            {backup.missing.length > 0 ? `, ${backup.missing.length} missing` : ""}. Cloud seeds the
            new Boox once; then that device is live (offline drawing wins).
          </p>
        </details>
      </AlertDescription>
    </Alert>
  );
}
