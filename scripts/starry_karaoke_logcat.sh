#!/system/bin/sh
# StarryStream karaoke playback log capture (run as root).
#
# Usage:  su -c 'sh /data/local/tmp/starry_karaoke_logcat.sh [seconds]'
# Default: 120 seconds. Start it, switch to Lumison, play a track with Sing
# enabled and reproduce the sudden speed-up / glitch. Files are written to
# /sdcard/Download/ (all-buffer log + audio/karaoke-filtered extract).

DUR=${1:-120}
case "$DUR" in *[!0-9]*) DUR=120 ;; esac
OUTDIR=/sdcard/Download
mkdir -p "$OUTDIR" 2>/dev/null || OUTDIR=/sdcard
TS=$(date +%Y%m%d-%H%M%S 2>/dev/null || echo now)
FULL="$OUTDIR/starry-karaoke-$TS.log"
FILTERED="$OUTDIR/starry-karaoke-$TS-filtered.log"

LOGCAT=$(command -v logcat 2>/dev/null || echo /system/bin/logcat)
echo "Clearing logcat and recording for ${DUR}s (all buffers)..."
$LOGCAT -b all -c 2>/dev/null || true
$LOGCAT -b all -v threadtime > "$FULL" 2>&1 &
PID=$!

cleanup() {
    kill "$PID" 2>/dev/null || true
    wait "$PID" 2>/dev/null || true
}
trap 'cleanup; echo "Stopped early."; exit 0' INT TERM

echo "Now switch to Lumison and play with Sing enabled; reproduce the speed-up."
sleep "$DUR"
cleanup
trap - INT TERM

# Filter for karaoke / audio-sink / AutoMix / pitch / underrun related lines.
if command -v grep >/dev/null 2>&1; then
    grep -iE 'karaoke|starry|MusicService|AutoMix|TimePitch|SmartPcm|AudioTrack|AudioSink|AudioFlinger|ExoPlayer|PlaybackParam|speed|underrun|starve|timing|flow|flush|engine|resampl|Sonic|pitch|drop' "$FULL" > "$FILTERED" 2>/dev/null || true
fi

echo "--- result ---"
echo "Full log:     $FULL ($(wc -c < "$FULL" 2>/dev/null) bytes)"
if [ -s "$FILTERED" ]; then
    echo "Filtered log: $FILTERED ($(wc -c < "$FILTERED") bytes)"
else
    echo "Filtered log: empty (send the full log instead)"
fi
echo "Send the filtered log (or the full log if filtered is empty)."
