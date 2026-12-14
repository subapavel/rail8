#!/usr/bin/env bash
# Fetches each W3C suite of ratchet/suites.tsv into <dir>/<name>, unless that version is there already. A suite in a git
# repository is fetched at its pinned commit; a suite published as a .tar.gz archive is downloaded, checked against its
# pinned SHA-256 and unpacked.
#
#   scripts/fetch-w3c.sh <dir>
set -euo pipefail
here=$(CDPATH='' cd -- "$(dirname -- "$0")/.." && pwd)
dir=${1:?usage: fetch-w3c.sh <dir>}
mkdir -p "$dir"
grep -v '^#' "$here/ratchet/suites.tsv" | while IFS=$'\t' read -r name repo commit; do
  target=$dir/$name
  if [[ $repo == *.tar.gz ]]; then
    if [ "$(cat "$target/.sha256" 2> /dev/null || true)" = "$commit" ]; then
      echo "fetch-w3c: $name at $commit already"
      continue
    fi
    rm -rf "$target" "$target.tar.gz"
    mkdir -p "$target"
    curl -fsSL --retry 4 -o "$target.tar.gz" "$repo"
    actual=$(sha256sum "$target.tar.gz" | cut -d' ' -f1)
    [ "$actual" = "$commit" ] || { echo "fetch-w3c: $name has SHA-256 $actual, not $commit" >&2; exit 1; }
    tar -xzf "$target.tar.gz" -C "$target" --no-same-owner --no-same-permissions
    rm "$target.tar.gz"
    echo "$commit" > "$target/.sha256"
    echo "fetch-w3c: $name at $commit"
    continue
  fi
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
