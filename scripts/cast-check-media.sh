#!/usr/bin/env bash
# Makes the film and subtitle the cast check plays (scripts/cast-check.py): ten minutes of
# H.264 with two audio tracks in different languages, and an SRT with a new cue every 0.6-2.3 s.
# Ten minutes because the phone offers a resume only while more than the last 30 s remain, and
# the check has played, sought, skipped and reloaded a good while by the time it stops.
#
# The picture is a dark field with a small moving pattern in its top-left corner. Every cue is
# placed at the top centre ({\an8}): the TV's controls cover the bottom of the screen whenever
# the player stops to fill its buffer, and on the emulator that is about once a second, while the
# top centre stays clear, so the subtitle lines are the only bright thing there. A long line and
# a single character take turns, so a drawn subtitle makes that area swing again and again, which
# nothing else on the screen does. Their lengths vary so that screen readings taken at a steady
# rate (one can take five seconds on the emulator) never keep landing on the same cue kind. No
# gap is long, because Media3 skips the cue already showing when a subtitle is attached mid-film.
set -euo pipefail

out=${1:?usage: cast-check-media.sh <output-directory>}
seconds=600
film="$out/Flick.Test.Film.2024.mp4"
subtitle="$out/Flick.Test.Film.2024.en.srt"
mkdir -p "$out"

ffmpeg -hide_banner -loglevel error -y \
  -f lavfi -i "color=c=0x181818:s=640x360:r=30:d=$seconds" \
  -f lavfi -i "testsrc2=s=160x90:r=30:d=$seconds" \
  -f lavfi -i "sine=frequency=440:sample_rate=48000:duration=$seconds" \
  -f lavfi -i "sine=frequency=660:sample_rate=48000:duration=$seconds" \
  -filter_complex "[0:v][1:v]overlay=x=16:y=16,format=yuv420p[v];[2:a]aformat=channel_layouts=stereo[a0];[3:a]aformat=channel_layouts=stereo[a1]" \
  -map "[v]" -map "[a0]" -map "[a1]" \
  -c:v libx264 -profile:v main -preset veryfast -crf 30 -g 60 -keyint_min 60 -sc_threshold 0 \
  -c:a aac -b:a 64k \
  -metadata:s:a:0 language=eng -metadata:s:a:1 language=spa \
  -disposition:a:0 default -disposition:a:1 0 \
  -movflags +faststart \
  "$film"

python3 - "$subtitle" "$seconds" <<'PY'
import sys
path, seconds = sys.argv[1], int(sys.argv[2])
def stamp(ms):
    return "%02d:%02d:%02d,%03d" % (ms // 3_600_000, ms // 60_000 % 60, ms // 1000 % 60, ms % 1000)
lines = (1000, 1700, 600, 2300, 1300, 800, 2000)
dots = (900, 1500, 2200, 700, 1900, 1100)
with open(path, "w", encoding="utf-8", newline="\n") as f:
    n, at = 0, 0
    while at < seconds * 1000:
        length = (dots[n // 2 % len(dots)] if n % 2 == 0 else lines[n // 2 % len(lines)])
        text = "{\\an8}" + ("FLICK SUBTITLE CHECK LINE %d" % n if n % 2 else ".")
        f.write("%d\n%s --> %s\n%s\n\n" % (n + 1, stamp(at), stamp(at + length - 50), text))
        n, at = n + 1, at + length
PY

ls -l "$film" "$subtitle"
