#!/usr/bin/env python3
"""Drive the already installed Android TV client over a selected ADB connection."""
# /// script
# requires-python = ">=3.11"
# dependencies = ["mcp==1.29.0"]
# ///
from contextlib import suppress
import argparse
import re
import secrets
import subprocess
import xml.etree.ElementTree as ET
from threading import Lock
from typing import Literal

PACKAGE = 'world.ai.ai_world_flutter'
Button = Literal['up', 'down', 'left', 'right', 'ok', 'back', 'a', 'b', 'x', 'y', 'start', 'select']
KEYS = {
    'up': 'DPAD_UP', 'down': 'DPAD_DOWN', 'left': 'DPAD_LEFT', 'right': 'DPAD_RIGHT',
    'ok': 'DPAD_CENTER', 'back': 'BACK', 'a': 'BUTTON_A', 'b': 'BUTTON_B', 'x': 'BUTTON_X',
    'y': 'BUTTON_Y', 'start': 'BUTTON_START', 'select': 'BUTTON_SELECT',
}


class Tv:
    def __init__(self, serial, sudo_adb=False):
        self.adb = (['sudo', '-n'] if sudo_adb else []) + ['adb', '-s', serial]

    def run(self, *args, timeout=10):
        result = subprocess.run(self.adb + list(args), capture_output=True, timeout=timeout)
        if result.returncode != 0:
            raise RuntimeError(f'ADB {args[0]} failed. Check the selected device and the existing ADB connection.')
        return result.stdout

    def focused(self):
        windows = self.run('shell', 'dumpsys', 'window', 'windows').decode(errors='replace')
        for line in windows.splitlines():
            if line.lstrip().startswith('mCurrentFocus='):
                return re.search(r'\s' + re.escape(PACKAGE) + r'/', line) is not None
        return False

    def require_focus(self):
        if not self.focused():
            raise RuntimeError('Open AI World on the TV before sending input or inspecting its screen.')

    def status(self):
        packages = self.run('shell', 'pm', 'list', 'packages', '--user', '0', PACKAGE).decode()
        return {'installed': f'package:{PACKAGE}' in packages.splitlines(), 'foreground': self.focused()}

    def screen(self):
        self.require_focus()
        png = self.run('exec-out', 'screencap', '-p', timeout=15)
        self.require_focus()
        # Some TV firmware prints a diagnostic before the PNG even on exec-out.
        start = png.find(b'\x89PNG\r\n\x1a\n')
        if start < 0:
            raise RuntimeError('Android did not return a PNG screenshot.')
        return png[start:]

    def labels(self):
        self.require_focus()
        path = f'/data/local/tmp/ai-world-tv-{secrets.token_hex(8)}.xml'
        try:
            self.run('shell', 'uiautomator', 'dump', '--compressed', path, timeout=15)
            self.require_focus()
            root = ET.fromstring(self.run('exec-out', 'cat', path))
            return [
                {'label': node.get('text') or node['content-desc'], 'bounds': node.get('bounds'),
                 'focused': node.get('focused') == 'true'}
                for element in root.iter('node')
                if (node := element.attrib).get('package') == PACKAGE and (node.get('text') or node.get('content-desc'))
            ]
        finally:
            with suppress(subprocess.TimeoutExpired):
                subprocess.run(self.adb + ['shell', 'rm', '-f', path], capture_output=True, timeout=10)

    def press(self, button: Button):
        self.require_focus()
        self.run('shell', 'input', 'keyevent', f'KEYCODE_{KEYS[button]}')

    def points(self, *coords):
        if any(not 0 <= coord <= 1 for coord in coords):
            raise ValueError('Screen coordinates must be between 0 and 1.')
        size = self.run('shell', 'wm', 'size').decode()
        matches = re.findall(r'(?:Physical|Override) size: (\d+)x(\d+)', size)
        if not matches:
            raise RuntimeError('Could not read the display size.')
        width, height = map(int, matches[-1])
        if width < height:
            width, height = height, width
        dimensions = (width, height) * (len(coords) // 2)
        return [str(round(coord * (dimension - 1))) for coord, dimension in zip(coords, dimensions)]

    def tap(self, x, y):
        points = self.points(x, y)
        self.require_focus()
        self.run('shell', 'input', 'tap', *points)

    def swipe(self, x1, y1, x2, y2, duration_ms):
        if not 100 <= duration_ms <= 2500:
            raise ValueError('Swipe duration must be between 100 and 2500 milliseconds.')
        points = self.points(x1, y1, x2, y2)
        self.require_focus()
        self.run('shell', 'input', 'swipe', *points, str(duration_ms))


def serve(tv):
    from mcp.server.fastmcp import FastMCP, Image

    server = FastMCP('AI World TV')
    lock = Lock()

    @server.tool()
    def status() -> dict[str, bool]:
        """Check whether AI World is installed and in the foreground."""
        with lock:
            return tv.status()

    @server.tool()
    def screen() -> Image:
        """Capture the visible game and HUD. Only available with AI World focused."""
        with lock:
            return Image(data=tv.screen(), format='png')

    @server.tool()
    def labels() -> list[dict]:
        """Read AI World's accessible menu and HUD labels and their pixel bounds."""
        with lock:
            return tv.labels()

    @server.tool()
    def press(button: Button) -> str:
        """Press one gamepad or remote button. A interacts, X attacks, Start opens Options."""
        with lock:
            tv.press(button)
        return 'Button sent'

    @server.tool()
    def tap(x: float, y: float) -> str:
        """Tap normalized screen coordinates, with (0, 0) at the upper left."""
        with lock:
            tv.tap(x, y)
        return 'Tap sent'

    @server.tool()
    def swipe(x1: float, y1: float, x2: float, y2: float, duration_ms: int = 1000) -> str:
        """Drag between normalized coordinates. Drag the world view to walk using its touch stick."""
        with lock:
            tv.swipe(x1, y1, x2, y2, duration_ms)
        return 'Swipe sent'

    server.run(transport='stdio')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True, help='Select the existing ADB transport explicitly.')
    parser.add_argument('--sudo-adb', action='store_true', help='Use the existing trusted root ADB server.')
    args = parser.parse_args()
    serve(Tv(args.serial, args.sudo_adb))
