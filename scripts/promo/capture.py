#!/usr/bin/env python3
# Copyright the Shelf contributors
# SPDX-License-Identifier: MIT

import subprocess
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
import device
import screenshots as app

CLIPS = Path(__file__).resolve().parent / "out" / "clips"
PACKS = app.catalogue_packs(["en"])
FOUND = app.catalogue_books(["en"], PACKS)["en"]
BOOKS = app.shelves("en", FOUND)
PHONE = ("1080x2424", "420")
TABLET = ("1264x1680", "340")
MAIN, READER = BOOKS["reading"][0][1], BOOKS["reader"][1]


def seed(theme):
    folder = app.prepare("en", FOUND, theme)
    app.set_up(device.SERIAL, PACKS, [folder])
    app.instrument(device.SERIAL, folder.name, "-e", "only", "seed")


def screen(profile):
    size, density = profile
    device.shell("wm", "size", size)
    device.shell("wm", "density", density)
    time.sleep(2)
    app.demo_mode(device.SERIAL)


def swipe(direction, length=900, duration=900):
    start = 1900 if direction == "up" else 1000
    end = start - length if direction == "up" else start + length
    device.shell("input", "swipe", "540", str(start), "540", str(end), str(duration))


def record(name, seconds, actions, size=PHONE[0]):
    command = ["adb", "-s", device.SERIAL, "shell", "screenrecord",
               "--time-limit", str(seconds), "--size", size,
               "--bit-rate", "30000000", "/sdcard/clip.mp4"]
    process = subprocess.Popen(command)
    time.sleep(1.2)
    actions()
    process.wait()
    CLIPS.mkdir(parents=True, exist_ok=True)
    device.adb("pull", "/sdcard/clip.mp4", str(CLIPS / f"{name}.mp4"))
    app.log(name)


def home():
    device.launch()
    device.wait(device.find(MAIN))
    device.settled()


def scroll_home():
    time.sleep(1.2)
    for direction in ("up", "up", "down", "down"):
        swipe(direction, 800)
        time.sleep(0.6)


def search():
    device.tap("Search")
    time.sleep(1.2)
    device.tap("Books and authors")
    time.sleep(1.0)
    for letter in "hobit":
        device.shell("input", "text", letter)
        time.sleep(0.35)
    time.sleep(2.0)


def book():
    device.tap("Library")
    title, author = BOOKS["reading"][0][1:3]
    device.tap(title)
    device.wait(device.find(author))
    time.sleep(1.2)
    swipe("up")
    time.sleep(0.8)
    swipe("up")


def show_reader():
    _, height = device.center(device.wait(device.find(MAIN))[0])
    device.shell("input", "swipe", "900", height, "200", height, "200")
    return device.center(device.wait(device.find(READER))[0])


def listen():
    time.sleep(1.0)
    show_reader()
    device.tap(READER)
    time.sleep(2.4)
    device.tap("Forward 10 seconds")
    time.sleep(0.8)
    device.tap("Forward 10 seconds")


def wrapped():
    device.tap("Reading stats")
    time.sleep(1.0)
    device.tap(device.fragment("wrapped_banner"), exact=False)
    time.sleep(2.6)
    for _ in range(3):
        device.shell("input", "tap", "900", "1200")
        time.sleep(1.6)


def explore():
    device.tap("Explore")
    time.sleep(1.5)
    for direction, length in (("up", 900), ("up", 900), ("down", 1200)):
        swipe(direction, length)
        time.sleep(0.8)


def read_and_dim():
    card = show_reader()

    def actions():
        device.shell("input", "tap", *card)
        time.sleep(1.4)
        device.back()
        time.sleep(1.0)
        for _ in range(3):
            device.shell("input", "swipe", "1050", "900", "200", "900", "200")
            time.sleep(1.5)
        time.sleep(1.0)
        device.shell("cmd", "uimode", "night", "yes")
        time.sleep(2.0)
        for _ in range(3):
            device.shell("input", "swipe", "1050", "900", "200", "900", "200")
            time.sleep(1.5)

    return actions


LIGHT_CLIPS = [("home", 11, scroll_home), ("search", 14, search), ("book", 14, book),
               ("explore", 10, explore)]
DARK_CLIPS = [("listen", 9, listen), ("wrapped", 13, wrapped)]


def phone_clips(wanted):
    screen(PHONE)
    for theme, clips in (("Light", LIGHT_CLIPS), ("Dark", DARK_CLIPS)):
        chosen = [clip for clip in clips if clip[0] in wanted]
        if not chosen:
            continue
        seed(theme)
        for name, seconds, actions in chosen:
            home()
            record(name, seconds, actions)


def tablet_clip():
    screen(TABLET)
    device.shell("cmd", "uimode", "night", "no")
    seed("System")
    device.launch()
    time.sleep(4)
    record("tablet_take", 16, read_and_dim(), TABLET[0])
    device.shell("cmd", "uimode", "night", "no")
    screen(PHONE)


if __name__ == "__main__":
    CLIPS.mkdir(parents=True, exist_ok=True)
    every = [clip[0] for clip in LIGHT_CLIPS + DARK_CLIPS] + ["tablet_take"]
    wanted = sys.argv[1:] or every
    app.build("assembleGithubDebug", "assembleGithubDebugAndroidTest")
    app.boot(device.SERIAL)
    phone_clips(wanted)
    if "tablet_take" in wanted:
        tablet_clip()
    device.shell("am", "force-stop", device.PACKAGE)
