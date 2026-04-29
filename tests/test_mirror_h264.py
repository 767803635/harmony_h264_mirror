import socket
import threading
import unittest
from pathlib import Path
from unittest import mock

from mirror_h264 import (
    EmptyStreamError,
    ToolNotFoundError,
    build_parser,
    find_fport_lines,
    find_hypium_process_lines,
    find_hypium_process_pids,
    find_uitest_daemon_process_pids,
    parse_fport_task,
    require_non_empty_stream,
    resolve_ffmpeg_tool,
    resolve_tool,
    stream_socket_to_sink,
)


class FakeSink:
    def __init__(self):
        self.data = bytearray()

    def write(self, chunk):
        self.data.extend(chunk)

    def flush(self):
        pass


class MirrorH264Tests(unittest.TestCase):
    def test_resolve_tool_prefers_project_executable(self):
        root = Path("tests/fixtures/with_tool")
        local_hdc = root / "hdc.exe"

        resolved = resolve_tool("hdc", root)

        self.assertEqual(str(local_hdc), resolved)

    def test_resolve_tool_falls_back_to_path(self):
        with mock.patch("shutil.which", return_value="C:/tools/hdc.exe"):
            resolved = resolve_tool("hdc", Path("tests/fixtures/empty"))

        self.assertEqual("C:/tools/hdc.exe", resolved)

    def test_resolve_tool_raises_clear_error_when_missing(self):
        with mock.patch("shutil.which", return_value=None):
            with self.assertRaisesRegex(ToolNotFoundError, "Cannot find hdc"):
                resolve_tool("hdc", Path("tests/fixtures/empty"))

    def test_resolve_ffmpeg_tool_uses_ffplay_sibling_when_ffmpeg_not_on_path(self):
        root = Path("tests/fixtures/with_ffplay_sibling")

        resolved = resolve_ffmpeg_tool(root)

        self.assertEqual(str(root / "ffmpeg.exe"), resolved)

    def test_stream_socket_to_sink_writes_received_bytes(self):
        server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        server.bind(("127.0.0.1", 0))
        server.listen(1)
        host, port = server.getsockname()

        def send_bytes():
            conn, _ = server.accept()
            with conn:
                conn.sendall(b"abc")
                conn.sendall(b"123")
            server.close()

        thread = threading.Thread(target=send_bytes)
        thread.start()

        sink = FakeSink()
        byte_count = stream_socket_to_sink(host, port, sink, chunk_size=2, timeout=2.0)
        thread.join(timeout=2.0)

        self.assertEqual(6, byte_count)
        self.assertEqual(b"abc123", bytes(sink.data))

    def test_require_non_empty_stream_rejects_zero_bytes(self):
        with self.assertRaisesRegex(EmptyStreamError, "0 bytes"):
            require_non_empty_stream(0)

    def test_require_non_empty_stream_accepts_data(self):
        require_non_empty_stream(1)

    def test_parser_accepts_hypium_mode_and_ui_input_options(self):
        parser = build_parser()

        args = parser.parse_args(
            [
                "--mode",
                "hypium",
                "--port",
                "27184",
                "--tap",
                "100",
                "200",
                "--swipe",
                "10",
                "20",
                "300",
                "400",
            ]
        )

        self.assertEqual("hypium", args.mode)
        self.assertEqual(27184, args.port)
        self.assertEqual([100, 200], args.tap)
        self.assertEqual([10, 20, 300, 400], args.swipe)

    def test_parser_accepts_hypium_ui_mode_and_device_size(self):
        parser = build_parser()

        args = parser.parse_args(
            [
                "--mode",
                "hypium-ui",
                "--hypium-scale",
                "2",
                "--ui-device-size",
                "1080",
                "2400",
            ]
        )

        self.assertEqual("hypium-ui", args.mode)
        self.assertEqual(2, args.hypium_scale)
        self.assertEqual([1080, 2400], args.ui_device_size)

    def test_find_hypium_process_lines_excludes_grep_process(self):
        output = "\n".join(
            [
                "shell 7427 1 0 ? uitest start-daemon singleness --extension-name libscreen_casting.z.so",
                "shell 20949 1 0 ? sh -c ps -ef | grep -E 'uitest|screen_casting|scrcpy'",
                "shell 45459 1 0 ? uitest start-daemon singleness",
            ]
        )

        self.assertEqual(
            [
                "shell 7427 1 0 ? uitest start-daemon singleness --extension-name libscreen_casting.z.so"
            ],
            find_hypium_process_lines(output),
        )

    def test_find_hypium_process_pids_returns_second_ps_column(self):
        output = "\n".join(
            [
                "shell 7427 1 0 ? uitest start-daemon singleness --extension-name libscreen_casting.z.so",
                "shell 18210 1 0 ? uitest start-daemon singleness --extension-name libscreen_casting.z.so",
            ]
        )

        self.assertEqual(["7427", "18210"], find_hypium_process_pids(output))

    def test_find_uitest_daemon_process_pids_includes_plain_and_extension_daemons(self):
        output = "\n".join(
            [
                "shell 7427 1 0 ? uitest start-daemon singleness --extension-name libscreen_casting.z.so",
                "shell 37990 1 0 ? uitest start-daemon singleness",
                "shell 20949 1 0 ? sh -c ps -ef | grep -E 'uitest|screen_casting|scrcpy'",
            ]
        )

        self.assertEqual(["7427", "37990"], find_uitest_daemon_process_pids(output))

    def test_find_fport_lines_matches_requested_endpoint(self):
        output = "\n".join(
            [
                "3UJ tcp:27184 localabstract:scrcpy_grpc_socket [Forward]",
                "3UJ tcp:56934 localabstract:uitest_socket [Forward]",
            ]
        )

        self.assertEqual(
            ["3UJ tcp:27184 localabstract:scrcpy_grpc_socket [Forward]"],
            find_fport_lines(output, "localabstract:scrcpy_grpc_socket"),
        )

    def test_parse_fport_task_returns_local_and_remote_nodes(self):
        self.assertEqual(
            ("tcp:27184", "localabstract:scrcpy_grpc_socket"),
            parse_fport_task("3UJ tcp:27184 localabstract:scrcpy_grpc_socket [Forward]"),
        )


if __name__ == "__main__":
    unittest.main()
