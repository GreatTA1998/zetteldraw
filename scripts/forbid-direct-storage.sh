#!/usr/bin/env bash
# CI guard: blob backends only inside allowlisted adapters (ZD-124).
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

ALLOW='(^|/)(server/src/blob-store\.ts|workers/sync/src/blob-store\.ts|workers/ink/|workers/tip/|workers/backup-dropbox/|scripts/forbid-direct-storage\.sh)'

fail=0
check() {
  local pattern="$1"
  local label="$2"
  local hits
  hits="$(rg -n --glob '!**/node_modules/**' --glob '!**/package-lock.json' --glob '!**/*.md' \
    -e "$pattern" . || true)"
  if [[ -z "$hits" ]]; then
    return 0
  fi
  local bad
  bad="$(echo "$hits" | awk -F: '{print $1}' | sort -u | grep -Ev "$ALLOW" || true)"
  if [[ -n "$bad" ]]; then
    echo "FORBIDDEN ($label) outside BlobStore adapters:"
    echo "$hits" | grep -F -f <(echo "$bad") || echo "$hits"
    fail=1
  fi
}

check '@aws-sdk/client-s3' 'aws-sdk S3'
check 'PutObjectCommand|GetObjectCommand|HeadObjectCommand|HeadBucketCommand|CreateBucketCommand' 'S3 commands'
check 'new S3Client' 'S3Client'
check 'supabase\.co/storage' 'Supabase Storage URL'
check "boto3\.client\\(['\"]s3['\"]" 'boto3 S3'
check 'S3InkStorage|s3ClientOptions' 'legacy S3 ink helpers'

if [[ "$fail" -ne 0 ]]; then
  echo "Direct blob-backend calls must live under server/src/blob-store.ts, workers/sync/src/blob-store.ts, or workers/{ink,tip,backup-dropbox}/."
  exit 1
fi
echo "forbid-direct-storage: ok"
