"use client";

import { Settings } from "lucide-react";
import { useState } from "react";
import { HandOffDialog } from "@/components/hand-off-dialog";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuGroup,
  DropdownMenuItem,
  DropdownMenuLabel,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
} from "@/components/ui/dropdown-menu";
import { Skeleton } from "@/components/ui/skeleton";
import type { Notebook } from "@/engine";

interface Props {
  notebooks: Notebook[] | undefined;
  loadFailed?: boolean;
  selectedId: string | undefined;
  onSignOut?: () => void;
  onMenu?: () => void;
  deviceId: string | null;
}

export function NotebookNav({ notebooks, loadFailed = false, selectedId, onSignOut, onMenu, deviceId }: Props) {
  const [handOffOpen, setHandOffOpen] = useState(false);
  const selected = notebooks?.find((n) => n.id === selectedId);

  return (
    <div className="flex h-11 shrink-0 items-center gap-1 border-b bg-background px-2 sm:px-3">
      {loadFailed && !notebooks ? (
        <p className="min-w-0 flex-1 truncate px-2 text-xs text-destructive">Notebooks did not load.</p>
      ) : notebooks === undefined ? (
        <Skeleton className="h-7 w-28 rounded-sm" />
      ) : (
        <button
          type="button"
          className="min-w-0 flex-1 truncate rounded-sm bg-foreground px-2.5 py-1 text-left text-sm font-medium text-background"
          onClick={onMenu}
        >
          {selected?.title ?? "Notebooks"}
        </button>
      )}
      <button
        type="button"
        className="ml-1 shrink-0 rounded-md px-2 py-1 text-sm font-medium text-foreground hover:bg-muted"
        onClick={() => setHandOffOpen(true)}
      >
        Hand off
      </button>
      <DropdownMenu>
        <DropdownMenuTrigger
          aria-label="Settings"
          className="ml-1 inline-flex size-7 shrink-0 items-center justify-center rounded-md text-muted-foreground transition-colors hover:bg-muted hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
        >
          <Settings className="size-4" />
        </DropdownMenuTrigger>
        <DropdownMenuContent align="end" className="w-56">
          <DropdownMenuGroup>
            <DropdownMenuLabel className="font-normal text-muted-foreground">Companion</DropdownMenuLabel>
          </DropdownMenuGroup>
          <DropdownMenuSeparator />
          {onSignOut ? (
            <DropdownMenuItem onClick={onSignOut}>Sign out</DropdownMenuItem>
          ) : (
            <DropdownMenuItem disabled>Signed in via device</DropdownMenuItem>
          )}
        </DropdownMenuContent>
      </DropdownMenu>
      <HandOffDialog open={handOffOpen} onOpenChange={setHandOffOpen} deviceId={deviceId} />
    </div>
  );
}
