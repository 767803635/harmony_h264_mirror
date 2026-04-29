import io
import unittest

from hypium_ui import (
    MouseGestureHandler,
    calculate_device_size,
    map_video_point_to_device,
    read_ppm_frame,
)


class HypiumUiTests(unittest.TestCase):
    def test_calculate_device_size_uses_hypium_scale(self):
        self.assertEqual((1080, 2400), calculate_device_size(540, 1200, 2))

    def test_map_video_point_to_device_scales_and_clamps(self):
        self.assertEqual((250, 500), map_video_point_to_device(50, 100, 200, 400, 1000, 2000))
        self.assertEqual((999, 1999), map_video_point_to_device(9999, 9999, 200, 400, 1000, 2000))
        self.assertEqual((0, 0), map_video_point_to_device(-1, -1, 200, 400, 1000, 2000))

    def test_mouse_gesture_sends_click_when_release_stays_near_press(self):
        clicks = []
        swipes = []
        handler = MouseGestureHandler(
            send_click=lambda x, y: clicks.append((x, y)),
            send_swipe=lambda from_x, from_y, to_x, to_y, velocity: swipes.append(
                (from_x, from_y, to_x, to_y, velocity)
            ),
            video_size_provider=lambda: (200, 400),
            device_size_provider=lambda: (1000, 2000),
            swipe_velocity=700,
        )

        handler.press(20, 40)
        handler.release(24, 43)

        self.assertEqual([(100, 200)], clicks)
        self.assertEqual([], swipes)

    def test_mouse_gesture_sends_swipe_when_release_moves_far_enough(self):
        clicks = []
        swipes = []
        handler = MouseGestureHandler(
            send_click=lambda x, y: clicks.append((x, y)),
            send_swipe=lambda from_x, from_y, to_x, to_y, velocity: swipes.append(
                (from_x, from_y, to_x, to_y, velocity)
            ),
            video_size_provider=lambda: (200, 400),
            device_size_provider=lambda: (1000, 2000),
            swipe_velocity=700,
        )

        handler.press(20, 40)
        handler.release(100, 240)

        self.assertEqual([], clicks)
        self.assertEqual([(100, 200, 500, 1200, 700)], swipes)

    def test_read_ppm_frame_reads_dimensions_and_full_frame_bytes(self):
        ppm = b"P6\n2 1\n255\n" + bytes([1, 2, 3, 4, 5, 6])

        frame = read_ppm_frame(io.BytesIO(ppm))

        self.assertIsNotNone(frame)
        self.assertEqual(2, frame.width)
        self.assertEqual(1, frame.height)
        self.assertEqual(ppm, frame.data)


if __name__ == "__main__":
    unittest.main()
