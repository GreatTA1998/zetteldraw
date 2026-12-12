#!/usr/bin/env bash
# Compatibility wrapper: same read path as read-device-logs.sh.
exec "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/read-device-logs.sh" "$@"
