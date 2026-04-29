from __future__ import annotations

import base64
import queue
import subprocess
import threading
import time
from dataclasses import dataclass
from typing import BinaryIO, Callable, Iterable


@dataclass(frozen=True)
class PpmFrame:
    width: int
    height: int
    data: bytes


def calculate_device_size(video_width: int, video_height: int, scale: int) -> tuple[int, int]:
    return int(video_width) * int(scale), int(video_height) * int(scale)


def map_video_point_to_device(
    x: int,
    y: int,
    video_width: int,
    video_height: int,
    device_width: int,
    device_height: int,
) -> tuple[int, int]:
    if video_width <= 0 or video_height <= 0:
        raise ValueError("video size must be positive")
    if device_width <= 0 or device_height <= 0:
        raise ValueError("device size must be positive")

    device_x = int(int(x) * device_width / video_width)
    device_y = int(int(y) * device_height / video_height)
    return (
        min(max(device_x, 0), device_width - 1),
        min(max(device_y, 0), device_height - 1),
    )


class MouseGestureHandler:
    def __init__(
        self,
        *,
        send_click: Callable[[int, int], None],
        send_swipe: Callable[[int, int, int, int, int], None],
        video_size_provider: Callable[[], tuple[int, int]],
        device_size_provider: Callable[[], tuple[int, int]],
        swipe_velocity: int = 600,
        swipe_threshold_pixels: int = 8,
    ) -> None:
        self._send_click = send_click
        self._send_swipe = send_swipe
        self._video_size_provider = video_size_provider
        self._device_size_provider = device_size_provider
        self._swipe_velocity = int(swipe_velocity)
        self._swipe_threshold_pixels = int(swipe_threshold_pixels)
        self._press_point: tuple[int, int] | None = None

    def press(self, x: int, y: int) -> None:
        self._press_point = (int(x), int(y))

    def release(self, x: int, y: int) -> None:
        if self._press_point is None:
            return

        start_x, start_y = self._press_point
        self._press_point = None
        end_x = int(x)
        end_y = int(y)

        video_width, video_height = self._video_size_provider()
        device_width, device_height = self._device_size_provider()
        mapped_start = map_video_point_to_device(
            start_x,
            start_y,
            video_width,
            video_height,
            device_width,
            device_height,
        )
        mapped_end = map_video_point_to_device(
            end_x,
            end_y,
            video_width,
            video_height,
            device_width,
            device_height,
        )

        if max(abs(end_x - start_x), abs(end_y - start_y)) < self._swipe_threshold_pixels:
            self._send_click(*mapped_start)
            return

        self._send_swipe(
            mapped_start[0],
            mapped_start[1],
            mapped_end[0],
            mapped_end[1],
            self._swipe_velocity,
        )


def read_ppm_frame(stream: BinaryIO) -> PpmFrame | None:
    magic = _read_ppm_token(stream)
    if magic is None:
        return None
    if magic != b"P6":
        raise ValueError(f"unsupported PPM magic: {magic!r}")

    width_token = _read_ppm_token(stream)
    height_token = _read_ppm_token(stream)
    max_value_token = _read_ppm_token(stream)
    if width_token is None or height_token is None or max_value_token is None:
        return None

    width = int(width_token)
    height = int(height_token)
    max_value = int(max_value_token)
    if width <= 0 or height <= 0 or max_value != 255:
        raise ValueError("unsupported PPM frame")

    pixel_count = width * height * 3
    pixels = stream.read(pixel_count)
    if len(pixels) != pixel_count:
        return None

    header = b"P6\n" + str(width).encode("ascii") + b" " + str(height).encode("ascii") + b"\n255\n"
    return PpmFrame(width=width, height=height, data=header + pixels)


def _read_ppm_token(stream: BinaryIO) -> bytes | None:
    token = bytearray()
    while True:
        char = stream.read(1)
        if not char:
            return bytes(token) if token else None
        if char == b"#":
            stream.readline()
            continue
        if char.isspace():
            if token:
                return bytes(token)
            continue
        token.extend(char)


class UiInputSender:
    def __init__(self, hdc: str, run_command, swipe_velocity: int = 600) -> None:
        self._hdc = hdc
        self._run_command = run_command
        self._swipe_velocity = int(swipe_velocity)

    def click(self, x: int, y: int) -> None:
        from hypium_scrcpy import build_ui_click_command

        result = self._run_command(build_ui_click_command(self._hdc, x, y))
        if result.returncode != 0:
            raise RuntimeError(f"uitest click failed: {result.stdout.strip()}")

    def swipe(self, from_x: int, from_y: int, to_x: int, to_y: int, velocity: int | None = None) -> None:
        from hypium_scrcpy import build_ui_swipe_command

        result = self._run_command(
            build_ui_swipe_command(
                self._hdc,
                from_x,
                from_y,
                to_x,
                to_y,
                velocity=self._swipe_velocity if velocity is None else velocity,
            )
        )
        if result.returncode != 0:
            raise RuntimeError(f"uitest swipe failed: {result.stdout.strip()}")


