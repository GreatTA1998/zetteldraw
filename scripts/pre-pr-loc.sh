#!/usr/bin/env python3
"""Deterministic net LOC for owned feature code.

Usage: scripts/pre-pr-loc.sh [base] [head]
  base defaults to the merge-base of head with origin/main.
  head defaults to HEAD. --index measures the index tree instead of head.
  Reads git objects only. Exit 1 when production net > 0 unless loc-waiver
  in that tree is the merge-base SHA, or LOC_WAIVER=loc-ok.
"""
import os, subprocess, sys

AREAS = ("app", "web", "server", "shared", "workers", "scripts")
GATE = ("app", "web", "server", "shared", "workers")
CODE = {
    ".java", ".kt", ".kts", ".ts", ".tsx", ".js", ".jsx", ".mjs", ".cjs",
    ".css", ".py", ".sh", ".sql", ".xml",
}
# One exclusion list: lockfiles, generated/build, vendored engine, binaries.
EXCLUDE_DIR = {
    "node_modules", "dist", "build", "generated", "coverage", ".next", "out",
    ".gradle", ".cxx",
}
EXCLUDE_PREFIX = ("web/public/engine/",)
EXCLUDE_NAME = {
    "package-lock.json", "pnpm-lock.yaml", "yarn.lock", "gradle-wrapper.jar",
}
EXCLUDE_SUFFIX = {
    ".wasm", ".jar", ".png", ".jpg", ".jpeg", ".gif", ".webp", ".ico", ".svg",
    ".wav", ".mp3", ".apk", ".aab", ".so", ".keystore", ".jks", ".zdl", ".bin",
    ".lock", ".woff", ".woff2", ".ttf", ".otf", ".pdf",
}
TEST_DIR = {"test", "tests", "__tests__", "testdata", "fixtures", "androidTest"}


def git(*args):
    return subprocess.check_output(["git", *args], text=True, errors="replace")


def resolve(ref):
    return git("rev-parse", "--verify", ref).strip()


def excluded(path):
    parts = path.split("/")
    name = parts[-1]
    if any(p in EXCLUDE_DIR for p in parts):
        return True
    if path.startswith(EXCLUDE_PREFIX) or name in EXCLUDE_NAME:
        return True
    lower = name.lower()
    return any(lower.endswith(suf) for suf in EXCLUDE_SUFFIX)


def area_of(path):
    top = path.split("/", 1)[0]
    return top if top in AREAS else None


def is_test(path):
    parts = path.split("/")
    name = parts[-1]
    return any(p in TEST_DIR for p in parts) or ".test." in name or ".spec." in name


def owned(path):
    if excluded(path) or area_of(path) is None:
        return False
    dot = path.rfind(".")
    return dot >= 0 and path[dot:].lower() in CODE


def waiver_ok(tree, merge, head):
    shown = subprocess.run(
        ["git", "show", f"{tree}:loc-waiver"],
        text=True, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
    )
    body = shown.stdout if shown.returncode == 0 else ""
    return body.strip() == merge or os.environ.get("LOC_WAIVER") == "loc-ok"


def measure(base_tree, head_tree):
    rows = {a: {"prod": [0, 0], "test": [0, 0]} for a in AREAS}
    raw = git("diff", "--numstat", "--no-renames", base_tree, head_tree)
    for line in raw.splitlines():
        add, delete, path = line.split("\t", 2)
        if add == "-" or not owned(path):
            continue
        bucket = "test" if is_test(path) else "prod"
        slot = rows[area_of(path)][bucket]
        slot[0] += int(add)
        slot[1] += int(delete)
    return rows


def render(base_label, merge, head, rows):
    lines = [f"base {base_label} {merge}", f"head {head}"]
    prod = test = 0
    for area in AREAS:
        for kind in ("prod", "test"):
            add, delete = rows[area][kind]
            net = add - delete
            if area in GATE and kind == "prod":
                prod += net
            if kind == "test":
                test += net
            lines.append(f"{area} {kind} +{add}/-{delete} net {net:+d}")
    lines.append(f"production net {prod:+d}")
    lines.append(f"tests net {test:+d}")
    return prod, "\n".join(lines) + "\n"


def main():
    args = sys.argv[1:]
    index = "--index" in args
    args = [a for a in args if a != "--index"]
    if len(args) > 2 or any(a.startswith("-") for a in args):
        sys.stderr.write(__doc__)
        return 2
    os.chdir(git("rev-parse", "--show-toplevel").strip())
    head_ref = args[1] if len(args) == 2 else "HEAD"
    head = resolve(head_ref)
    if args and args[0]:
        base_label = args[0]
        base = resolve(base_label)
    else:
        base_label = "origin/main"
        base = resolve("origin/main")
    merge = git("merge-base", base, head).strip()
    head_tree = git("write-tree").strip() if index else head
    head_label = head_tree if index else head
    rows = measure(merge, head_tree)
    prod, text = render(base_label, merge, head_label, rows)
    sys.stdout.write(text)
    summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary:
        open(summary, "a", encoding="utf-8").write("```\n" + text + "```\n")
    if prod > 0 and not waiver_ok(head_tree, merge, head_label):
        sys.stderr.write(f"production net {prod:+d}\n")
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
