import argparse
import shutil
import socket
import subprocess
import sys
import threading
import time
from pathlib import Path

import grpc

from hypium_scrcpy import (
    DEFAULT_HYPIUM_EXTENSION,
    DEFAULT_HYPIUM_REMOTE_EXTENSION,
    SCRCPY_SOCKET,
    build_hypium_start_command,
    build_ui_click_command,
    build_ui_swipe_command,
    iter_scrcpy_h264,
)
from hypium_ui import UiInputSender, run_tk_hypium_ui


PROJECT_ROOT = Path(__file__).resolve().parent
DEFAULT_PORT = 27183
DEFAULT_HYPIUM_PORT = 27184
DEFAULT_DEVICE_SOCKET = "localabstract:mirror"
DEFAULT_REMOTE_AGENT = "/data/local/tmp/mirror_service"


class ToolNotFoundError(RuntimeError):
    pass


class EmptyStreamError(RuntimeError):
    pass


def resolve_tool(name: str, project_root: Path = PROJECT_ROOT) -> str:
    candidates = [project_root / f"{name}.exe", project_root / name]
    for candidate in candidates:
        if candidate.is_file():
            return str(candidate)

    for child in project_root.iterdir():
        if child.is_file() and child.name.lower() in {f"{name}.exe", name}:
            return str(child)

    path = shutil.which(name)
    if path:
        return path

    raise ToolNotFoundError(
        f"Cannot find {name}. Put {name}.exe in project root or add it to PATH."
    )


def require_tool(name: str) -> str:
    try:
        return resolve_tool(name)
    except ToolNotFoundError as exc:
        print(f"[ERROR] {exc}")
        sys.exit(1)


def resolve_ffmpeg_tool(project_root: Path = PROJECT_ROOT) -> str:
    try:
        return resolve_tool("ffmpeg", project_root)
    except ToolNotFoundError as ffmpeg_error:
        ffplay = resolve_tool("ffplay", project_root)
        ffplay_path = Path(ffplay)
        candidates = [ffplay_path.with_name("ffmpeg.exe"), ffplay_path.with_name("ffmpeg")]
        for candidate in candidates:
            if candidate.is_file():
                return str(candidate)
        raise ffmpeg_error


def require_ffmpeg_tool() -> str:
    try:
        return resolve_ffmpeg_tool()
    except ToolNotFoundError as exc:
        print(f"[ERROR] {exc}")
        print("[ERROR] hypium-ui needs ffmpeg.exe. Put it next to ffplay.exe or add it to PATH.")
        sys.exit(1)


def run_cmd(args: list[str]) -> subprocess.CompletedProcess:
    return subprocess.run(
        args,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        errors="ignore",
    )


def check_hdc_target(hdc: str) -> list[str]:
    result = run_cmd([hdc, "list", "targets"])
    print(result.stdout.strip())
    targets = [
        line.strip()
        for line in result.stdout.splitlines()
        if line.strip() and "Empty" not in line
    ]
    if not targets:
        print("[ERROR] No HDC device found. Enable USB/HDC debugging and authorize the PC.")
        sys.exit(1)
    return targets


def find_hypium_process_lines(ps_output: str) -> list[str]:
    return [
        line.strip()
        for line in ps_output.splitlines()
        if "uitest start-daemon" in line
        and DEFAULT_HYPIUM_EXTENSION in line
        and "grep" not in line
    ]


def find_hypium_process_pids(ps_output: str) -> list[str]:
    pids = []
    for line in find_hypium_process_lines(ps_output):
        parts = line.split()
        if len(parts) >= 2:
            pids.append(parts[1])
    return pids


def find_uitest_daemon_process_pids(ps_output: str) -> list[str]:
    pids = []
    for line in ps_output.splitlines():
        line = line.strip()
        if "uitest start-daemon singleness" not in line or "grep" in line:
            continue
        parts = line.split()
        if len(parts) >= 2:
            pids.append(parts[1])
    return pids


def find_fport_lines(fport_output: str, endpoint: str) -> list[str]:
    return [
        line.strip()
        for line in fport_output.splitlines()
        if endpoint in line and "[Forward]" in line
    ]


def parse_fport_task(line: str) -> tuple[str, str]:
    parts = line.split()
    if len(parts) < 3:
        raise ValueError(f"Cannot parse fport line: {line}")
    return parts[1], parts[2]


