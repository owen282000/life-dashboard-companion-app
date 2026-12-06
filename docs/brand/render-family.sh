#!/bin/sh
# Renders the pictures of the "Part of Life Dashboard" README section from
# docs/brand/family-card.html into docs/family/, for GitHub's dark and light mode: the five
# tiles, the wire with the protocol, the bracket above the cards and the six chips, and the
# "You're here" variant of each of them but the bracket and Your own server. Run from the
# repository root. The same family-card.html and this script are in the two apps, the
# integration, the stack and Wake, and those keep every picture; the cards and the protocol only
# keep the pictures their own README shows.
#
# The page writes the size of each piece in its title. This script reads that first and then
# takes the picture at exactly that size, at twice the pixels, so the README shows it at the
# width in the title.
set -e
CHROME="/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"
PAGE="file://$PWD/docs/brand/family-card.html"
mkdir -p docs/family
chrome() {
  "$CHROME" --headless=new --use-mock-keychain --password-store=basic --hide-scrollbars \
    --virtual-time-budget=2000 "$@" 2>/dev/null
}
shot() { # shot <out> <query>
  size=$(chrome --dump-dom "$PAGE?$2" | sed -n 's:.*<title>\([0-9]*x[0-9]*\)</title>.*:\1:p')
  [ -n "$size" ] || { echo "no size for $2" >&2; exit 1; }
  chrome --screenshot="$PWD/docs/family/$1" --window-size="$(echo "$size" | tr x ,)" \
    --force-device-scale-factor=2 --default-background-color=00000000 "$PAGE?$2"
  echo "$1 $size"
}
for theme in dark light; do
  for p in android ios ha stack; do
    shot "$p-$theme.png" "p=$p&theme=$theme"
    shot "$p-here-$theme.png" "p=$p&theme=$theme&here=1"
  done
  for p in sleep screen-time year activity before-bed wake; do
    shot "chip-$p-$theme.png" "p=$p&theme=$theme"
    shot "chip-$p-here-$theme.png" "p=$p&theme=$theme&here=1"
  done
  shot "own-server-$theme.png" "p=own-server&theme=$theme"
  shot "wire-$theme.png" "p=wire&theme=$theme"
  shot "wire-here-$theme.png" "p=wire&theme=$theme&here=1"
  shot "bracket-$theme.png" "p=bracket&theme=$theme"
done
