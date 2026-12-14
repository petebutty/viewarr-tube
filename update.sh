#!/bin/bash
# Brings SmartTube's YouTube code inside the Viewarr Tube plugin up to date.
# The plugin is built from two of SmartTube's libraries, kept exactly as they come (never edited here). This takes
# the versions SmartTube's own app is built from right now, lists what changed, and raises the plugin's version.
# It doesn't build or install anything: ./gradlew :engine:assembleStstableRelease after.
# Usage: update.sh [check]     "check" only looks and lists; nothing is changed.
cd "$(dirname "$0")" || exit 1
MODE="${1:-update}"
changed=0
for m in MediaServiceCore SharedModules; do
  if [ -n "$(git -C "$m" status --porcelain)" ]; then echo "$m has local changes: it must stay as it comes. Stopping."; exit 1; fi
  want=$(curl -fsS -m 20 -A curl "https://api.github.com/repos/yuliskov/SmartTube/contents/$m?ref=master" | sed -n 's/.*"sha": *"\([0-9a-f]\{40\}\)".*/\1/p' | head -1)
  have=$(git -C "$m" rev-parse HEAD)
  if [ -z "$want" ]; then echo "$m: GitHub didn't say which version SmartTube uses. Stopping."; exit 1; fi
  if [ "$want" = "$have" ]; then echo "$m: up to date (${have:0:7})"; continue; fi
  changed=1
  git -C "$m" fetch -q --depth 60 origin "$want" || { echo "$m: couldn't fetch ${want:0:7}. Stopping."; exit 1; }
  echo "$m: ${have:0:7} -> ${want:0:7}"
  git -C "$m" log --format='  %cd  %s' --date=short "$have..$want" 2>/dev/null | head -40
  [ "$MODE" = check ] || git -C "$m" checkout -q --detach "$want" || exit 1
done
if [ "$changed" = 0 ]; then echo "Nothing new."; exit 0; fi
if [ "$MODE" = check ]; then echo "Changes waiting (nothing was changed: run without \"check\" to take them)."; exit 0; fi
# A new version of the plugin: Android only installs an update whose number is higher.
G=engine/build.gradle
code=$(sed -n 's/^ *versionCode \([0-9]*\).*/\1/p' "$G" | head -1)
name=$(sed -n 's/^ *versionName "\([0-9.]*\)".*/\1/p' "$G" | head -1)
newname="${name%.*}.$(( ${name##*.} + 1 ))"
sed -i "s/^\( *versionCode \)$code\$/\1$((code + 1))/; s/^\( *versionName \)\"$name\"/\1\"$newname\"/" "$G"
echo "Viewarr Tube $name -> $newname (build number $((code + 1))). Next: build it and test it on a box"
