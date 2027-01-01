#!/usr/bin/env python3
"""Drive the real AScrcpy UI on the dedicated AScrcpyLab AVD only."""
import argparse
import ipaddress
import json
import queue
import re
import subprocess
import sys
import threading
import time
import xml.etree.ElementTree as ET
from pathlib import Path

PACKAGE = "ernest.ascrcpy"
AVD = "AScrcpyLab"
QUALITIES = {"auto": ("Auto", "智能自动"),
             "clear": ("Clear", "清晰"), "smooth": ("Smooth", "流畅"),
             "data_saver": ("Data saver", "省流"), "original": ("Original", "原画"),
             "text_clear": ("Text clear", "文字清晰")}
UDP = ("UDP video gateway (experimental)", "UDP 视频网关（实验）")
CONNECT = ("Connect", "连接")
FIELDS = set("""
tsMs sessionNo elapsedMs live submittedBuffers submittedBuffersPerSec maxSubmitGapMs
lossBps resets resetsTotal receivedPackets assembledFrames invalidPackets maxReceiveBlockMs
maxNextLoopGapMs lastPacketAgeMs lastFrameAgeMs recoveryAgeMs reassemblerSynced
reassemblyTimeouts syncLosses fecRecoveredBlocks nacksSent
""".split())


def adb(args, *parts, timeout=15):
    result = subprocess.run(["adb", "-s", args.serial, *map(str, parts)],
                            stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                            timeout=timeout, check=False)
    if result.returncode:
        raise RuntimeError(f"adb {parts[0]} failed ({result.returncode})")
    return result.stdout.decode("utf-8", "replace").strip()


def guard(args):
    if not re.fullmatch(r"emulator-[0-9]+", args.serial) or args.avd != AVD:
        raise RuntimeError(f"only a dedicated {AVD} emulator is allowed")
    if adb(args, "emu", "avd", "name").splitlines()[:1] != [AVD]:
        raise RuntimeError("wrong AVD")
    if adb(args, "shell", "getprop", "sys.boot_completed") != "1":
        raise RuntimeError("emulator not ready")


def bounds(node):
    return tuple(map(int, re.findall(r"-?\d+", node.attrib["bounds"])))


def ui(args):
    for _ in range(3):
        raw = adb(args, "shell", "-tt", "-n", "uiautomator", "dump", "/dev/tty")
        if "<hierarchy" in raw and "</hierarchy>" in raw:
            tree = ET.fromstring(raw[raw.index("<hierarchy"):raw.index("</hierarchy>") + 12])
            nodes = [n for n in tree.iter("node") if n.get("package") == PACKAGE]
            if nodes:
                return nodes
        time.sleep(0.4)
    raise RuntimeError("AScrcpy UI unavailable, check foreground, unlock and notification prompt")


def label(nodes, labels):
    return next((n for n in nodes if any(
        text in labels for text in (n.get("text", "").splitlines() + n.get("content-desc", "").splitlines())
    )), None)


def control(nodes, labels):
    title = label(nodes, labels)
    if title is None:
        return None
    return next((n for n in nodes if (n.get("checkable") == "true"
                 or n.get("class") == "android.widget.RadioButton")
                 and title in n.iter()), None)


def selected(node):
    return node is not None and (node.get("checked") == "true" or node.get("selected") == "true")


def select(args, labels, description):
    nodes = seek(args, lambda ns: control(ns, labels) is not None, description)
    target = control(nodes, labels)
    if not selected(target):
        tap(args, target)
        target = control(ui(args), labels)
    if not selected(target):
        raise RuntimeError(f"failed to verify {description}")


def edits(nodes):
    return sorted([n for n in nodes if n.get("class") == "android.widget.EditText"
                   and n.get("enabled") == "true" and bounds(n)[3] - bounds(n)[1] > 35],
                  key=lambda n: bounds(n)[1])


