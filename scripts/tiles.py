# Copyright the Shelf contributors
# SPDX-License-Identifier: MIT

import math
import subprocess
from functools import cache
from pathlib import Path

from PIL import Image, ImageDraw, ImageFilter, ImageFont

ROOT = Path(__file__).resolve().parent.parent
FONT = ROOT / "app/src/main/res/font/inter.ttf"
SIZE = (1080, 1920)
CANVAS = (2160, 3840)
CENTER = CANVAS[0] // 2
PHONE_WIDTH = 1500
PHONE_TOP = 1080
BEZEL = 26
CAMERA = (540, 70, 22)
HEADLINE_WEIGHT = 800
LOGO_HEIGHT = 230
WAVES = [(1500, 190, 1500, 0.4), (2250, 230, 1150, 2.1), (3050, 200, 1350, 4.0)]

LIGHT = dict(
    top="#FFF6EE", bottom="#FBE3D3", waves=("#FBDCC8", "#F6C6A9", "#EFAE8B"),
    ink="#2B2420", shadow="#5C2610", shadow_strength=150,
    icon=("#F6EFE6", "#E4572E", "#2B2420", "#D9A441"),
)
DARK = dict(
    top="#1D1411", bottom="#2A1912", waves=("#38190F", "#532313", "#722F18"),
    ink="#FFF4EC", shadow="#000000", shadow_strength=200,
    icon=("#1C1714", "#F26B3A", "#EFE6DC", "#E0B04F"),
)


@cache
def font(size, weight):
    face = ImageFont.truetype(FONT, size)
    face.set_variation_by_axes([weight])
    return face


SCRIPTS = [
    ("\u0590", "\u05ff", "Open Sans"),
    ("\u0600", "\u06ff", "Noto Sans Arabic"),
    ("\u3040", "\u30ff", "Noto Sans CJK JP"),
    ("\uac00", "\ud7af", "Noto Sans CJK KR"),
    ("\u1100", "\u11ff", "Noto Sans CJK KR"),
    ("\u4e00", "\u9fff", "Noto Sans CJK SC"),
    ("\u0900", "\u097f", "Noto Sans Devanagari"),
    ("\u0980", "\u09ff", "Noto Sans Bengali"),
    ("\u0b80", "\u0bff", "Noto Sans Tamil"),
    ("\u0c00", "\u0c7f", "Noto Sans Telugu"),
    ("\u0c80", "\u0cff", "Noto Sans Kannada"),
    ("\u0d00", "\u0d7f", "Noto Sans Malayalam"),
]


@cache
def noto_font(family, size):
    query = ["fc-match", "-f", "%{file}\n%{index}", f"{family}:bold"]
    match = subprocess.run(query, capture_output=True, text=True, check=True).stdout
    path, index = match.split("\n")
    engine = ImageFont.Layout.RAQM
    return ImageFont.truetype(path, size, index=int(index), layout_engine=engine)


def script_family(text):
    for first, last, family in SCRIPTS:
        if any(first <= char <= last for char in text):
            return family
    return None


def face_for(text, size, weight):
    family = script_family(text)
    return noto_font(family, size) if family else font(size, weight)


def widest(lines, face):
    return max(face.getlength(line) for line in lines)


def balanced(text, face):
    words = text.split()
    splits = [[" ".join(words[:index]), " ".join(words[index:])]
              for index in range(1, len(words))]
    return min(splits, key=lambda lines: widest(lines, face), default=[text])


@cache
def headline_size(headlines, width=1900, largest=232):
    for size in range(largest, 60, -4):
        face = face_for(" ".join(headlines), size, HEADLINE_WEIGHT)
        if all(widest(balanced(text, face), face) <= width for text in headlines):
            return size
    return 60


def gradient(top, bottom):
    mask = Image.linear_gradient("L").resize(CANVAS)
    colors = [Image.new("RGB", CANVAS, color) for color in (bottom, top)]
    return Image.composite(*colors, mask)


def wave(index, base, height, length, phase):
    """One long wave that runs on from tile to tile."""
    left, step = index * CANVAS[0], 12
    crest = [(x, base + height * math.sin((left + x) / length + phase)
              + height / 2 * math.sin((left + x) / length * 0.43 + phase * 2))
             for x in range(0, CANVAS[0] + step, step)]
    mask = Image.new("L", CANVAS)
    corners = [CANVAS, (0, CANVAS[1])]
    ImageDraw.Draw(mask).polygon([*crest, *corners], fill=255)
    return mask


def background(index, palette):
    canvas = gradient(palette["top"], palette["bottom"])
    for color, shape in zip(palette["waves"], WAVES):
        canvas.paste(color, mask=wave(index, *shape))
    return canvas