def cleanup_hypium_processes(hdc: str) -> None:
    ps_result = run_cmd([hdc, "shell", "ps -ef | grep -E 'uitest|screen_casting|scrcpy'"])
    pids = find_uitest_daemon_process_pids(ps_result.stdout)
    if not pids:
        return

    print(f"[CLEANUP] Killing stale uitest daemon processes: {' '.join(pids)}")
    result = run_cmd([hdc, "shell", "kill", "-9", *pids])
    if result.returncode != 0:
        print(result.stdout.strip())


def cleanup_scrcpy_forwards(hdc: str) -> None:
    fport_result = run_cmd([hdc, "fport", "ls"])
    forward_lines = find_fport_lines(fport_result.stdout, SCRCPY_SOCKET)
    for line in forward_lines:
        local_node, remote_node = parse_fport_task(line)
        print(f"[CLEANUP] Removing stale forward: {local_node} -> {remote_node}")
        result = run_cmd([hdc, "fport", "rm", local_node, remote_node])
        if result.returncode != 0:
            print(result.stdout.strip())


def cleanup_hypium_state(hdc: str) -> None:
    cleanup_hypium_processes(hdc)
    cleanup_scrcpy_forwards(hdc)


def warn_hypium_state(hdc: str) -> None:
    ps_result = run_cmd([hdc, "shell", "ps -ef | grep -E 'uitest|screen_casting|scrcpy'"])
    process_lines = find_hypium_process_lines(ps_result.stdout)
    if len(process_lines) > 1:
        print(f"[WARN] Found {len(process_lines)} Hypium screen extension processes on device.")
        print("[WARN] Multiple stale extensions can make scrcpy_grpc_socket accept gRPC but return no video.")
        for line in process_lines:
            print(f"[device-process] {line}")

    fport_result = run_cmd([hdc, "fport", "ls"])
    forward_lines = find_fport_lines(fport_result.stdout, SCRCPY_SOCKET)
    if len(forward_lines) > 1:
        print(f"[WARN] Found {len(forward_lines)} forwards to {SCRCPY_SOCKET}.")
        for line in forward_lines:
            print(f"[fport] {line}")


def start_ffplay(ffplay: str) -> subprocess.Popen:
    ffplay_args = [
        ffplay,
        "-fflags",
        "nobuffer",
        "-flags",
        "low_delay",
        "-framedrop",
        "-probesize",
        "32",
        "-analyzeduration",
        "0",
        "-f",
        "h264",
        "-",
    ]
    return subprocess.Popen(
        ffplay_args,
        stdin=subprocess.PIPE,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
        bufsize=0,
    )


def stream_socket_to_sink(
    host: str,
    port: int,
    sink,
    chunk_size: int = 4096,
    timeout: float = 5.0,
) -> int:
    byte_count = 0
    with socket.create_connection((host, port), timeout=timeout) as client:
        while True:
            chunk = client.recv(chunk_size)
            if not chunk:
                return byte_count
            sink.write(chunk)
            flush = getattr(sink, "flush", None)
            if flush:
                flush()
            byte_count += len(chunk)


def require_non_empty_stream(byte_count: int) -> None:
    if byte_count == 0:
        raise EmptyStreamError(
            "Socket stream ended after 0 bytes. The HDC forward exists, "
            "but the device-side mirror service did not send H.264 data."
        )


def deploy_agent(hdc: str, agent: Path, remote_agent: str) -> None:
    if not agent.is_file():
        print(f"[ERROR] Agent file not found: {agent}")
        sys.exit(1)

    print(f"[2/5] Sending agent to device: {remote_agent}")
    send_result = run_cmd([hdc, "file", "send", str(agent), remote_agent])
    if send_result.returncode != 0:
        print(send_result.stdout.strip())
        print("[ERROR] Failed to send device agent.")
        sys.exit(1)

    chmod_result = run_cmd([hdc, "shell", "chmod", "+x", remote_agent])
    if chmod_result.returncode != 0:
        print(chmod_result.stdout.strip())
        print("[ERROR] Failed to chmod device agent.")
        sys.exit(1)

    print("[3/5] Starting device agent...")
    subprocess.Popen(
        [hdc, "shell", f"{remote_agent} >/dev/null 2>&1 &"],
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )
    time.sleep(0.5)


def setup_forward(hdc: str, port: int, device_socket: str, step_label: str = "4/5") -> None:
    print(f"[{step_label}] Forwarding tcp:{port} -> {device_socket}")
    result = run_cmd([hdc, "fport", f"tcp:{port}", device_socket])
    if result.returncode != 0:
        print(result.stdout.strip())
        print("[ERROR] Failed to create HDC forward.")
        sys.exit(1)