def seek(args, condition, description, direction=1):
    for _ in range(9):
        nodes = ui(args)
        if condition(nodes):
            return nodes
        x, y, w, h = bounds(nodes[0])
        a, b = y + (h-y)*7//10, y + (h-y)*3//10
        if direction == -1:
            a, b = b, a
        adb(args, "shell", "input", "swipe", (x+w)//2, a, (x+w)//2, b, 400)
        time.sleep(0.35)
    raise RuntimeError(f"cannot locate {description} in AScrcpy (English or Chinese TCP ADB UI required)")


def tap(args, node):
    x, y, w, h = bounds(node)
    if min(w-x, h-y) < 6:
        raise RuntimeError("clipped UI element")
    adb(args, "shell", "input", "tap", (x+w)//2, (y+h)//2)
    time.sleep(0.3)


def set_field(args, index, value):
    nodes = seek(args, lambda ns: len(edits(ns)) == 2, "host and port")
    node = edits(nodes)[index]
    if node.get("text") == value:
        return
    tap(args, node)
    adb(args, "shell", "input", "keyevent", "KEYCODE_MOVE_END", *(["KEYCODE_DEL"] * 20))
    adb(args, "shell", "input", "text", value)
    time.sleep(0.35)
    if "mInputShown=true" in adb(args, "shell", "dumpsys", "input_method", "|", "grep", "mInputShown", "||", "true"):
        adb(args, "shell", "input", "keyevent", "BACK")


def prepare(args):
    guard(args)
    if args.apk:
        if "Success" not in adb(args, "install", "-r", "-g", args.apk.resolve(), timeout=120):
            raise RuntimeError("APK install failed")
    adb(args, "shell", "am", "start", "-S", "-W", "-n", PACKAGE + "/.MainActivity")
    time.sleep(1)
    select(args, QUALITIES[args.quality], "quality")
    select(args, UDP, "UDP gateway switch")
    seek(args, lambda ns: len(edits(ns)) == 2, "host and port", direction=-1)
    set_field(args, 0, args.host)
    set_field(args, 1, str(args.port))
    nodes = seek(args, lambda ns: len(edits(ns)) == 2 and label(ns, CONNECT) is not None,
                 "TCP ADB connection form")
    if [n.get("text") for n in edits(nodes)] != [args.host, str(args.port)]:
        raise RuntimeError("host or port verification failed, refused to connect")
    return label(nodes, CONNECT)


def sample(line, start_ms):
    try:
        row = json.loads(line)
    except ValueError:
        return None
    if not isinstance(row, dict) or (row.get("event"), row.get("side"), row.get("kind")) != (
            "videoStats", "phone", "second"):
        return None
    if not all(isinstance(row.get(k), int) for k in ("tsMs", "sessionNo", "submittedBuffers")):
        return None
    if row["tsMs"] < start_ms:
        return None
    return {"event": "videoStats", "side": "phone", "kind": "second",
            **{k: v for k, v in row.items() if k in FIELDS and (v is None or isinstance(v, int))}}


def write(path, data):
    with path.open("x", encoding="utf-8") as f:
        print(json.dumps(data, separators=(",", ":")), file=f)


def capture(args, button):
    pid = adb(args, "shell", "pidof", PACKAGE)
    if not pid.isdigit():
        raise RuntimeError("expected one AScrcpy app process")
    since = int(adb(args, "shell", "date", "+%s")) * 1000
    lines = queue.Queue()
    proc = subprocess.Popen(["adb", "-s", args.serial, "logcat", "--pid=" + pid, "-T", "1",
                             "-v", "raw", "-s", "UdpGateway:I"], stdout=subprocess.PIPE,
                            stderr=subprocess.DEVNULL, text=True, errors="replace")

    raw_log = (args.out / "logcat.log").open("x", encoding="utf-8")

    def reader():
        with raw_log:
            for line in proc.stdout:
                text = line.strip()
                if text:
                    raw_log.write(text + "\n")
                    raw_log.flush()
                lines.put(text)
        lines.put(None)

    thread = threading.Thread(target=reader, daemon=True)
    thread.start()
    try:
        tap(args, button)
        with (args.out / "phone.jsonl").open("x", encoding="utf-8") as sink:
            return collect(args, lines, sink, since)
    finally:
        proc.terminate()
        try:
            proc.wait(timeout=3)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.wait()
        thread.join(timeout=2)
        proc.stdout.close()


def collect(args, lines, sink, since):
    start = time.monotonic()
    deadline = start + args.timeout
    ready = None
    last = start
    rows = 0
    session = None
    status = "startup_timeout"
    while time.monotonic() < deadline:
        try:
            line = lines.get(timeout=max(0, deadline-time.monotonic()))
        except queue.Empty:
            break
        if line is None:
            status = "logcat_closed"
            break
        if line.startswith(("video failed:", "Startup failed:", "server shell failed:", "server shell EOF")):
            status = "keyframe_timeout" if "UDP keyframe recovery timeout" in line else "video_failed"
            break
        row = sample(line, since)
        if row is None:
            continue
        if session is not None and session != row["sessionNo"]:
            status = "session_changed"
            break
        session = row["sessionNo"]
        last = time.monotonic()
        rows += 1
        print(json.dumps(row, separators=(",", ":")), file=sink, flush=True)
        if ready is None and row.get("live") and row["submittedBuffers"] > 0:
            ready = last
            deadline = ready + args.seconds
            status = "captured"
            write(args.out / "ready.json", {"tsMs": row["tsMs"], "sessionNo": session})
    if status == "captured" and time.monotonic()-last > 3:
        status = "telemetry_stalled"
    return {"status": status, "samples": rows, "sessionNo": session, "requestedQuality": args.quality,
            "firstSubmitSampleAfterMs": round((ready-start)*1000) if ready is not None else None}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--avd", choices=[AVD], default=AVD)
    parser.add_argument("--apk", type=Path, help="install this project's debug APK on the lab emulator")
    parser.add_argument("--host", type=lambda s: str(ipaddress.IPv4Address(s)), default="10.0.2.2")
    parser.add_argument("--port", type=int, default=15555)
    parser.add_argument("--quality", choices=QUALITIES, default="clear")
    parser.add_argument("--seconds", type=int, default=30)
    parser.add_argument("--timeout", type=int, default=60, help="wait for first rendered buffer (seconds)")
    parser.add_argument("--out", required=True, type=Path)
    parser.add_argument("--prepare-only", action="store_true", help="verify UI without starting a session")
    args = parser.parse_args()
    if not 0 < args.port < 65536 or min(args.seconds, args.timeout) <= 0:
        parser.error("invalid port or duration")
    if args.apk and not args.apk.is_file():
        parser.error("APK not found")
    if args.out.exists():
        parser.error("--out must name a new directory")
    args.out.mkdir(parents=True, exist_ok=False)
    try:
        button = prepare(args)
        result = {"status": "prepared"} if args.prepare_only else capture(args, button)
    except (RuntimeError, subprocess.TimeoutExpired, OSError, ValueError, ET.ParseError) as e:
        print(str(e) if isinstance(e, RuntimeError) else type(e).__name__, file=sys.stderr)
        result = {"status": "driver_error"}
    write(args.out / "summary.json", result)
    print(json.dumps(result))
    return 0 if result["status"] in ("prepared", "captured") else 1


if __name__ == "__main__":
    sys.exit(main())
