import io
from pathlib import Path
import unittest
from unittest.mock import patch

from PIL import Image

from measure import Controller, locate, sample, summary


class FakeController:
    def __init__(self, states):
        self.states = iter(states)
        self.ms = 0
        self.taps = []

    def check_focus(self):
        pass

    def screenshot(self):
        self.ms += 15
        return next(self.states)

    def tap(self, x, y):
        self.ms += 10
        self.taps.append((x, y))


class Measurements(unittest.TestCase):
    def test_late_transition(self):
        device = FakeController([(10, 20, "r"), (10, 20, "r"), None, (10, 20, "g")])
        result = sample(device, 200, lambda: device.ms)
        self.assertEqual(device.taps, [(10, 20)])
        self.assertEqual(result["observedMs"], 55)
        self.assertEqual(result["lowerMs"], 10)
        self.assertEqual(result["baselineCaptureMs"], 15)

    def test_timeout_not_in_percentile(self):
        device = FakeController([(10, 20, "r"), (10, 28, "g"), (10, 20, "g")])
        result = sample(device, 35, lambda: device.ms)
        self.assertEqual(result["status"], "timeout")
        self.assertIsNone(summary([result], 2)["p50ObservedMs"])
        stats = summary([result, {"status": "observed", "observedMs": 31}], 2)
        self.assertEqual(stats["p95ObservedMs"], 31)
        self.assertEqual(stats["timeouts"], 1)

    def test_refuse_without_marker(self):
        self.assertIsNone(locate(Image.new("RGB", (1080, 1920), "red")))
        device = FakeController([None])
        with self.assertRaises(ValueError):
            sample(device, 100)
        self.assertEqual(device.taps, [])

    @patch("measure.subprocess.check_output")
    def test_guard(self, cmd):
        with self.assertRaises(ValueError):
            Controller("192.0.2.1:5555", "AScrcpyLab")
        cmd.assert_not_called()
        cmd.return_value = b"Other\nOK\n"
        with self.assertRaises(ValueError):
            Controller("emulator-5554", "AScrcpyLab")
        cmd.return_value = b"AScrcpyLab\r\nOK\r\n"
        device = Controller("emulator-5554", "AScrcpyLab")
        cmd.return_value = b"mCurrentFocus=Window{xxx u0 com.other/.MainActivity}"
        with self.assertRaises(ValueError):
            device.check_focus()
        cmd.return_value = b"mCurrentFocus=Window{xxx u0 ernest.ascrcpy/.MainActivity}"
        device.check_focus()

    def test_page_in_chrome(self):
        try:
            from playwright.sync_api import sync_playwright
        except ImportError:
            self.skipTest("Install Playwright and Chrome to exercise the target")
        with sync_playwright() as playwright:
            browser = playwright.chromium.launch(channel="chrome", headless=True)
            page = browser.new_page()
            for w, h in [(1920, 872), (960, 436), (540, 960)]:
                page.set_viewport_size({"width": w, "height": h})
                page.goto(Path("target.html").resolve().as_uri())
                for expected in ("r", "g", "r"):
                    with Image.open(io.BytesIO(page.screenshot(type="jpeg", quality=65))) as image:
                        result = locate(image)
                    self.assertIsNotNone(result)
                    x, y, state = result
                    self.assertEqual(state, expected)
                    page.mouse.click(x, y)
            browser.close()


if __name__ == "__main__":
    unittest.main()