def send_ui_inputs(hdc: str, args: argparse.Namespace) -> None:
    if args.tap:
        result = run_cmd(build_ui_click_command(hdc, args.tap[0], args.tap[1]))
        if result.returncode != 0:
            print(result.stdout.strip())
            print("[ERROR] Failed to inject tap.")
            sys.exit(1)

    if args.swipe:
        result = run_cmd(
            build_ui_swipe_command(
                hdc,
                args.swipe[0],
                args.swipe[1],
                args.swipe[2],
                args.swipe[3],
                velocity=args.swipe_velocity,
            )
        )
        if result.returncode != 0:
            print(result.stdout.strip())
            print("[ERROR] Failed to inject swipe.")
            sys.exit(1)


def deploy_hypium_extension(hdc: str, extension: Path, remote_extension: str) -> None:
    if not extension.is_file():
        print(f"[ERROR] Hypium extension file not found: {extension}")
        sys.exit(1)

    print(f"[2/6] Sending Hypium screen extension: {remote_extension}")
    result = run_cmd([hdc, "file", "send", str(extension), remote_extension])
    if result.returncode != 0:
        print(result.stdout.strip())
        print("[ERROR] Failed to send Hypium extension.")
        sys.exit(1)


def start_hypium_extension(hdc: str, args: argparse.Namespace) -> None:
    command = build_hypium_start_command(
        extension_name=args.hypium_extension_name,
        scale=args.hypium_scale,
        frame_rate=args.hypium_frame_rate,
        bit_rate=args.hypium_bit_rate,
        port=args.hypium_device_port,
        iframe_interval=args.hypium_iframe_interval,
    )
    print("[3/6] Starting Hypium screen extension...")
    result = run_cmd([hdc, "shell", command])
    if result.returncode != 0:
        print(result.stdout.strip())
        print("[ERROR] Failed to start Hypium screen extension.")
        sys.exit(1)
    time.sleep(0.8)


def stream_hypium_to_sink(port: int, sink) -> int:
    byte_count = 0
    for chunk in iter_scrcpy_h264("127.0.0.1", port):
        sink.write(chunk)
        flush = getattr(sink, "flush", None)
        if flush:
            flush()
        byte_count += len(chunk)
    return byte_count


def run_hypium_mode(args: argparse.Namespace) -> None:
    hdc = require_tool("hdc")
    ffplay = require_tool("ffplay")

    print("[1/6] Checking HDC target...")
    check_hdc_target(hdc)
    cleanup_hypium_state(hdc)
    warn_hypium_state(hdc)

    send_ui_inputs(hdc, args)
    if args.tap or args.swipe:
        if not args.hypium_stream_after_input:
            return

    if args.hypium_extension:
        deploy_hypium_extension(hdc, Path(args.hypium_extension), args.hypium_remote_extension)
    else:
        print("[2/6] No extension specified. Expecting /data/local/tmp/libscreen_casting.z.so exists.")

    start_hypium_extension(hdc, args)

    setup_forward(hdc, args.port, SCRCPY_SOCKET, step_label="4/6")

    print("[5/6] Starting ffplay...")
    ffplay_proc = start_ffplay(ffplay)
    if ffplay_proc.stdin is None:
        print("[ERROR] ffplay stdin is unavailable.")
        sys.exit(1)

    print("[6/6] Reading Hypium gRPC H.264 stream...")
    try:
        byte_count = stream_hypium_to_sink(args.port, ffplay_proc.stdin)
        require_non_empty_stream(byte_count)
        print(f"[INFO] Hypium stream ended after {byte_count} bytes.")
    except grpc.RpcError as exc:
        print(f"[ERROR] Hypium gRPC stream failed: {exc}")
        print("Check that uitest loaded libscreen_casting.z.so and fport points to scrcpy_grpc_socket.")
        sys.exit(1)
    except BrokenPipeError:
        print("[INFO] ffplay closed.")
    except KeyboardInterrupt:
        print("\n[INFO] Stopped by user.")
    finally:
        if ffplay_proc.stdin:
            ffplay_proc.stdin.close()
        ffplay_proc.terminate()
        cleanup_hypium_state(hdc)


