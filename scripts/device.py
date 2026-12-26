# Copyright the Shelf contributors
# SPDX-License-Identifier: MIT

"""Drives the app on one emulator through adb, for the promo clips."""
import io
import os
import re
import subprocess
import time
from pathlib import Path

import numpy
from defusedxml import ElementTree
from PIL import Image, ImageChops

PACKAGE = "dev.tn3w.shelf"
SERIAL = os.environ.get("SHELF_SERIAL", "emulator-5554")
STRINGS = Path(__file__).resolve().parent.parent / "app/src/main/res/values/strings.xml"
NODE = re.compile(r'text="([^"]*)"[^>]*content-desc="([^"]*)"[^>]*'
                  r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"')


def adb(*arguments, serial=SERIAL, timeout=120):
    command = ["adb", "-s", serial, *map(str, arguments)]
    return subprocess.run(command, capture_output=True, timeout=timeout).stdout


def shell(*arguments, serial=SERIAL, timeout=120):
    return adb("shell", *arguments, serial=serial, timeout=timeout).decode()


def launch():
    shell("am", "force-stop", PACKAGE)
    shell("monkey", "-p", PACKAGE, "-c", "android.intent.category.LAUNCHER", "1")


def nodes():
    xml = shell("uiautomator dump /sdcard/ui.xml > /dev/null && cat /sdcard/ui.xml")
    return NODE.findall(xml)


def wait(condition, timeout=30):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        found = condition(nodes())
        if found:
            return found
        time.sleep(0.3)
    raise TimeoutError(condition.__doc__)


def find(label, exact=True):
    def condition(current):
        return [node for node in current
                if (label in node[:2] if exact else label in node[0] + node[1])]
    condition.__doc__ = label
    return condition


def center(node):
    _, _, left, top, right, bottom = node
    return (int(left) + int(right)) // 2, (int(top) + int(bottom)) // 2


def tap(label, exact=True, timeout=30):
    shell("input", "tap", *center(wait(find(label, exact), timeout)[0]))


def back():
    shell("input", "keyevent", "BACK")


def screencap():
    return Image.open(io.BytesIO(adb("exec-out", "screencap", "-p"))).convert("RGB")


def changed(before, after):
    difference = ImageChops.difference(before, after).convert("L").point(
        lambda value: 255 if value > 24 else 0)
    return numpy.count_nonzero(numpy.asarray(difference)) / (after.width * after.height)


def settled(calm=3, timeout=30):
    time.sleep(1)
    previous, still = screencap(), 0
    deadline = time.monotonic() + timeout
    while still < calm and time.monotonic() < deadline:
        time.sleep(0.4)
        current = screencap()
        still = still + 1 if changed(previous, current) < 0.002 else 0
        previous = current
    return previous


def fragment(name):
    items = ElementTree.parse(STRINGS).getroot().iter("string")
    text = next(item.text for item in items if item.get("name") == name)
    return max(re.split(r"%(?:\d\$)?[sd]", text), key=len).strip().replace("\\'", "'")
