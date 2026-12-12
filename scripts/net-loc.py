#!/usr/bin/env python3
"""Net LOC from git numstat. Token-free path rules only.

Usage: scripts/net-loc.py [base] [--check] [--self-test]
  base defaults to origin/main (or "base" in .netloc.json). Diff is base...HEAD.
  Headline is production net. Tests are one informational line.
  Production: app/src/main, server/src, workers/*/src, shared/*/src, web/src,
  excluding test/, tests/, __tests__, testdata, fixtures, androidTest,
  *.test.*, *.spec.*. Docs, scripts, lockfiles, generated files do not count.
  --check exits 1 when production net > 0, unless NETLOC_ALLOW=1 or label loc-ok
  (NETLOC_LABELS or the GitHub event labels).
  --self-test builds a fixture repo and checks the counts.
"""
import json, os, subprocess, sys, tempfile

PROD = ("app/src/main/", "server/src/", "web/src/")
SKIP_DIR = {"test", "tests", "__tests__", "testdata", "fixtures", "androidTest"}
LOCK = {"package-lock.json", "pnpm-lock.yaml", "yarn.lock", "npm-shrinkwrap.json",
        "Cargo.lock", "go.sum", "poetry.lock", "Pipfile.lock", "composer.lock", "Gemfile.lock"}


def prod_path(path):
    if path.startswith(PROD):
        return True
    p = path.split("/")
    return len(p) >= 4 and p[0] in ("workers", "shared") and p[2] == "src"


def side(path):
    parts = path.split("/")
    name = parts[-1]
    if any(x in SKIP_DIR for x in parts):
        return True
    return ".test." in name or ".spec." in name


def skipped(path):
    name = path.rsplit("/", 1)[-1]
    if name in LOCK or name.endswith(".lock") or name == "gradle-wrapper.jar":
        return True
    return any(x in path.split("/") for x in ("dist", "build", ".next", "generated", "schemas"))


def numstat_path(raw):
    raw = raw.strip().strip('"')
    if " => " not in raw:
        return raw
    if "{" in raw:
        pre, rest = raw.split("{", 1)
        mid, post = rest.split("}", 1)
        return pre + mid.split(" => ", 1)[1] + post
    return raw.split(" => ", 1)[1]


def labels():
    names = [x.strip() for x in os.environ.get("NETLOC_LABELS", "").split(",") if x.strip()]
    ev = os.environ.get("GITHUB_EVENT_PATH")
    if ev and os.path.isfile(ev):
        with open(ev, encoding="utf-8") as f:
            pr = json.load(f).get("pull_request") or {}
        names += [lb.get("name", "") for lb in pr.get("labels") or []]
    return names


def count(base):
    prod, tests = [0, 0], [0, 0]
    diff = subprocess.check_output(["git", "diff", "--numstat", f"{base}...HEAD"], text=True, errors="replace")
    for line in diff.splitlines():
        parts = line.split("\t")
        if len(parts) < 3 or parts[0] == "-":
            continue
        path = numstat_path(parts[2])
        if skipped(path):
            continue
        add, delete = int(parts[0]), int(parts[1])
        if side(path):
            tests[0] += add; tests[1] += delete
        elif prod_path(path):
            prod[0] += add; prod[1] += delete
    return prod, tests


def report(base):
    (pa, pd), (ta, td) = count(base)
    print(f"base {base}...HEAD")
    print(f"production   net {pa - pd:+d}  raw +{pa}/-{pd}")
    print(f"tests        net {ta - td:+d}  raw +{ta}/-{td}")
    return pa - pd


def self_test():
    files = {
        "app/src/main/A.java": "a\n",
        "server/src/s.ts": "s\n",
        "web/src/w.ts": "w\n",
        "workers/sync/src/k.ts": "k\n",
        "shared/zdl/src/z.ts": "z\n",
        "app/src/test/ATest.java": "t\n",
        "web/src/w.test.ts": "t\n",
        "shared/zdl/testdata/v.json": "{}\n",
        "docs/readme.md": "d\n",
        "scripts/harness.sh": "h\n",
        "package-lock.json": "{}\n",
    }
    with tempfile.TemporaryDirectory() as tmp:
        def git(*a):
            subprocess.check_call(["git", *a], cwd=tmp, stdout=subprocess.DEVNULL)
        git("init", "-q")
        git("config", "user.email", "netloc@test")
        git("config", "user.name", "netloc")
        for path, body in files.items():
            os.makedirs(os.path.join(tmp, os.path.dirname(path)), exist_ok=True)
            open(os.path.join(tmp, path), "w").write(body)
        git("add", ".")
        git("commit", "-qm", "base")
        base = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=tmp, text=True).strip()
        open(os.path.join(tmp, "app/src/main/A.java"), "w").write("a\nb\n")
        open(os.path.join(tmp, "web/src/w.ts"), "w").write("w\nw2\n")
        open(os.path.join(tmp, "app/src/test/ATest.java"), "w").write("t\nt2\nt3\n")
        open(os.path.join(tmp, "docs/readme.md"), "w").write("d\n" * 8)
        open(os.path.join(tmp, "scripts/harness.sh"), "w").write("h\n" * 5)
        open(os.path.join(tmp, "package-lock.json"), "w").write("{}\n{}\n")
        git("add", ".")
        git("commit", "-qm", "change")
        here = os.getcwd()
        os.chdir(tmp)
        try:
            (pa, pd), (ta, td) = count(base)
        finally:
            os.chdir(here)
    # production +2 (A.java +1, w.ts +1). tests +2. docs/scripts/lock ignored.
    if (pa, pd, ta, td) != (2, 0, 2, 0):
        sys.stderr.write(f"self-test failed: prod +{pa}/-{pd} tests +{ta}/-{td}\n")
        return 1
    print("self-test ok")
    return 0


def main():
    if "--self-test" in sys.argv[1:]:
        return self_test()
    args = [a for a in sys.argv[1:] if a != "--check"]
    check = "--check" in sys.argv[1:]
    if any(a.startswith("-") for a in args) or len(args) > 1:
        sys.stderr.write(__doc__)
        return 2
    root = subprocess.check_output(["git", "rev-parse", "--show-toplevel"], text=True).strip()
    os.chdir(root)
    base = args[0] if args else "origin/main"
    cfg = os.path.join(root, ".netloc.json")
    if not args and os.path.isfile(cfg):
        with open(cfg, encoding="utf-8") as f:
            base = json.load(f).get("base", base)
    prod_net = report(base)
    if check and prod_net > 0:
        if os.environ.get("NETLOC_ALLOW") == "1" or "loc-ok" in labels():
            print("check: production net > 0 allowed by override")
            return 0
        print("check: production net > 0 (set NETLOC_ALLOW=1 or label loc-ok)", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
