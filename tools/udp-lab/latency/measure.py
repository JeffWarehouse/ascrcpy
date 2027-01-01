"""Measure host-side tap to first observed colour transition on a lab AVD."""
import argparse
import io
import json
import math
import re
import subprocess
import sys
import time

from PIL import Image


def locate(image):
    """Find the cyan / magenta / 3x state / magenta / cyan target in a scaled preview."""
    width, height = image.size
    scale = min(1, 640 / max(width, height))
    view = image.convert("RGB").resize((max(1, round(width * scale)), max(1, round(height * scale))))
    pixels = view.load()
    hits = []
    for y in range(0, view.height, 2):
        row = []
        for x in range(view.width):
            r, g, b = pixels[x, y]
            if min(g, b) - r > 80:
                row.append("c")
            elif min(r, b) - g > 80:
                row.append("m")
            elif r - max(g, b) > 80:
                row.append("r")
            elif g - max(r, b) > 80:
                row.append("g")
            else:
                row.append(".")
        match = re.search(r"(c{4,})\.{0,3}(m{4,})\.{0,3}(r{12,}|g{12,})\.{0,3}(m{4,})\.{0,3}(c{4,})", "".join(row))
        if match:
            unit = len(match[3]) / 3
            if all(0.55 * unit <= len(match[k]) <= 1.45 * unit for k in (1, 2, 4, 5)):
                hits.append(((match.start() + match.end()) // 2, y, match[3][0], unit))
    if not hits:
        return None
    x, y, state, unit = hits[len(hits) // 2]
    if len(hits) < max(3, unit / 2) or any(
        abs(px - x) > 3 or abs(py - y) > 1.4 * unit or color != state
        for px, py, color, _ in hits
    ):
        return None
    return round(x / scale), round(y / scale), state


class Controller:
    def __init__(self, serial, avd):
        if not re.fullmatch(r"emulator-[0-9]+", serial) or not avd.strip():
            raise ValueError("Specify a dedicated emulator serial and AVD name")
        self.prefix = ["adb", "-s", serial]
        if self.run("emu", "avd", "name").splitlines()[:1] != [avd.encode()]:
            raise ValueError("AVD name mismatch")

    def run(self, *args):
        return subprocess.check_output([*self.prefix, *args], timeout=10)

    def check_focus(self):
        window = self.run("shell", "dumpsys", "window")
        if not re.search(rb"mCurrentFocus=[^\r\n]*\bernest\.ascrcpy/", window):
            raise ValueError("AScrcpy must be focused")

    def screenshot(self):
        data = self.run("exec-out", "screencap", "-p")
        with Image.open(io.BytesIO(data)) as image:
            return locate(image)

    def tap(self, x, y):
        self.run("shell", "input", "tap", str(x), str(y))


def now_ms():
    return time.monotonic_ns() // 1_000_000


def sample(controller, timeout_ms, clock=now_ms):
    controller.check_focus()
    before = clock()
    target = controller.screenshot()
    calibration = clock() - before
    if target is None:
        raise ValueError("No unambiguous test target, refusing to tap")
    x, y, state = target
    row = {"event": "tapEcho", "tsMs": time.time_ns() // 1_000_000,
           "baselineCaptureMs": calibration, "timeoutMs": timeout_ms}
    start = clock()
    controller.tap(x, y)
    row["tapCommandMs"] = clock() - start
    lower = 0
    polls = 0
    while clock() - start < timeout_ms:
        poll_start = clock() - start
        after = controller.screenshot()
        end = clock() - start
        polls += 1
        if end > timeout_ms:
            break
        if not after or abs(after[0] - x) > 5 or abs(after[1] - y) > 5:
            continue
        if after[2] != state:
            return dict(row, status="observed", polls=polls, lowerMs=lower,
                        observedMs=end, lastCaptureMs=end - poll_start)
        lower = poll_start
    return dict(row, status="timeout", polls=polls, lowerMs=lower, observedMs=None)


def summary(rows, requested):
    values = sorted(r["observedMs"] for r in rows if r["status"] == "observed")

    def percentile(q):
        return values[math.ceil(len(values) * q) - 1] if values else None

    return {"event": "tapSummary", "requested": requested, "observed": len(values),
            "timeouts": len(rows) - len(values), "p50ObservedMs": percentile(.50),
            "p95ObservedMs": percentile(.95)}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--avd", required=True)
    parser.add_argument("--count", type=int, default=10)
    parser.add_argument("--timeout-ms", type=int, default=5000)
    args = parser.parse_args()
    if not 1 <= args.count <= 1000 or not 100 <= args.timeout_ms <= 60000:
        parser.error("count must be 1..1000, timeout-ms must be 100..60000")
    controller = Controller(args.serial, args.avd)
    rows = []
    for i in range(args.count):
        row = sample(controller, args.timeout_ms)
        rows.append(row)
        print(json.dumps(dict(row, attempt=i + 1)), flush=True)
        if row["status"] == "timeout":
            break  # A late colour change could corrupt the next measurement.
        time.sleep(.5)
    print(json.dumps(summary(rows, args.count)), flush=True)
    return 0 if rows[-1]["status"] == "observed" else 1


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (ValueError, OSError, subprocess.SubprocessError) as err:
        sys.exit(f"Tap measurement aborted: {err}")
