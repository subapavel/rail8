#!/usr/bin/env bash
# Fetches each W3C suite of ratchet/suites.tsv at its pinned commit into <dir>/<name>, unless a checkout of that commit
# is there already.
#
#   scripts/fetch-w3c.sh <dir>
set -euo pipefail
here=$(CDPATH='' cd -- "$(dirname -- "$0")/.." && pwd)
dir=${1:?usage: fetch-w3c.sh <dir>}
mkdir -p "$dir"
grep -v '^#' "$here/ratchet/suites.tsv" | while IFS=$'\t' read -r name repo commit; do
  target=$dir/$name
  if [ "$(git -C "$target" rev-parse HEAD 2> /dev/null || true)" = "$commit" ]; then
    echo "fetch-w3c: $name at $commit already"
    continue
  fi
  rm -rf "$target"
  git init -q "$target"
  git -C "$target" fetch -q --depth 1 "$repo" "$commit"
  git -C "$target" -c advice.detachedHead=false checkout -q FETCH_HEAD
  [ "$(git -C "$target" rev-parse HEAD)" = "$commit" ] || { echo "fetch-w3c: $name is not at $commit" >&2; exit 1; }
  echo "fetch-w3c: $name at $commit"
done
