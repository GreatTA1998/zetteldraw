#!/usr/bin/env python3
"""Gate push and PR commands, and refuse a clean finish, on the net LOC check."""
import json, os, re, subprocess, sys

EVENT = sys.argv[1]
CMD = re.compile(r"(^|[\s;&|])(git\s+push|gh\s+pr\s+create|origin\s+pr\s+create)\b")


def closest_base():
    head = subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip()
    cur = subprocess.check_output(["git", "rev-parse", "--abbrev-ref", "HEAD"], text=True).strip()
    best = None
    refs = subprocess.check_output(
        ["git", "for-each-ref", "--format=%(refname:short) %(objectname)", "refs/remotes/origin"],
        text=True,
    )
    for line in refs.splitlines():
        name, sha = line.split()
        if name.removeprefix("origin/") in (cur, "HEAD"):
            continue
        if subprocess.call(["git", "merge-base", "--is-ancestor", sha, head], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL):
            continue
        ahead = int(subprocess.check_output(["git", "rev-list", "--count", f"{sha}..{head}"], text=True))
        if best is None or ahead < best[0] or (ahead == best[0] and name < best[1]):
            best = (ahead, name)
    return best[1] if best else ""


def report():
    base = ""
    up = subprocess.run(
        ["git", "rev-parse", "--abbrev-ref", "--symbolic-full-name", "@{upstream}"],
        text=True, capture_output=True,
    )
    cur = subprocess.check_output(["git", "rev-parse", "--abbrev-ref", "HEAD"], text=True).strip()
    if up.returncode == 0 and up.stdout.strip().removeprefix("origin/") != cur:
        base = up.stdout.strip()
    else:
        base = closest_base()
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
