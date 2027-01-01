import io
import json
import queue
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

import driver


class DriverTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.args = SimpleNamespace(serial="emulator-5554", avd="AScrcpyLab",
                                    out=Path(tmp.name), quality="clear", apk=None,
                                    host="10.0.2.2", port=15555, timeout=1, seconds=1)

    def test_real_phone_refused_before_adb(self):
        self.args.serial = "10.0.2.2:5555"
        with patch.object(driver, "adb") as cmd, self.assertRaises(RuntimeError):
            driver.prepare(self.args)
        cmd.assert_not_called()

    def test_wrong_avd_refused_before_launch(self):
        with patch.object(driver, "adb", return_value="Other\nOK") as cmd, self.assertRaises(RuntimeError):
            driver.prepare(self.args)
        cmd.assert_called_once_with(self.args, "emu", "avd", "name")

    @patch("driver.time.sleep")
    def test_prepare_and_check_target(self, _):
        # Mock UIAutomator XML with a merged switch and nested RadioButton label.
        xml = """<?xml version="1.0"?><hierarchy>
          <node package="ernest.ascrcpy" bounds="[0,0][720,1600]">
            <node package="ernest.ascrcpy" checkable="true" checked="true">
              <node package="ernest.ascrcpy" text="清晰" />
            </node>
            <node package="ernest.ascrcpy" checkable="true" checked="true"
                  text="UDP 视频网关（实验）&#10;提示" />
            <node package="ernest.ascrcpy" class="android.widget.EditText" text="10.0.2.2"
                  enabled="true" bounds="[10,100][100,200]" />
            <node package="ernest.ascrcpy" class="android.widget.EditText" text="15555"
                  enabled="true" bounds="[10,250][100,350]" />
            <node package="ernest.ascrcpy" text="连接" bounds="[10,360][100,430]" />
          </node></hierarchy>UI hierarchy dumped to: /dev/tty"""
        def fake(args, *cmd, **options):
            if cmd[0] == "emu":
                return "AScrcpyLab\nOK"
            if "uiautomator" in cmd:
                return xml
            if cmd[:2] == ("shell", "getprop"):
                return "1"
            if cmd[:2] == ("shell", "am"):
                return ""
            self.fail("unexpected adb operation")
        with patch.object(driver, "adb", side_effect=fake):
            self.assertEqual(driver.prepare(self.args).get("text"), "连接")
            self.args.host = "10.0.2.3"
            with patch.object(driver, "set_field"), self.assertRaisesRegex(RuntimeError, "refused"):
                driver.prepare(self.args)

    def test_collector_filters_and_marks_timeout(self):
        row = dict(event="videoStats", side="phone", kind="second", tsMs=12, sessionNo=2,
                   submittedBuffers=1, live=True, token="not-a-real-token", receivedPackets=5)
        lines = queue.Queue()
        for line in ("unstructured", json.dumps(dict(row, tsMs=8)), json.dumps(dict(row, side="gateway")),
                     json.dumps(row), "video failed: UDP keyframe recovery timeout; closing channels"):
            lines.put(line)
        sink = io.StringIO()
        result = driver.collect(self.args, lines, sink, 10)
        self.assertEqual(result["samples"], 1)
        self.assertEqual(result["status"], "keyframe_timeout")
        self.assertNotIn("token", sink.getvalue())
        self.assertEqual(json.loads((self.args.out / "ready.json").read_text())["sessionNo"], 2)

    def test_no_sample_never_ready(self):
        lines = queue.Queue()
        lines.put(None)
        result = driver.collect(self.args, lines, io.StringIO(), 10)
        self.assertEqual(result["status"], "logcat_closed")
        self.assertFalse((self.args.out / "ready.json").exists())

    def test_complete_window(self):
        row = dict(event="videoStats", side="phone", kind="second", tsMs=12, sessionNo=2,
                   submittedBuffers=1, live=True)
        lines = queue.Queue()
        lines.put(json.dumps(row))
        with patch("driver.time.monotonic", side_effect=[0, 0, 0, 0.25, 1.3, 1.3]):
            result = driver.collect(self.args, lines, io.StringIO(), 10)
        self.assertEqual(result["status"], "captured")
        self.assertEqual(result["firstSubmitSampleAfterMs"], 250)


if __name__ == "__main__":
    unittest.main()
