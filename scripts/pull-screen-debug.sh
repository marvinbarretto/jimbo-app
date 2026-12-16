#!/usr/bin/env bash
# Copy the Instagram debug dump (ScreenDebugDump) off the phone and summarise it.
#
#   scripts/pull-screen-debug.sh          # say what is on the phone
#   scripts/pull-screen-debug.sh --live   # copy it to ~/jimbo-screen-debug and summarise
#
# The dump holds friends' posts: it goes to this folder on this Mac and nowhere
# else, and never into a repo. Nothing is deleted from the phone.
set -euo pipefail

PKG=dev.marvinbarretto.jimbo
DEST="${SCREEN_DEBUG_DIR:-$HOME/jimbo-screen-debug}"

count() { adb shell "run-as $PKG sh -c 'ls no_backup/screen-debug 2>/dev/null | grep -c $1$'" | tr -d '\r' || true; }
echo "on the phone: $(count json) screens, $(count jpg) pictures"
[ "${1:-}" = "--live" ] || { echo "pass --live to copy them to $DEST"; exit 0; }

mkdir -p "$DEST"
chmod 700 "$DEST"
adb exec-out run-as "$PKG" tar -C no_backup/screen-debug -cf - . | tar -xf - -C "$DEST"

python3 -I - "$DEST" <<'PY'
import collections, json, pathlib, sys
frames = [json.loads(p.read_text()) for p in sorted(pathlib.Path(sys.argv[1]).glob('*.json'))]
posts = {}
for f in frames:
    for p in f['posts']:
        posts[p['hash']] = p
print(f"{len(frames)} screens, {sum(f['image'] for f in frames)} with a picture, "
      f"{sum(not f['posts'] for f in frames)} where no post was recognised")
print(f"{len(posts)} posts from {len({p['handle'] for p in posts.values()})} accounts, "
      f"{sum(p['allowlisted'] for p in posts.values())} of them from listed accounts")
print("kinds:", dict(collections.Counter(p['kind'] for p in posts.values())))
PY
