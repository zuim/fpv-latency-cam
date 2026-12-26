#!/bin/bash
# One camera attempt on the connected phone, see ProbeActivity: tools/probe.sh --ei fps 480 --ef zoom 1.1
# Prints the app's lines and, after a failure, what the driver complained about.
adb logcat -c
adb shell am start -W -n org.fpvlatency.cam/.ProbeActivity "$@" >/dev/null
for _ in $(seq 44); do
    out=$(adb logcat -d -v raw -s FpvProbe:I)
    grep -q RESULT <<<"$out" && break
    sleep 0.25
done
echo "## $*"
grep -vE "^-+ beginning|begin |^\s+at (android|java|kotlin)" <<<"$out"
if ! grep -q "RESULT OK" <<<"$out"; then
    adb logcat -d -v raw | grep -E "ValidateDependence|Execute Failed for IQ|Submission failed|ERROR.*(SENSOR|ISP|PPROC).*(ail|nvalid)|Error configuring" | cut -c1-420 | sort | uniq -c | sort -rn | head -8
    sleep 4 # the driver restarts
else
    sleep 1 # the screen closes
fi
