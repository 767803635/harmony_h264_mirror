import unittest
import zipfile
from pathlib import Path

from hypium_scrcpy import (
    build_hypium_start_command,
    build_ui_click_command,
    build_ui_swipe_command,
    extract_hypium_extension_from_jar,
    extract_h264_payload,
    get_scrcpy_messages,
)


class HypiumScrcpyTests(unittest.TestCase):
    def test_extract_h264_payload_from_reply_payload_bytes(self):
        messages = get_scrcpy_messages()
        reply = messages.ReplyMessage()
        reply.payload["data"].val_bytes = b"\x00\x00\x00\x01\x67abc"

        self.assertEqual(b"\x00\x00\x00\x01\x67abc", extract_h264_payload(reply))

    def test_build_hypium_start_command_uses_screen_casting_extension(self):
        command = build_hypium_start_command(
            extension_name="libscreen_casting.z.so",
            scale=1,
            frame_rate=120,
            bit_rate=31457280,
            port=5000,
            iframe_interval=2000,
        )

        self.assertEqual(
            "uitest start-daemon singleness --extension-name libscreen_casting.z.so "
            "-scale 1 -frameRate 120 -bitRate 31457280 -p 5000 -iFrameInterval 2000 "
            ">/dev/null 2>&1 &",
            command,
        )

    def test_build_ui_click_command_uses_uitest_ui_input(self):
        self.assertEqual(
            ["hdc", "shell", "uitest", "uiInput", "click", "100", "200"],
            build_ui_click_command("hdc", 100, 200),
        )

    def test_build_ui_swipe_command_uses_uitest_ui_input(self):
        self.assertEqual(
            [
                "hdc",
                "shell",
                "uitest",
                "uiInput",
                "swipe",
                "10",
                "20",
                "300",
                "400",
                "800",
            ],
            build_ui_swipe_command("hdc", 10, 20, 300, 400, velocity=800),
        )

    def test_extract_hypium_extension_from_jar_writes_resource_as_extension_name(self):
        root = Path("tests/fixtures/extract_work")
        root.mkdir(parents=True, exist_ok=True)
        jar = root / "plugin.jar"
        output_dir = root / "out"
        if jar.exists():
            jar.unlink()
        if output_dir.exists():
            for child in output_dir.iterdir():
                child.unlink()

        with zipfile.ZipFile(jar, "w") as archive:
            archive.writestr("libscrcpy/server.z.so", b"so-bytes")

        extracted = extract_hypium_extension_from_jar(
            jar,
            "libscrcpy/server.z.so",
            output_dir,
            extension_name="libscreen_casting.z.so",
        )

        self.assertEqual(output_dir / "libscreen_casting.z.so", extracted)
        self.assertEqual(b"so-bytes", extracted.read_bytes())


if __name__ == "__main__":
    unittest.main()