class FfmpegPpmDecoder:
    def __init__(self, ffmpeg: str) -> None:
        self._proc = subprocess.Popen(
            [
                ffmpeg,
                "-hide_banner",
                "-loglevel",
                "error",
                "-fflags",
                "nobuffer",
                "-flags",
                "low_delay",
                "-f",
                "h264",
                "-i",
                "pipe:0",
                "-an",
                "-f",
                "image2pipe",
                "-vcodec",
                "ppm",
                "pipe:1",
            ],
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            bufsize=0,
        )

    def write_h264(self, chunks: Iterable[bytes]) -> None:
        if self._proc.stdin is None:
            return
        try:
            for chunk in chunks:
                self._proc.stdin.write(chunk)
                self._proc.stdin.flush()
        except (BrokenPipeError, OSError):
            return
        finally:
            try:
                self._proc.stdin.close()
            except OSError:
                pass

    def read_frames(self) -> Iterable[PpmFrame]:
        if self._proc.stdout is None:
            return
        while True:
            frame = read_ppm_frame(self._proc.stdout)
            if frame is None:
                return
            yield frame

    def read_stderr_lines(self) -> Iterable[str]:
        if self._proc.stderr is None:
            return
        for line in iter(self._proc.stderr.readline, b""):
            text = line.decode("utf-8", errors="ignore").strip()
            if text:
                yield text

    def close(self) -> None:
        self._proc.terminate()


def run_tk_hypium_ui(
    *,
    h264_chunks: Iterable[bytes],
    ffmpeg: str,
    input_sender: UiInputSender,
    device_scale: int = 1,
    device_size: tuple[int, int] | None = None,
    title: str = "Hypium Mirror",
    swipe_velocity: int = 600,
    first_frame_timeout_seconds: float = 8.0,
) -> None:
    import tkinter as tk
    from tkinter import messagebox

    decoder = FfmpegPpmDecoder(ffmpeg)
    frames: queue.Queue[PpmFrame] = queue.Queue(maxsize=2)
    errors: queue.Queue[BaseException] = queue.Queue()
    current_video_size = [1, 1]
    first_h264_seen = {"value": False}
    first_frame_seen = {"value": False}
    start_time = time.monotonic()

    def push_frames() -> None:
        try:
            for frame in decoder.read_frames():
                if not first_frame_seen["value"]:
                    first_frame_seen["value"] = True
                    print(f"[INFO] First decoded frame: {frame.width}x{frame.height}")
                while not frames.empty():
                    frames.get_nowait()
                frames.put(frame)
        except BaseException as exc:
            errors.put(exc)

    def push_h264() -> None:
        try:
            def traced_chunks():
                for chunk in h264_chunks:
                    if not first_h264_seen["value"]:
                        first_h264_seen["value"] = True
                        print(f"[INFO] First Hypium H.264 chunk: {len(chunk)} bytes")
                    yield chunk

            decoder.write_h264(traced_chunks())
        except BaseException as exc:
            errors.put(exc)

    def print_ffmpeg_stderr() -> None:
        for text in decoder.read_stderr_lines():
            print(f"[ffmpeg] {text}")

    threading.Thread(target=push_h264, daemon=True).start()
    threading.Thread(target=push_frames, daemon=True).start()
    threading.Thread(target=print_ffmpeg_stderr, daemon=True).start()

    root = tk.Tk()
    root.title(title)
    canvas = tk.Canvas(root, highlightthickness=0, background="black")
    canvas.pack()
    image_id = canvas.create_image(0, 0, anchor="nw")
    image_ref = {"value": None}

    def video_size() -> tuple[int, int]:
        return current_video_size[0], current_video_size[1]

    def mapped_device_size() -> tuple[int, int]:
        if device_size is not None:
            return device_size
        return calculate_device_size(current_video_size[0], current_video_size[1], device_scale)

    gesture = MouseGestureHandler(
        send_click=input_sender.click,
        send_swipe=input_sender.swipe,
        video_size_provider=video_size,
        device_size_provider=mapped_device_size,
        swipe_velocity=swipe_velocity,
    )

    def on_press(event) -> None:
        gesture.press(event.x, event.y)

    def on_release(event) -> None:
        try:
            gesture.release(event.x, event.y)
        except RuntimeError as exc:
            messagebox.showerror("uitest input failed", str(exc))

    def poll_frames() -> None:
        if (
            not first_frame_seen["value"]
            and time.monotonic() - start_time >= first_frame_timeout_seconds
        ):
            first_frame_seen["value"] = True
            if first_h264_seen["value"]:
                text = "Received H.264 data, but ffmpeg did not decode a video frame."
            else:
                text = "No H.264 data received from Hypium gRPC stream."
            print(f"[ERROR] {text}")
            messagebox.showerror("Hypium UI failed", text)

        while not errors.empty():
            messagebox.showerror("Hypium UI failed", str(errors.get_nowait()))

        latest = None
        while not frames.empty():
            latest = frames.get_nowait()

        if latest is not None:
            current_video_size[0] = latest.width
            current_video_size[1] = latest.height
            photo = tk.PhotoImage(data=base64.b64encode(latest.data).decode("ascii"))
            image_ref["value"] = photo
            canvas.configure(width=latest.width, height=latest.height)
            canvas.itemconfigure(image_id, image=photo)

        root.after(15, poll_frames)

    def close() -> None:
        decoder.close()
        root.destroy()

    canvas.bind("<ButtonPress-1>", on_press)
    canvas.bind("<ButtonRelease-1>", on_release)
    root.protocol("WM_DELETE_WINDOW", close)
    root.after(15, poll_frames)
    root.mainloop()
