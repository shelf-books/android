# Copyright the Shelf contributors
# SPDX-License-Identifier: MIT

"""Covers for the screenshots: public domain paintings with the title set by us.

The paintings come from Standard Ebooks (CC0). Only artists who died over 70 years ago.
"""
import colorsys
import re
import subprocess
import urllib.request
from functools import cache
from io import BytesIO
from pathlib import Path

from PIL import Image, ImageDraw, ImageFont, ImageOps

from tiles import balanced, script_family, widest

PAINTINGS = Path.home() / ".cache/shelf-screenshots/paintings"
SOURCE = "https://raw.githubusercontent.com/standardebooks/{}/master/images/cover.source.jpg"
SIZE = (WIDTH, HEIGHT) = (800, 1200)
CENTER = WIDTH // 2
TEXT_WIDTH = 660
CREAM, INK = "#F6EEDF", "#1F1A17"
SERIF_FAMILIES = {
    "Noto Sans CJK JP": "Noto Serif CJK JP", "Noto Sans CJK KR": "Noto Serif CJK KR",
    "Noto Sans CJK SC": "Noto Serif CJK SC", "Noto Sans Arabic": "Noto Naskh Arabic",
    "Open Sans": "Noto Serif Hebrew",
}

CLASSICS = {
    66554: "jane-austen_pride-and-prejudice",
    262421: "arthur-conan-doyle_the-adventures-of-sherlock-holmes",
    85892: "bram-stoker_dracula",
    21177: "emily-bronte_wuthering-heights",
    102749: "herman-melville_moby-dick",
    450063: "mary-shelley_frankenstein",
    138052: "lewis-carroll_alices-adventures-in-wonderland_john-tenniel",
    24034: "robert-louis-stevenson_treasure-island",
    1095427: "charlotte-bronte_jane-eyre",
    69612: "frances-hodgson-burnett_the-secret-garden",
    61982: "homer_the-odyssey_william-cullen-bryant",
    52114: "h-g-wells_the-war-of-the-worlds",
    267096: "leo-tolstoy_anna-karenina_constance-garnett",
    8193416: "oscar-wilde_the-picture-of-dorian-gray",
    77746: "l-m-montgomery_anne-of-green-gables",
    74504: "jack-london_white-fang",
    98491: "edith-wharton_the-age-of-innocence",
    36861: "alexandre-dumas_the-three-musketeers_william-robson",
    503666: "miguel-de-cervantes-saavedra_don-quixote_john-ormsby",
    1063588: "victor-hugo_les-miserables_isabel-f-hapgood",
    66562: "jane-austen_sense-and-sensibility",
    66544: "jane-austen_persuasion",
    1833989: "gaston-leroux_the-phantom-of-the-opera_alexander-teixeira-de-mattos",
    53919: "mark-twain_the-adventures-of-tom-sawyer",
    19870: "rudyard-kipling_the-jungle-book",
    893707: "gustave-flaubert_madame-bovary_eleanor-marx-aveling",
    88813: "e-m-forster_a-room-with-a-view",
    20867: "george-eliot_middlemarch",
    45089: "daniel-defoe_the-life-and-adventures-of-robinson-crusoe",
    20600: "jonathan-swift_gullivers-travels",
    455305: "nathaniel-hawthorne_the-scarlet-letter",
    462007: "j-m-barrie_peter-and-wendy",
    276386: "henry-james_the-turn-of-the-screw",
    66513: "jane-austen_emma",
    262454: "arthur-conan-doyle_the-hound-of-the-baskervilles",
    52267: "h-g-wells_the-time-machine",
    14942956: "jack-london_the-call-of-the-wild",
    8193465: "charles-dickens_a-tale-of-two-cities",
    267171: "leo-tolstoy_war-and-peace_louise-maude_aylmer-maude",
    24156: "robert-louis-stevenson_the-strange-case-of-dr-jekyll-and-mr-hyde",
    262496: "arthur-conan-doyle_a-study-in-scarlet",
    66534: "jane-austen_northanger-abbey",
    32466: "charles-dickens_a-christmas-carol",
    61981: "homer_the-iliad_william-cullen-bryant",
    262438: "arthur-conan-doyle_the-sign-of-the-four",
    66530: "jane-austen_mansfield-park",
    52266: "h-g-wells_the-invisible-man",
}