def run_hypium_ui_mode(args: argparse.Namespace) -> None:
    hdc = require_tool("hdc")
    ffmpeg = require_ffmpeg_tool()

    print("[1/6] Checking HDC target...")
    check_hdc_target(hdc)
    cleanup_hypium_state(hdc)
    warn_hypium_state(hdc)

    if args.hypium_extension:
        deploy_hypium_extension(hdc, Path(args.hypium_extension), args.hypium_remote_extension)
    else:
        print("[2/6] No extension specified. Expecting /data/local/tmp/libscreen_casting.z.so exists.")

    start_hypium_extension(hdc, args)

    setup_forward(hdc, args.port, SCRCPY_SOCKET, step_label="4/6")

    print("[5/6] Starting interactive Python UI...")
    input_sender = UiInputSender(hdc, run_cmd, swipe_velocity=args.swipe_velocity)
    device_size = tuple(args.ui_device_size) if args.ui_device_size else None

    print("[6/6] Reading Hypium gRPC H.264 stream. Click or drag in the window to control the device.")
    try:
        run_tk_hypium_ui(
            h264_chunks=iter_scrcpy_h264("127.0.0.1", args.port),
            ffmpeg=ffmpeg,
            input_sender=input_sender,
            device_scale=args.hypium_scale,
            device_size=device_size,
            swipe_velocity=args.swipe_velocity,
        )
    finally:
        cleanup_hypium_state(hdc)


def run_socket_mode(args: argparse.Namespace) -> None:
    hdc = require_tool("hdc")
    ffplay = require_tool("ffplay")

    print("[1/5] Checking HDC target...")
    check_hdc_target(hdc)

    if args.agent:
        deploy_agent(hdc, Path(args.agent), args.remote_agent)
    else:
        print("[2/5] No agent specified. Expecting device socket service is already running.")
        print("[3/5] Skipping device agent start.")

    if not args.skip_forward:
        setup_forward(hdc, args.port, args.device_socket)
    else:
        print("[4/5] Skipping HDC forward.")

    print("[5/5] Starting ffplay and reading socket stream...")
    ffplay_proc = start_ffplay(ffplay)
    if ffplay_proc.stdin is None:
        print("[ERROR] ffplay stdin is unavailable.")
        sys.exit(1)

    try:
        byte_count = stream_socket_to_sink("127.0.0.1", args.port, ffplay_proc.stdin)
        require_non_empty_stream(byte_count)
        print(f"[INFO] Socket stream ended after {byte_count} bytes.")
    except ConnectionRefusedError:
        print(f"[ERROR] Cannot connect to 127.0.0.1:{args.port}.")
        print("Start the device agent or pass --agent to deploy it before connecting.")
        sys.exit(1)
    except EmptyStreamError as exc:
        print(f"[ERROR] {exc}")
        print("Check that the device agent is running and listening on localabstract:mirror.")
        print("Diagnostics:")
        print("  hdc shell \"ps -ef | grep -i mirror\"")
        print("  hdc shell \"cat /proc/net/unix | grep mirror\"")
        print("  python mirror_h264.py --mode socket --agent path\\to\\mirror_service")
        sys.exit(1)
    except BrokenPipeError:
        print("[INFO] ffplay closed.")
    except KeyboardInterrupt:
        print("\n[INFO] Stopped by user.")
    finally:
        if ffplay_proc.stdin:
            ffplay_proc.stdin.close()
        ffplay_proc.terminate()


def print_process_stderr(proc: subprocess.Popen) -> None:
    if proc.stderr is None:
        return
    for line in iter(proc.stderr.readline, b""):
        text = line.decode("utf-8", errors="ignore").strip()
        if text:
            print("[device]", text)


