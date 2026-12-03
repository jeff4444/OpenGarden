#!/bin/zsh
# Clipboard watcher for the rig, on a Mac: each time the clipboard's text changes, posts its
# SHA-256 (first 16 hex digits, of the exact bytes) and its length to the collector. Never the text.
# The clipboard test copies made-up markers and matches them by hash on the collector's timeline:
# when each device got each marker, and that it got it once.
#   tools/rig/clipwatch.sh <dev> <collector url> <token>
dev=$1; url=${2:-http://127.0.0.1:8787}; token=$3
[[ -z $dev || -z $token ]] && { echo "usage: clipwatch.sh <dev> <url> <token>"; exit 2; }
last=""
while true; do
  h=$(pbpaste 2>/dev/null | shasum -a 256 | cut -c1-16)
  if [[ $h != $last ]]; then
    n=$(pbpaste 2>/dev/null | wc -c | tr -d ' ')
    now=$(perl -MTime::HiRes=time -e 'printf "%d", time*1000')
    curl -s -m 2 -X POST "$url/event" -H "X-Rig: $token" -H "Content-Type: application/json" \
      -d "{\"dev\":\"$dev\",\"src\":\"clip\",\"t\":$now,\"sha\":\"$h\",\"len\":$n}" >/dev/null && last=$h
  fi
  sleep 0.2
done