def shadow(canvas, box, radius, palette, blur=90, offset=60):
    left, top, right, bottom = box
    mask = Image.new("L", CANVAS)
    ImageDraw.Draw(mask).rounded_rectangle(
        (left, top + offset, right, bottom + offset), radius,
        fill=palette["shadow_strength"],
    )
    canvas.paste(palette["shadow"], mask=mask.filter(ImageFilter.GaussianBlur(blur)))


def rounded_mask(size, radius):
    mask = Image.new("L", size)
    ImageDraw.Draw(mask).rounded_rectangle((0, 0, size[0] - 1, size[1] - 1), radius,
                                           fill=255)
    return mask


def phone(screen):
    display_width = PHONE_WIDTH - 2 * BEZEL
    scale = display_width / 1080
    display_size = (display_width, round(screen.height * display_width / screen.width))
    body = Image.new("RGBA", (PHONE_WIDTH, display_size[1] + 2 * BEZEL))
    draw = ImageDraw.Draw(body)
    draw.rounded_rectangle((0, 0, body.width - 1, body.height - 1), 132, fill="#57504A")
    draw.rounded_rectangle((5, 5, body.width - 6, body.height - 6), 127, fill="#0C0B0A")
    display = screen.convert("RGB").resize(display_size, Image.LANCZOS)
    body.paste(display, (BEZEL, BEZEL), rounded_mask(display_size, 108))
    x, y, radius = (BEZEL + value * scale for value in CAMERA)
    draw.ellipse((x - radius, y - radius, x + radius, y + radius), fill="#08080A",
                 outline="#2C2C30", width=3)
    return body


def icon(size, colors):
    ground, accent, ink, ochre = colors
    unit = size / 108

    def spot(value):
        return (54 + (value - 54) * 1.3) * unit

    def spine(draw, left, top, right, bottom, fill):
        box = (spot(left), spot(top), spot(right), spot(bottom))
        corners = (True, True, False, False)
        draw.rounded_rectangle(box, 4 * unit, fill=fill, corners=corners)

    image = Image.new("RGBA", (size, size))
    draw = ImageDraw.Draw(image)
    draw.rounded_rectangle((0, 0, size - 1, size - 1), 24 * unit, fill=ground)
    spine(draw, 34, 34, 47, 72, accent)
    spine(draw, 49, 29, 61, 72, ink)
    leaning = Image.new("RGBA", (size, size))
    spine(ImageDraw.Draw(leaning), 63, 38, 75, 72, ochre)
    pivot = (spot(66), spot(72))
    image.alpha_composite(leaning.rotate(-12, Image.BICUBIC, center=pivot))
    base = (spot(29), spot(74), spot(79), spot(79))
    ImageDraw.Draw(image).rounded_rectangle(base, 3 * unit, fill=ink)
    return image


def brand(canvas, top, palette):
    size, face = 150, font(110, 750)
    gap = 30
    left = round(CENTER - (size + gap + face.getlength("Shelf")) / 2)
    shadow(canvas, (left, top, left + size, top + size), 32, palette, blur=24, offset=12)
    logo = icon(size, palette["icon"])
    canvas.paste(logo, (left, top), logo)
    ImageDraw.Draw(canvas).text((left + size + gap, top + size / 2), "Shelf", font=face,
                                fill=palette["ink"], anchor="lm")


def header(canvas, index, headline, size, palette):
    face = face_for(headline, size, HEADLINE_WEIGHT)
    lines, spacing = balanced(headline, face), round(size * 1.08)
    logo = LOGO_HEIGHT if index == 0 else 0
    top = (PHONE_TOP - logo - spacing * len(lines)) // 2 + 20
    if logo:
        brand(canvas, top, palette)
    for row, line in enumerate(lines):
        ImageDraw.Draw(canvas).text((CENTER, top + logo + row * spacing), line, font=face,
                                    fill=palette["ink"], anchor="ma")


@cache
def stage(index, box, dark):
    palette = DARK if dark else LIGHT
    canvas = background(index, palette)
    shadow(canvas, box, 132, palette)
    return canvas


def compose(screen, index, headline, size, dark=False):
    palette = DARK if dark else LIGHT
    device = phone(screen)
    left = CENTER - device.width // 2
    box = (left, PHONE_TOP, left + device.width, PHONE_TOP + device.height)
    canvas = stage(index, box, dark).copy()
    canvas.paste(device, box[:2], device)
    header(canvas, index, headline, size, palette)
    return canvas.resize(SIZE, Image.LANCZOS)
