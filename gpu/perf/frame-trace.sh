#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Run while interacting with the panel. Uses adb shell, no root or settings changes.
# ANDROID_SERIAL selects the device. Pass the installed package and output directory.
set -euo pipefail
pkg=${1:-dev.idroid.panel}
dir=${2:-work/frame-trace-$(date +%Y%m%d-%H%M%S)}
[[ $pkg =~ ^[a-zA-Z0-9_.]+$ ]] || exit 2
mkdir -p "$dir"
adb get-state >/dev/null
snapshot() {
    adb shell dumpsys thermalservice > "$dir/thermal-$1.txt" || echo "thermal snapshot unavailable" >&2
    adb shell dumpsys meminfo "$pkg" > "$dir/memory-$1.txt" || echo "memory snapshot unavailable" >&2
}
snapshot before
echo "Recording 30 seconds. Scroll Settings and swipe between home pages."
adb shell -T perfetto --txt -c - -o - > "$dir/frames.pftrace" <<CFG
buffers { size_kb: 32768 fill_policy: RING_BUFFER }
duration_ms: 30000
data_sources { config {
    name: "linux.ftrace"
    ftrace_config {
        ftrace_events: "sched/sched_switch"
        ftrace_events: "sched/sched_waking"
        ftrace_events: "power/cpu_frequency"
        atrace_categories: "gfx"
        atrace_categories: "input"
        atrace_apps: "$pkg"
        atrace_apps: "libgpuhost.so"
    }
} }
data_sources { config { name: "linux.process_stats" process_stats_config { scan_all_processes_on_start: true } } }
data_sources { config { name: "android.surfaceflinger.frametimeline" } }
CFG
test -s "$dir/frames.pftrace"
snapshot after
echo "Inspect $dir/frames.pftrace in Perfetto. Track availability varies by Android version and build."
