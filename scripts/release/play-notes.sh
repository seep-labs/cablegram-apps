#!/usr/bin/env bash
# Finds and checks the Google Play "What's new" notes for a release tag.
# Usage: scripts/release/play-notes.sh <app dir> <tag>
#
# Notes live in <app dir>/release-notes/<version>/whatsnew-<language>, for example
# apps/android-phone/release-notes/0.5.1/whatsnew-en-US. <version> is the tag without the leading "v" and without a
# release-candidate suffix, so v0.5.1-rc1 and v0.5.1 share the notes of 0.5.1. <language> is a Play language code
# (en-US, de-DE, fa, ...) and each file holds at most 500 characters, Play's limit.
#
# Prints the notes directory when it exists. A final tag (no hyphen) must have en-US notes, so a release never
# reaches Play without them. A release candidate may have none; it then prints nothing and the upload carries no notes.
set -euo pipefail

app_dir=${1:?usage: play-notes.sh <app dir> <tag>}
tag=${2:?usage: play-notes.sh <app dir> <tag>}
version=${tag#v}
version=${version%%-*}
dir="$app_dir/release-notes/$version"

if [[ ! -d "$dir" ]]; then
  case "$tag" in
    *-*) echo "no Play release notes for $version in $dir; the upload carries none" >&2; exit 0 ;;
    *) echo "missing Play release notes: add $dir/whatsnew-en-US (at most 500 characters)" >&2; exit 1 ;;
  esac
fi

[[ -f "$dir/whatsnew-en-US" ]] || { echo "missing Play release notes: $dir has no whatsnew-en-US" >&2; exit 1; }

for file in "$dir"/*; do
  name=$(basename "$file")
  [[ "$name" =~ ^whatsnew-[A-Za-z]{2,3}(-[A-Za-z0-9]+)?$ ]] || { echo "unexpected file in $dir: $name (expected whatsnew-<language>)" >&2; exit 1; }
  # Play counts characters, not bytes; Persian and Arabic letters take two bytes each.
  chars=$(python3 -c 'import sys; print(len(open(sys.argv[1], encoding="utf-8").read().strip()))' "$file")
  (( chars > 0 )) || { echo "empty Play release notes: $file" >&2; exit 1; }
  (( chars <= 500 )) || { echo "Play release notes too long: $file has $chars characters, the limit is 500" >&2; exit 1; }
done

echo "$dir"
