import unittest
from unittest.mock import call, patch

from tv_mcp import PACKAGE, Tv


def window(package):
    return f'  mCurrentFocus=Window{{abcd u0 {package}/.MainActivity}}\n'.encode()


class TvTests(unittest.TestCase):
    def setUp(self):
        self.tv = Tv('test-device')

    def test_sends_supported_button_only_to_focused_game(self):
        with patch.object(self.tv, 'run', side_effect=[window(PACKAGE), b'']) as run:
            self.tv.press('x')
        self.assertEqual(run.call_args, call('shell', 'input', 'keyevent', 'KEYCODE_BUTTON_X'))
        with patch.object(self.tv, 'run', return_value=window('another.' + PACKAGE)) as run:
            with self.assertRaisesRegex(RuntimeError, 'Open AI World'):
                self.tv.press('x')
            run.assert_called_once_with('shell', 'dumpsys', 'window', 'windows')

    def test_discards_capture_if_focus_changes(self):
        with patch.object(self.tv, 'run', side_effect=[window(PACKAGE), b'image', window('another.app')]):
            with self.assertRaisesRegex(RuntimeError, 'Open AI World'):
                self.tv.screen()

    def test_capture_accepts_a_vendor_diagnostic_before_the_png(self):
        png = b'\x89PNG\r\n\x1a\nexample'
        with patch.object(self.tv, 'run', side_effect=[window(PACKAGE), b'Init wrapper\n' + png, window(PACKAGE)]):
            self.assertEqual(self.tv.screen(), png)

    def test_swipe_scales_to_landscape_display(self):
        with patch.object(self.tv, 'run', side_effect=[
            b'Physical size: 1080x1920\nOverride size: 720x1280\n', window(PACKAGE), b'',
        ]) as run:
            self.tv.swipe(0, .5, 1, .5, 1200)
        self.assertEqual(run.call_args, call('shell', 'input', 'swipe', '0', '360', '1279', '360', '1200'))

    def test_invalid_coordinates_send_no_input(self):
        with patch.object(self.tv, 'run') as run:
            with self.assertRaisesRegex(ValueError, 'coordinates'):
                self.tv.tap(-1, 0)
            run.assert_not_called()


if __name__ == '__main__':
    unittest.main()
