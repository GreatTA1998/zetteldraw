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

function sealed(w: WriterStatus) {
  if (w.lost_device_ack) return true;
  const p = w.transfer_prepared_at;
  return p != null && (w.last_seen_at == null || p >= w.last_seen_at);
}

/** SAFE / NOT-safe cutover banner from backup + writer status. */
export function SwitchBanner({ backup, writer }: { backup: BackupStatus; writer?: WriterStatus }) {
  const ready = backup.ready_for_device_restore && backup.missing.length === 0;
  const ok = writer ? sealed(writer) : false;
  const preparedAt = writer?.transfer_prepared_at ?? null;
  const lastEdit = writer?.last_seen_at ?? null;
  const editsNewer = preparedAt != null && lastEdit != null && lastEdit > preparedAt && !writer?.lost_device_ack;

  let tone: "safe" | "warn" | "danger" = "danger";
  let headline = "NOT safe yet";
  let line: string;
  if (writer?.state === "cloud_live") {
    tone = "safe";
    headline = "Cloud is the live writer";
    line = "Web can delete and reorder pages. Hand back when a Boox should write again.";
  } else if (writer?.state === "handoff_open" && writer.writer_kind === "cloud") {
    tone = "warn";
    headline = "Hand back open";
    line = "Sign in on the Boox that should claim the lease. Cloud stays the writer until that claim.";
  } else if (writer?.state === "handoff_open" && ready && ok) {
    tone = "safe";
    headline = "SAFE to switch devices";
    line = "Hand off done: safe to install the Play app.";
  } else if (!ready) {
    const why =
      backup.boards_with_ink > 0
        ? `${backup.boards_with_ink} uncovered page blob(s)`
        : backup.missing.length > 0
          ? `${backup.missing.length} blob(s) missing from storage`
          : "Cloud backup incomplete";
    line = `${why}. Next: Run Prepare transfer on the Boox.`;
  } else if (writer?.transfer_prepared && !ok) {
    line = "Edits after Prepare. Next: Run Prepare transfer on the Boox.";
  } else if (writer?.can_hand_off && ok) {
    tone = "warn";
    line = "Ready to Hand off. Next: Tap Hand off.";
  } else if (!writer?.transfer_prepared && !writer?.lost_device_ack) {
    line = "Prepare not done. Next: Run Prepare transfer on the Boox.";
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
          {lastEdit != null
            ? `Last edit on Boox: ${stamp(lastEdit)}${editsNewer ? " — newer than Prepare" : ""}`
            : "Last edit on Boox: —"}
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