OTHERS = [
    "ivan-turgenev_fathers-and-children_constance-garnett",
    "joseph-conrad_lord-jim", "knut-hamsun_hunger_george-egerton",
    "kate-chopin_the-awakening", "henry-david-thoreau_walden",
    "charles-dickens_david-copperfield",
    "jack-london_the-sea-wolf", "h-rider-haggard_king-solomons-mines",
    "edgar-allan-poe_poetry", "e-m-forster_howards-end",
    "thomas-hardy_tess-of-the-durbervilles", "wilkie-collins_the-moonstone",
    "nikolai-gogol_dead-souls_d-j-hogarth", "charles-dickens_bleak-house",
    "thomas-hardy_far-from-the-madding-crowd", "joseph-conrad_nostromo",
    "anne-bronte_the-tenant-of-wildfell-hall",
    "charles-dickens_great-expectations",
    "fyodor-dostoevsky_crime-and-punishment_constance-garnett",
    "fyodor-dostoevsky_the-brothers-karamazov_constance-garnett",
]


@cache
def font(text, size):
    family = script_family(text)
    serif = SERIF_FAMILIES.get(family, (family or "Noto Serif Display").replace(
        "Noto Sans", "Noto Serif"))
    query = ["fc-match", "-f", "%{file}\n%{index}", f"{serif}:bold"]
    match = subprocess.run(query, capture_output=True, text=True, check=True).stdout
    path, index = match.split("\n")
    return ImageFont.truetype(path, size, index=int(index),
                              layout_engine=ImageFont.Layout.RAQM)


def painting(slug):
    path = PAINTINGS / f"{slug}.jpg"
    if not path.exists():
        with urllib.request.urlopen(SOURCE.format(slug), timeout=120) as response:
            image = Image.open(BytesIO(response.read())).convert("RGB")
        image.thumbnail((1600, 1600))
        path.parent.mkdir(parents=True, exist_ok=True)
        image.save(path, quality=90)
    return Image.open(path).convert("RGB")


def shade(image, saturation, value):
    red, green, blue = image.resize((1, 1), Image.BOX).getpixel((0, 0))
    hue, vivid, _ = colorsys.rgb_to_hsv(red / 255, green / 255, blue / 255)
    color = colorsys.hsv_to_rgb(hue, max(vivid, saturation), value)
    return tuple(round(channel * 255) for channel in color)


def fitted(text, largest, width=TEXT_WIDTH):
    for size in range(largest, 30, -4):
        face = font(text, size)
        lines = [text] if face.getlength(text) <= width else balanced(text, face)
        if widest(lines, face) <= width:
            return lines, face
    return lines, face


def write(canvas, text, top, height, color, largest=120, width=TEXT_WIDTH):
    lines, face = fitted(text, largest, width)
    spacing = round(face.size * 1.12)
    first = top + (height - spacing * (len(lines) - 1)) / 2
    for row, line in enumerate(lines):
        ImageDraw.Draw(canvas).text((CENTER, first + row * spacing), line, font=face,
                                    fill=color, anchor="mm")


def full(image, title, author):
    canvas = ImageOps.fit(image, SIZE, Image.LANCZOS)
    fade = Image.linear_gradient("L").resize((WIDTH, 620)).point(lambda value: value * 0.94)
    canvas.paste("#0B0908", (0, HEIGHT - 620), fade)
    write(canvas, title, 800, 230, "white")
    write(canvas, author, 1070, 60, "#F1DFC2", 44)
    return canvas


def framed(image, title, author):
    canvas = Image.new("RGB", SIZE, CREAM)
    ink = shade(image, 0.5, 0.35)
    ImageDraw.Draw(canvas).rectangle((28, 28, WIDTH - 29, HEIGHT - 29), outline=ink, width=5)
    canvas.paste(ImageOps.fit(image, (640, 660), Image.LANCZOS), (80, 390))
    write(canvas, title, 80, 270, ink, 112)
    write(canvas, author, 1085, 60, INK, 42)
    return canvas


def banded(image, title, author):
    canvas = Image.new("RGB", SIZE, shade(image, 0.55, 0.3))
    canvas.paste(ImageOps.fit(image, (WIDTH, 760), Image.LANCZOS))
    ImageDraw.Draw(canvas).rectangle((0, 760, WIDTH, 770), fill="#D8B26A")
    write(canvas, title, 800, 240, CREAM, 112)
    write(canvas, author, 1075, 60, "#D8B26A", 42)
    return canvas


def labelled(image, title, author):
    canvas = ImageOps.fit(image, SIZE, Image.LANCZOS)
    draw, ink = ImageDraw.Draw(canvas), shade(image, 0.5, 0.28)
    draw.rectangle((50, 790, WIDTH - 51, 1130), fill=CREAM)
    draw.rectangle((64, 804, WIDTH - 65, 1116), outline=ink, width=4)
    write(canvas, title, 830, 180, ink, 96, 600)
    write(canvas, author, 1030, 60, INK, 38)
    return canvas


def cover(slug, title, author):
    image, title = painting(slug), re.split(r"[;:(]", title)[0].strip()
    is_wide = image.width > image.height
    designs = (framed, banded) if is_wide else (full, labelled, full)
    design = designs[sum(map(ord, slug)) % len(designs)]
    return design(image, title, author)