def run_screenrecord_mode() -> None:
    hdc = require_tool("hdc")
    ffplay = require_tool("ffplay")

    print("[1/4] Checking HDC target...")
    check_hdc_target(hdc)

    print("[2/4] Checking screenrecord help...")
    help_result = run_cmd([hdc, "shell", "screenrecord", "--help"])
    print(help_result.stdout[:1200])

    print("[3/4] Starting ffplay...")
    ffplay_proc = start_ffplay(ffplay)

    cmd_candidates = [
        [hdc, "shell", "screenrecord", "--output-format=h264", "-"],
        [hdc, "shell", "screenrecord", "--output-format", "h264", "-"],
        [hdc, "shell", "screenrecord", "-"],
    ]

    last_error = None
    for cmd in cmd_candidates:
        print("[4/4] Trying:", " ".join(cmd))
        try:
            src = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, bufsize=0)
            threading.Thread(target=print_process_stderr, args=(src,), daemon=True).start()

            start = time.time()
            bytes_count = 0

            while True:
                if src.stdout is None:
                    break

                chunk = src.stdout.read(4096)
                if not chunk:
                    if time.time() - start < 3:
                        break
                    continue

                bytes_count += len(chunk)
                if ffplay_proc.stdin:
                    try:
                        ffplay_proc.stdin.write(chunk)
                    except BrokenPipeError:
                        print("[INFO] ffplay closed.")
                        return

                if bytes_count > 1024 * 64:
                    print("[OK] H.264 stream is flowing. Close the ffplay window to stop.")
                    src.wait()
                    return

            src.terminate()
            last_error = f"Command produced no valid H.264 stream: {' '.join(cmd)}"
        except KeyboardInterrupt:
            print("\n[INFO] Stopped by user.")
            return
        except Exception as exc:
            last_error = str(exc)

    print("[ERROR] Could not start realtime H.264 stream.")
    if last_error:
        print("[DETAIL]", last_error)
    print("This device likely does not expose screenrecord. Use socket mode with a device agent.")


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Harmony/OpenHarmony H.264 mirror launcher with socket, screenrecord, and Hypium modes."
    )
    parser.add_argument(
        "--mode",
        choices=("socket", "screenrecord", "hypium", "hypium-ui"),
        default="socket",
        help="Use socket service, legacy screenrecord, Hypium ffplay, or Hypium interactive UI mode.",
    )
    parser.add_argument(
        "--port",
        type=int,
        default=None,
        help="Local TCP port. Defaults to 27183 for socket mode, 27184 for hypium mode.",
    )
    parser.add_argument(
        "--device-socket",
        default=DEFAULT_DEVICE_SOCKET,
        help="HDC remote socket endpoint, for example localabstract:mirror.",
    )
    parser.add_argument(
        "--agent",
        help="Optional device agent file to send and start before connecting.",
    )
    parser.add_argument(
        "--remote-agent",
        default=DEFAULT_REMOTE_AGENT,
        help="Remote path used when --agent is provided.",
    )
    parser.add_argument(
        "--skip-forward",
        action="store_true",
        help="Skip hdc fport when the local port is already connected.",
    )
    parser.add_argument(
        "--hypium-extension",
        help="Optional local libscreen_casting.z.so to send before starting Hypium mode.",
    )
    parser.add_argument(
        "--hypium-remote-extension",
        default=DEFAULT_HYPIUM_REMOTE_EXTENSION,
        help="Remote path for the Hypium screen extension.",
    )
    parser.add_argument(
        "--hypium-extension-name",
        default=DEFAULT_HYPIUM_EXTENSION,
        help="Extension name passed to uitest --extension-name.",
    )
    parser.add_argument("--hypium-scale", type=int, default=1, help="Hypium video scale.")
    parser.add_argument("--hypium-frame-rate", type=int, default=120, help="Hypium frame rate.")
    parser.add_argument("--hypium-bit-rate", type=int, default=31_457_280, help="Hypium H.264 bitrate.")
    parser.add_argument("--hypium-device-port", type=int, default=5000, help="Device-side extension port.")
    parser.add_argument("--hypium-iframe-interval", type=int, default=2000, help="Hypium I-frame interval.")
    parser.add_argument(
        "--tap",
        nargs=2,
        type=int,
        metavar=("X", "Y"),
        help="Inject a tap through uitest uiInput before streaming.",
    )
    parser.add_argument(
        "--swipe",
        nargs=4,
        type=int,
        metavar=("FROM_X", "FROM_Y", "TO_X", "TO_Y"),
        help="Inject a swipe through uitest uiInput before streaming.",
    )
    parser.add_argument("--swipe-velocity", type=int, default=600, help="Velocity used by --swipe.")
    parser.add_argument(
        "--hypium-stream-after-input",
        action="store_true",
        help="Continue to start the Hypium video stream after --tap or --swipe.",
    )
    parser.add_argument(
        "--ui-device-size",
        nargs=2,
        type=int,
        metavar=("WIDTH", "HEIGHT"),
        help=(
            "Device coordinate size for hypium-ui. Defaults to decoded video size multiplied "
            "by --hypium-scale."
        ),
    )
    return parser


def main() -> None:
    args = build_parser().parse_args()
    if args.port is None:
        args.port = DEFAULT_HYPIUM_PORT if args.mode in {"hypium", "hypium-ui"} else DEFAULT_PORT

    if args.mode == "socket":
        run_socket_mode(args)
    elif args.mode == "hypium":
        run_hypium_mode(args)
    elif args.mode == "hypium-ui":
        run_hypium_ui_mode(args)
    else:
        run_screenrecord_mode()


if __name__ == "__main__":
    main()
