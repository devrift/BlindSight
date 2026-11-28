#!/usr/bin/env bash
# BlindSight glasses: voice clips live in ONE place in git -
# firmware/esp32_main/data/*.wav (the intentional-binary exception in
# .gitignore). The glasses LittleFS image needs the same six clips, so copy
# them here before "pio run -t uploadfs". Run this from anywhere:
#   firmware/esp32_glasses/sync_clips.sh
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SRC="$HERE/../esp32_main/data"
mkdir -p "$HERE/data"
for clip in analysing careful clear left right stop; do
  cp -v "$SRC/$clip.wav" "$HERE/data/$clip.wav"
done
echo "Clips synced. Now: pio run -t uploadfs"
