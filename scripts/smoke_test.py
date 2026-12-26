#!/usr/bin/env python3
# Copyright the Shelf contributors
# SPDX-License-Identifier: MIT

"""Checks import, reading, restoring, speech, widgets and an update on an emulator.

Build with `./gradlew assembleGithubDebug assembleGithubDebugAndroidTest -Prunner=SmokeTest`
first. Deletes the library of the emulator it runs on (SHELF_SERIAL or emulator-5554).
"""
import os
import subprocess
import sys
from pathlib import Path

PACKAGE = "dev.tn3w.shelf"
SERIAL = os.environ.get("SHELF_SERIAL", "emulator-5554")
APKS = Path(__file__).resolve().parent.parent / "app/build/outputs/apk"
APP = APKS / "github/debug/app-github-debug.apk"
TESTS = APKS / "androidTest/github/debug/app-github-debug-androidTest.apk"


def adb(*arguments, check=True):
    command = ["adb", "-s", SERIAL, *map(str, arguments)]
    return subprocess.run(command, check=check, stdout=subprocess.PIPE, text=True,
                          stderr=subprocess.STDOUT, timeout=300).stdout


def run(*arguments):
    runner = f"{PACKAGE}.test/{PACKAGE}.SmokeTest"
    report = adb("shell", "am", "instrument", "-w", *arguments, runner, check=False)
    if "INSTRUMENTATION_CODE: -1" not in report:
        # Before the log, as fetching that hangs when the emulator does.
        print(report, flush=True)
        sys.exit(adb("logcat", "-d", "-t", "300", "*:W"))


if __name__ == "__main__":
    adb("install", "-r", "-g", APP)
    adb("install", "-r", TESTS)
    run()
    adb("install", "-r", "-g", APP)
    run("-e", "after", "update")
    print("passed")
