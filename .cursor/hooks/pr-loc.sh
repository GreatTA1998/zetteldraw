#!/usr/bin/env python3
"""Gate push and PR commands, and refuse a clean finish, on the net LOC check."""
import json, os, re, subprocess, sys

EVENT = sys.argv[1]
CMD = re.compile(r"(^|[\s;&|])(git\s+push|gh\s+pr\s+create|origin\s+pr\s+create)\b")


def report():
    base = ""
    up = subprocess.run(
        ["git", "rev-parse", "--abbrev-ref", "--symbolic-full-name", "@{upstream}"],
        text=True, capture_output=True,
    )
    cur = subprocess.check_output(["git", "rev-parse", "--abbrev-ref", "HEAD"], text=True).strip()
    if up.returncode == 0 and up.stdout.strip().removeprefix("origin/") != cur:
        base = up.stdout.strip()
    proc = subprocess.run(["scripts/pre-pr-loc.sh", base], text=True, capture_output=True)
    return proc.returncode, (proc.stdout + proc.stderr).strip()


def main():
    data = json.load(sys.stdin)
    root = subprocess.check_output(["git", "rev-parse", "--show-toplevel"], text=True).strip()
    os.chdir(root)
    subprocess.run(["sh", "scripts/install-loc-hooks.sh"], check=False)
    if EVENT == "install":
        json.dump({"permission": "allow"}, sys.stdout)
        return
    if EVENT == "stop":
        code, text = report()
        if data.get("status") == "completed" and code:
            json.dump({"followup_message": text}, sys.stdout)
        else:
            json.dump({}, sys.stdout)
        return
    command = data.get("command") or ""
    if not CMD.search(command):
        json.dump({"permission": "allow"} if EVENT == "before" else {}, sys.stdout)
        return
    code, text = report()
    if EVENT == "after":
        json.dump({"additional_context": text}, sys.stdout)
        return
    if code:
        json.dump({"permission": "deny", "user_message": "Net LOC check failed.", "agent_message": text}, sys.stdout)
    else:
        json.dump({"permission": "allow", "agent_message": text}, sys.stdout)


if __name__ == "__main__":
    main()
