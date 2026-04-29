from pathlib import Path
import unittest


ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / "standalone" / "HypiumStandalone.java"


def _mirror_window_source() -> str:
    source = SOURCE.read_text(encoding="utf-8")
    start = source.index("private static final class MirrorWindow")
    end = source.index("private static final class Options")
    return source[start:end]


class StandaloneJavaTests(unittest.TestCase):
    def test_mouse_input_does_not_fallback_to_hdc_uiinput(self):
        mirror_window = _mirror_window_source()

        self.assertNotIn('"click"', mirror_window)
        self.assertNotIn('"swipe"', mirror_window)

    def test_capture_disables_input_while_stream_is_reconnecting(self):
        source = SOURCE.read_text(encoding="utf-8")

        self.assertIn("window.setInputEnabled(false);", source)
        self.assertIn("window.setInputEnabled(true);", source)

    def test_auto_reconnect_does_not_cleanup_uitest_between_attempts(self):
        source = SOURCE.read_text(encoding="utf-8")
        start = source.index("private static void startCapture")
        end = source.index("private static void report")
        start_capture = source[start:end]

        self.assertEqual(2, start_capture.count("cleanupUitestState(options.hdcPath);"))
        self.assertIn("device.stopCaptureScreen(false);", start_capture)

    def test_startup_pushes_unix_scrcpy_server_before_capture(self):
        source = SOURCE.read_text(encoding="utf-8")
        start = source.index("private static void startCapture")
        end = source.index("private static void report")
        start_capture = source[start:end]

        self.assertIn("ensureScrcpyServer(options);", start_capture)
        self.assertIn("libscrcpy/libscrcpy_server_unix_6.5-20260313.z.so", source)
        self.assertIn("/data/local/tmp/libscreen_casting.z.so", source)


if __name__ == "__main__":
    unittest.main()
