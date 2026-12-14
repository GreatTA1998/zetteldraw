"use client";

import { useState } from "react";
import useSWR from "swr";
import { Button } from "@/components/ui/button";
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from "@/components/ui/dialog";
import { cancelHandOff, confirmLostDevice, handBack, handOff, resumeHere, writerStatus, type WriterStatus } from "@/engine";

type Action = "hand-off" | "cancel" | "lost-device" | "hand-back";

function ago(ms: number | null): string {
  if (ms === null) return "never";
  const minutes = Math.floor((Date.now() - ms) / 60_000);
  if (minutes < 1) return "just now";
  if (minutes < 60) return `${minutes}m ago`;
  return minutes < 1440 ? `${Math.floor(minutes / 60)}h ago` : `${Math.floor(minutes / 1440)}d ago`;
}

/** Where writing happens now, in one sentence, and what this browser may do about it. */
function summary(s: WriterStatus, here: boolean): { title: string; steps: string[] } {
  const boox = s.device_label || "Boox";
  if (s.state === "none") return { title: "No live device yet", steps: ["Sign in on a Boox and let it sync. That Boox becomes the writer."] };
  if (s.state === "cloud_live" && here) {
    return {
      title: "This browser is the writer",
      steps: ["Every Boox is read-only.", "To write on a Boox again: Hand back here, then sign in on the Boox and let it sync."],
    };
  }
  if (s.state === "cloud_live") {
    if (!s.cloud_device_id || !s.cloud_seat_held) {
      return {
        title: s.cloud_device_id ? "That browser stopped" : "No browser is editing",
        steps: ["This browser can take the writer seat.", "Strokes the other browser never synced stay on that browser."],
      };
    }
    return {
      title: "Another browser is the writer",
      steps: [
        "This browser shows its last copy, read-only.",
        "Switch editing here only if you can't use that browser. Changes it hasn't synced stay in it and won't reach this one.",
      ],
    };
  }
  if (s.state === "handoff_open" && s.writer_kind === "cloud") {
    return { title: "Hand back is open", steps: ["Sign in on the Boox with the same Google account and let it sync. It becomes the writer."] };
  }
  if (s.state === "handoff_open") return { title: "Hand off is open", steps: ["Make this browser the writer to finish."] };
  return {
    title: `${boox} is the writer`,
    steps: [
      `On ${boox}: Settings → Prepare transfer. It syncs everything and unlocks Hand off here.`,
      "Then Hand off. This browser downloads your library and becomes the only writer. Every Boox turns read-only.",
    ],
  };
}

export function HandOffDialog({ open, onOpenChange, deviceId }: { open: boolean; onOpenChange: (open: boolean) => void; deviceId: string | null }) {
  const { data, error, mutate } = useSWR(open ? "/web/writer" : null, writerStatus, { refreshInterval: open ? 8_000 : 0 });
  const [busy, setBusy] = useState<Action | null>(null);
  const [actionError, setActionError] = useState<string | null>(null);
  const [confirmLost, setConfirmLost] = useState(false);
  const here = !!deviceId && data?.cloud_device_id === deviceId;

  async function run(action: Action) {
    setBusy(action);
    setActionError(null);
    try {
      if (action === "hand-off") {
        const other = !!data?.cloud_device_id && data.cloud_device_id !== deviceId;
        if (data?.state === "cloud_live" && !other) await resumeHere();
        else await handOff();
      }
      else if (action === "hand-back") await handBack();
      else await (action === "cancel" ? cancelHandOff() : confirmLostDevice());
      setConfirmLost(false);
      await mutate();
    } catch (err) {
      setActionError(err instanceof Error ? err.message : "That didn't work. Try again.");
    } finally {
      setBusy(null);
    }
  }

  const text = data && summary(data, here);
  const canHandOff = data && ((data.state === "live" && data.can_hand_off) || (data.state === "handoff_open" && data.writer_kind !== "cloud"));
  const takeover = data?.state === "cloud_live" && !here;
  return (
    <Dialog open={open} onOpenChange={(next) => (setConfirmLost(false), onOpenChange(next))}>
      <DialogContent className="sm:max-w-lg" showCloseButton>
        <DialogHeader>
          <DialogTitle>Where you write</DialogTitle>
          <DialogDescription>One device writes at a time: a Boox, or one browser. The others are read-only.</DialogDescription>
        </DialogHeader>
        {error ? (
          <p className="text-sm text-destructive">{error instanceof Error ? error.message : "Couldn't load the writer."}</p>
        ) : !data || !text ? (
          <p className="text-sm text-muted-foreground">Loading…</p>
        ) : (
          <div className="space-y-3 text-sm">
            <div className="rounded-lg border bg-muted/40 px-3 py-2.5">
              <p className="font-medium">{text.title}</p>
              <p className="mt-1 text-xs text-muted-foreground">
                Last seen {ago(data.last_seen_at)} · {data.backup_ready ? "cloud backup ready" : "cloud backup not ready yet"}
              </p>
            </div>
            <ol className="list-decimal space-y-1.5 pl-5 text-muted-foreground">
              {text.steps.map((step) => <li key={step}>{step}</li>)}
            </ol>
            {data.state === "live" && !data.transfer_prepared && !data.lost_device_ack ? (
              confirmLost ? (
                <div className="space-y-2 rounded-md border px-3 py-2.5 text-xs text-muted-foreground">
                  <p>Only continue if that Boox is gone or wiped. Strokes it never synced won&apos;t reach the cloud.</p>
                  <div className="flex gap-2">
                    <Button size="sm" variant="outline" disabled={busy !== null} onClick={() => run("lost-device")}>
                      {busy === "lost-device" ? "Confirming…" : "Confirm, the old Boox is gone"}
                    </Button>
                    <Button size="sm" variant="ghost" onClick={() => setConfirmLost(false)}>Keep it</Button>
                  </div>
                </div>
              ) : (
                <button type="button" className="text-xs text-muted-foreground underline underline-offset-2" onClick={() => setConfirmLost(true)}>
                  I no longer have that Boox
                </button>
              )
            ) : null}
            {actionError && <p className="text-destructive">{actionError}</p>}
          </div>
        )}
        <DialogFooter className="gap-2">
          {data?.state === "handoff_open" || (data?.can_cancel_cloud && here) ? (
            <Button variant="outline" disabled={busy !== null} onClick={() => run("cancel")}>
              {busy === "cancel" ? "Cancelling…" : data.state === "cloud_live" ? `Give writing back to ${data.device_label || "the Boox"}` : "Cancel"}
            </Button>
          ) : null}
          {canHandOff || takeover ? (
            <Button disabled={busy !== null || !deviceId} onClick={() => run("hand-off")}>
              {busy === "hand-off" ? "Switching…" : takeover ? "Switch editing to this browser" : "Hand off to this browser"}
            </Button>
          ) : null}
          {data?.can_hand_back && here ? (
            <Button disabled={busy !== null} onClick={() => run("hand-back")}>
              {busy === "hand-back" ? "Syncing…" : "Hand back to a Boox"}
            </Button>
          ) : null}
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
