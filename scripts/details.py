# Copyright the Shelf contributors
# SPDX-License-Identifier: MIT

"""Draws the detail cards of the README from plain screenshots."""
import argparse
from pathlib import Path

from PIL import Image, ImageDraw, ImageFilter

from tiles import ROOT, font, rounded_mask

OUTPUT = ROOT / ".github/assets/details"
SIZE = (1200, 800)
SCREEN = (1060, 600)
LEFT, TOP, RADIUS = 70, 200, 44
CARDS = [
    ("series", "Find whole series", "#5C6636", "#363D1E", 690),
    ("notes", "Highlight and take notes", "#C8622A", "#7C3414", 1350),
    ("words", "Keep the words you look up", "#55359C", "#2F1B5E", 810),
    ("stats", "See every reading day", "#856832", "#4C3A19", 140),
    ("page", "Set the page your way", "#6B4430", "#3A2A22", 1655),
    ("author", "Meet the author", "#7E3A5C", "#451D32", 265),
]


def background(top, bottom):
    mask = Image.linear_gradient("L").resize(SIZE)
    colors = [Image.new("RGB", SIZE, color) for color in (bottom, top)]
    return Image.composite(*colors, mask)


def detail(screenshot, top):
    height = round(SCREEN[1] * screenshot.width / SCREEN[0])
    crop = screenshot.crop((0, top, screenshot.width, top + height))
    return crop.convert("RGB").resize(SCREEN, Image.LANCZOS)


def card(screenshot, title, colors, top):
    canvas = background(*colors)
    ImageDraw.Draw(canvas).text((LEFT, TOP // 2), title, font=font(76, 800),
                                fill="white", anchor="lm")

    box = (LEFT, TOP, LEFT + SCREEN[0], SIZE[1] + RADIUS)
    shadow = Image.new("L", SIZE)
    ImageDraw.Draw(shadow).rounded_rectangle(box, RADIUS, fill=120)
    canvas.paste("black", mask=shadow.filter(ImageFilter.GaussianBlur(30)))

    mask = rounded_mask((SCREEN[0], SCREEN[1] + RADIUS), RADIUS).crop((0, 0, *SCREEN))
    canvas.paste(detail(screenshot, top), (LEFT, TOP), mask)
    canvas.putalpha(rounded_mask(SIZE, 48))
    return canvas


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("screenshots", type=Path, help="folder with light/ and dark/")
    screenshots = parser.parse_args().screenshots

    for theme in ("light", "dark"):
        (OUTPUT / theme).mkdir(parents=True, exist_ok=True)
        for name, title, light, dark, top in CARDS:
            screenshot = Image.open(screenshots / theme / f"{name}.png")
            card(screenshot, title, (light, dark), top).save(
                OUTPUT / theme / f"{name}.webp", quality=88)


if __name__ == "__main__":
    main()
