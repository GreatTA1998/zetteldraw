#!/usr/bin/env python3
"""PR net LOC from the cloc code column.

Usage: scripts/pr-loc.py [base] [--check]
  base defaults to origin/main. Counts base...HEAD (merge-base of base and HEAD).
  Production: app/src/main, server/src, web/src, shared/*/src, workers/*/src.
  Tests: app/src/test, app/src/androidTest, and test/testdata/fixture paths,
  plus *.test.* and *.spec.*. Lockfiles and generated trees are excluded.
  --check exits 1 when production net is greater than 5 and the PR body has
  no loc-ok label and no "LOC waiver" line.
"""
import json, os, re, subprocess, sys, tempfile

LANG = "Java,Kotlin,TypeScript,JavaScript,CSS"
SKIP_DIR = "node_modules,dist,build,generated,coverage,.next"
TEST_PART = {"test", "tests", "__tests__", "testdata", "fixtures", "androidTest"}
PROD = ("app/src/main", "server/src", "web/src")
LOCK = re.compile(r"(^|/)(package-lock\.json|pnpm-lock\.yaml|yarn\.lock|.*\.lock)$")
WAIVER = re.compile(r"(?im)^\s*(loc-ok|loc waiver)\b")


def git(*args):
    return subprocess.check_output(["git", *args], text=True, errors="replace")


def kind(path):
    parts = path.split("/")
    name = parts[-1]
    if LOCK.search(path) or name == "gradle-wrapper.jar":
        return None
    if any(p in ("dist", "build", "generated", "node_modules") for p in parts):
        return None
    test = any(p in TEST_PART for p in parts) or ".test." in name or ".spec." in name
    if path.startswith("app/src/test/") or path.startswith("app/src/androidTest/"):
        return "tests"
    if test and (path.startswith(PROD) or path.startswith("shared/") or path.startswith("workers/") or path.startswith("server/") or path.startswith("app/")):
        return "tests"
    if path.startswith("app/src/main/"):
        return "app/src/main"
    if path.startswith("server/src/"):
        return "server/src"
    if path.startswith("web/src/"):
        return "web/src"
    bits = path.split("/")
    if len(bits) >= 4 and bits[0] in ("shared", "workers") and bits[2] == "src":
        return bits[0]
    return None


def export(rev, paths, dest):
    if not paths:
        return
    os.makedirs(dest, exist_ok=True)
    subprocess.check_call(["git", "archive", rev, *paths], stdout=open(os.path.join(dest, ".tar"), "wb"))
    subprocess.check_call(["tar", "-xf", os.path.join(dest, ".tar"), "-C", dest])
    os.remove(os.path.join(dest, ".tar"))


def cloc_code(root):
    if not os.path.isdir(root) or not any(os.scandir(root)):
        return 0
    out = subprocess.check_output(
        ["cloc", "--quiet", "--csv", f"--include-lang={LANG}", f"--exclude-dir={SKIP_DIR}", root],
        text=True, stderr=subprocess.DEVNULL,
    )
    for line in out.splitlines():
        cols = line.split(",")
        if len(cols) >= 5 and cols[1] == "SUM":
            return int(cols[4])
    return 0


def changed(base):
    rows = []
    for line in git("diff", "--numstat", f"{base}...HEAD").splitlines():
        add, delete, path = line.split("\t", 2)
        if add == "-":
            continue
        path = path.split(" => ")[-1].strip('"')
        bucket = kind(path)
        if bucket:
            rows.append((bucket, path, int(add), int(delete)))
    return rows


def measure(base):
    rows = changed(base)
    buckets = ["app/src/main", "server/src", "shared", "workers", "web/src", "tests"]
    report = {b: {"code": 0, "add": 0, "del": 0} for b in buckets}
    merge = git("merge-base", base, "HEAD").strip()
    with tempfile.TemporaryDirectory() as tmp:
        for bucket in buckets:
            paths = sorted({p for b, p, _, _ in rows if b == bucket})
            if not paths:
                continue
            before, after = os.path.join(tmp, "b", bucket), os.path.join(tmp, "h", bucket)
            exist_b = [p for p in paths if subprocess.call(["git", "cat-file", "-e", f"{merge}:{p}"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL) == 0]
            exist_h = [p for p in paths if subprocess.call(["git", "cat-file", "-e", f"HEAD:{p}"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL) == 0]
            export(merge, exist_b, before)
            export("HEAD", exist_h, after)
            report[bucket]["code"] = cloc_code(after) - cloc_code(before)
        for bucket, _, add, delete in rows:
            report[bucket]["add"] += add
            report[bucket]["del"] += delete
    return merge, report


def waived():
    labels = os.environ.get("NETLOC_LABELS", "")
    body = os.environ.get("NETLOC_BODY", "")
    ev = os.environ.get("GITHUB_EVENT_PATH")
    if ev and os.path.isfile(ev):
        pr = json.load(open(ev, encoding="utf-8")).get("pull_request") or {}
        labels += "," + ",".join(lb.get("name", "") for lb in pr.get("labels") or [])
        body = pr.get("body") or body
    names = {x.strip() for x in labels.split(",") if x.strip()}
    return "loc-ok" in names or bool(WAIVER.search(body or ""))


def render(base, merge, report):
    prod = 0
    lines = [f"base {base} ({merge[:12]})...HEAD", "cloc code column; lockfiles and generated files excluded"]
    for name in ("app/src/main", "server/src", "shared", "workers", "web/src"):
        row = report[name]
        prod += row["code"]
        lines.append(f"{name:<14} net {row['code']:+d}  raw +{row['add']}/-{row['del']}")
    lines.append(f"{'production':<14} net {prod:+d}")
    t = report["tests"]
    lines.append(f"{'tests':<14} net {t['code']:+d}  raw +{t['add']}/-{t['del']}")
    return prod, "\n".join(lines) + "\n"


def main():
    args = [a for a in sys.argv[1:] if a != "--check"]
    check = "--check" in sys.argv[1:]
    if len(args) > 1 or any(a.startswith("-") for a in args):
        sys.stderr.write(__doc__)
        return 2
    os.chdir(git("rev-parse", "--show-toplevel").strip())
    base = args[0] if args else os.environ.get("NETLOC_BASE", "origin/main")
    merge, report = measure(base)
    prod, text = render(base, merge, report)
    sys.stdout.write(text)
    summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary:
        open(summary, "a", encoding="utf-8").write("## Net LOC\n\n```\n" + text + "```\n")
    if check and prod > 5 and not waived():
        sys.stderr.write(f"production net {prod:+d} is above +5 and the PR has no loc-ok label or LOC waiver\n")
        return 1
    if check and prod > 5:
        print("check: production net above +5, waived")
    return 0


if __name__ == "__main__":
    sys.exit(main())
