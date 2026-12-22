#!/usr/bin/env bash
# Parse only the explicit success record from validator-push-cli 1.1.0-alpha01.
# The CLI can exit zero even when one or more checks failed.
set -euo pipefail

output="$(cat)"
if grep -Eq '^Failed check:|[Vv]alidation unsuccessful' <<< "$output"; then
  echo "watch face validator reported a failed check" >&2
  exit 1
fi

token="$(printf '%s\n' "$output" | sed -n 's/^No failing checks detected, generated token: //p')"
# The pinned validator emits a two-part base64 token; reject ambiguous,
# incomplete, diagnostic or repeated lines rather than guessing a token.
if ! [[ "$token" =~ ^[A-Za-z0-9+/]{43}=:[A-Za-z0-9+/]+={0,2}$ ]]; then
  echo "watch face validator did not emit a valid success token" >&2
  exit 1
fi
printf '%s' "$token"
