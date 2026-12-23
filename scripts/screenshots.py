#!/usr/bin/env python3
"""Store screenshots: light in every language of the app, dark in English.

Only classics, with covers drawn by covers.py: modern ones are protected by copyright.
The emulators are offline, so that no other cover can load.

An instrumentation inside the app (app/src/androidTest) opens each page and saves it once
it is still. Emulators run side by side and tiles are drawn while they work.
"""
import argparse
import datetime
import json
import os
import random
import re
import shutil
import string
import subprocess
import time
import urllib.parse
import urllib.request
import zipfile
from collections import Counter
from concurrent.futures import ProcessPoolExecutor, ThreadPoolExecutor
from pathlib import Path
from queue import Empty, SimpleQueue
from urllib.error import HTTPError
from xml.etree import ElementTree

import numpy
from PIL import Image, ImageDraw, ImageFilter

import covers
import tiles
from device import PACKAGE, SERIAL, adb, shell
from translations import read_headlines, store_folders

ROOT = Path(__file__).resolve().parent.parent
FASTLANE = ROOT / "app/fastlane/metadata/android"
ASSETS = ROOT / ".github/assets/screenshots"
CACHE = Path.home() / ".cache/shelf-screenshots"
SDK = Path(os.environ.get("ANDROID_HOME", Path.home() / "Android/Sdk"))
AVDS = Path.home() / ".android/avd"
APKS = ROOT / "app/build/outputs/apk"
APP = APKS / "github/debug/app-github-debug.apk"
TESTS = APKS / "androidTest/github/debug/app-github-debug-androidTest.apk"
INPUT = "/data/local/tmp/shelf-screenshots"
OUTPUT = f"/sdcard/Android/data/{PACKAGE}/cache"
SCREENS = ("1_home", "2_reader", "3_search", "4_book", "5_wrapped", "6_library",
           "7_explore", "8_scan")
SCREEN = (1080, 2400)
YEAR_AREA = (0, 270, 1080, 2262)
YEAR_SIZE = (434, 800)
WIDGET_TOP, WIDGET_HEIGHT = 300, 588
WIDGET_WIDTHS = (451, 945, 451, 945, 695)
STATUS_BAR = 137
VISIBLE_HEIGHT = 2040
DEMO = "am broadcast -a com.android.systemui.demo -e command"
CAMERA = "com.android.internal.emulation.pixel_7"
OTHER_CAMERA = "com.android.internal.display.cutout.emulation.hole"
DAY = 86_400_000
MINUTE = 60_000
DAILY_GOAL = 20
STREAK = 13
HISTORY = 24
SCANS = 12
COVER_SIZE = (640, 960)
PROLIFIC = 3
MISTITLED = {("et", 138052)}
WANTED = 6
BANDS = 10
EMPTY_BANDS = 4
BOOK_HEIGHT = 875
BOOK_CENTER = 725
SCENE_BOTTOM = 1270
SHEET_MARGIN = 130
SHEET_TITLE_TARGET = 1550
PAGES = 28
SMALL_WORDS = {"a", "an", "and", "at", "for", "in", "of", "on", "the", "to", "with"}
NUMBERING = re.compile(r"^\s*(?:\w+\s+)?(?:[IVXLC]+|\d+)\s*[.:)]\s+", re.IGNORECASE)
AVD_CONFIG = """abi.type=x86_64
avd.ini.encoding=UTF-8
disk.dataPartition.size=6G
hw.device.manufacturer=Google
hw.device.name=pixel_7
hw.cpu.arch=x86_64
hw.cpu.ncore=4
hw.gpu.enabled=yes
hw.gpu.mode=host
hw.keyboard=yes
hw.lcd.density=420
hw.lcd.height=2400
hw.lcd.width=1080
hw.ramSize=2048
image.sysdir.1=system-images/android-36/google_apis/x86_64/
tag.id=google_apis
target=android-36
"""

XHTML = "{http://www.w3.org/1999/xhtml}"
BOXES = {f"{XHTML}{name}" for name in ("div", "table", "p", "dl")}
PARAGRAPH_CHARACTERS = 45
BOX_CHARACTERS = 600
ElementTree.register_namespace("", XHTML.strip("{}"))
NATIVE_SCRIPT = {"ja", "ko", "zh", "hi", "te", "ru", "uk", "bg", "el", "ar", "he"}

# language: (work, title, author, Gutenberg number or Wikisource page, first chapter)
READERS = {
    "en": (262421, "The Adventures of Sherlock Holmes", "Arthur Conan Doyle", 1661, 6),
    "de": (0, "Die Verwandlung", "Franz Kafka", 22367, 0),
    "fr": (1064277, "Arsène Lupin", "Maurice Leblanc", 32854, 5),
    "es": (503503, "Abel Sánchez", "Miguel de Unamuno", 44512, 8),
    "cs": (575625, "R.U.R.", "Karel Čapek", 13083, 6),
    "et": (0, "Dorian Gray portree", "Oscar Wilde", "Dorian Gray portree/I", 0),
    "fi": (262454, "Baskervillen koira", "Arthur Conan Doyle", 32536, 6),
    "ja": (1174972, "こころ", "夏目漱石", "こゝろ", 2),
    "ko": (0, "운수 좋은 날", "현진건", "운수 좋은 날", 0),
    "lv": (85892, "Drakula", "Bram Stoker", 345, 6),
    "pl": (262454, "Pies Baskerville'ów", "Arthur Conan Doyle", 34079, 6),
    "sv": (53919, "Tom Sawyers äventyr", "Mark Twain", "Tom_Sawyers_äventyr", 6),
    "ru": (166952, "Белые ночи", "Фёдор Достоевский", "Белые_ночи_(Достоевский)", 2),
    "pt": (1003017, "Memórias Póstumas de Brás Cubas", "Machado de Assis", 54829, 7),
    "pt-PT": (846513, "Os Maias", "Eça de Queirós", 40409, 8),
    "it": (1527356, "Le avventure di Pinocchio", "Carlo Collodi", 52484, 4),
    "nl": (658280, "Max Havelaar", "Multatuli", 11024, 2),
    "hi": (0, "निर्मला", "प्रेमचंद", "निर्मला/१", 0),
    "kn": (308575, "Gitanjali", "Rabindranath Tagore", 7164, 2),
    "ml": (337453, "ഇന്ദുലേഖ", "ഒ. ചന്തുമേനോൻ", "ഇന്ദുലേഖ", 4),
    "ta": (1040665, "சிலப்பதிகாரம்", "இளங்கோவடிகள்", "சிலப்பதிகாரம்", 2),
    "te": (1061327, "కన్యాశుల్కము", "గురజాడ అప్పారావు", "కన్యాశుల్కము", 2),
    "zh": (41976152, "彷徨", "鲁迅", "彷徨", 2),
    "da": (0, "Fru Marie Grubbe", "J. P. Jacobsen", 44275, 1),
    "no": (0, "Sult", "Knut Hamsun", 30027, 0),
    "hu": (0, "Légy jó mindhalálig", "Móricz Zsigmond", 67140, 1),
    "el": (0, "Η Φόνισσα", "Αλέξανδρος Παπαδιαμάντης", 36205, 1),
    "ca": (0, "L'auca del senyor Esteve", "Santiago Rusiñol", 56856, 2),
    "ro": (0, "Povești", "Ioan Slavici", 62916, 2),
    "uk": (0, "Тіні забутих предків", "Михайло Коцюбинський",
           "Твори (Коцюбинський, 1955)/2/Тіні забутих предків", 0),
    "bg": (0, "Под игото", "Иван Вазов", "Под игото", 1),
    "sr": (0, "Нечиста крв", "Борисав Станковић", "Нечиста крв", 1),
    "hr": (0, "Zlatarevo zlato", "August Šenoa", "Zlatarevo zlato", 1),
    "lt": (0, "Metai", "Kristijonas Donelaitis", "Metai", 2),
    "ar": (0, "الأجنحة المتكسرة", "جبران خليل جبران", "الأجنحة المتكسرة", 1),
    "he": (0, "רעב", "קנוט המסון", 18291, 0),
    "tr": (0, "Kesik Bıyık", "Ömer Seyfettin", "Kesik Bıyık", 0),
    "vi": (0, "Tắt đèn", "Ngô Tất Tố", "Tắt đèn", 1),
}
ENGLISH_BOOKS = {"ta", "kn", "ml", "vi", "te", "bg", "lt", "hi", "sr", "hr"}


def log(message):
    print(time.strftime("%H:%M:%S"), message, flush=True)


def download(url, path):
    if not path.exists():
        path.parent.mkdir(parents=True, exist_ok=True)
        address = urllib.parse.quote(url, safe=":/?&=%")
        headers = {"User-Agent": "shelf-screenshots"}
        request = urllib.request.Request(address, headers=headers)
        partial = path.with_suffix(".part")
        with urllib.request.urlopen(request, timeout=300) as response:
            partial.write_bytes(response.read())
        partial.rename(path)
    return path


def catalogue_of(language):
    return "en" if language in ENGLISH_BOOKS else language.split("-")[0]


def catalogue_packs(languages):
    if "SHELF_CATALOGUE" in os.environ:
        return Path(os.environ["SHELF_CATALOGUE"])
    gradle = (ROOT / "app/build.gradle.kts").read_text()
    release = re.search(r'catalogueRelease = "([^"]+)"', gradle)[1]
    base, folder = f"https://dl.shlf.bid/{release}", CACHE / release
    manifest = download(f"{base}/manifest.json", folder / "manifest.json").read_text()
    wanted = {catalogue_of(language) for language in languages}
    segments = [segment for segment in json.loads(manifest)["segments"]
                if segment["language"] in wanted and segment["pack"] in ("core", "ranks")]
    with ThreadPoolExecutor(8) as pool:
        list(pool.map(lambda segment: download(
            f"{base}/{segment['id']}.bin", folder / f"{segment['id']}.bin"), segments))
    return folder


def without_header(page):
    """Wikisource puts a box with links above the text of every page."""
    root = ElementTree.fromstring(page)
    parents = {child: parent for parent in root.iter() for child in parent}
    for element in list(root.iter()):
        text = "".join(element.itertext()).strip()
        if element.tag == f"{XHTML}p" and len(text) >= PARAGRAPH_CHARACTERS:
            break
        is_box = element.get("about") and element.tag in BOXES and element in parents
        if is_box and len(text) < BOX_CHARACTERS:
            parents[element].remove(element)
    return ElementTree.tostring(root)


def strip_headers(path):
    with zipfile.ZipFile(path) as book:
        files = [(item, book.read(item)) for item in book.infolist()]
    with zipfile.ZipFile(path, "w") as book:
        for item, content in files:
            is_text = re.search(r"/c\d+_[^/]*\.xhtml$", item.filename)
            book.writestr(item, without_header(content) if is_text else content)
    return path


def epub(language):
    source = READERS[language][3]
    path = CACHE / "books" / f"{language}.epub"
    if path.exists():
        return path
    if isinstance(source, int):
        return download(f"https://www.gutenberg.org/ebooks/{source}.epub3.images", path)
    return strip_headers(download(
        f"https://ws-export.wmcloud.org/?lang={language}&format=epub-3"
        f"&page={urllib.parse.quote(source)}", path))


def silence():
    path = CACHE / "silence.m4a"
    if not path.exists():
        subprocess.run(["ffmpeg", "-y", "-loglevel", "error", "-f", "lavfi",
                        "-i", "anullsrc=r=8000:cl=mono", "-t", "900",
                        "-c:a", "aac", "-b:a", "8k", path], check=True)
    return path


def catalogue_books(languages, packs):
    requests = {}
    for language in languages:
        *reader, _, chapter = READERS[language]
        requests[language] = dict(
            catalogue=catalogue_of(language), works=list(covers.CLASSICS),
            reader=reader, chapter=chapter, epub=str(epub(language)))
    request, answer = CACHE / "books-request.json", CACHE / "books.json"
    request.write_text(json.dumps(requests))
    arguments = f"{packs} {request} {answer}"
    subprocess.run(["./gradlew", "-q", "screenshotBooks", f"--args={arguments}"],
                   cwd=ROOT, check=True)
    return json.loads(answer.read_text())


def chapter_title(title):
    title = NUMBERING.sub("", title).strip() or title
    if not title.isupper() or re.fullmatch(r"[IVXLC]+\.?", title):
        return title
    words = string.capwords(title.lower()).split()
    return " ".join(word.lower() if index and word.lower() in SMALL_WORDS else word
                    for index, word in enumerate(words))


def is_native(title, language):
    return language not in NATIVE_SCRIPT or any(char >= "\u0370" for char in title)


def painting_of(work, language):
    others = covers.OTHERS
    return covers.CLASSICS.get(work) or others[list(READERS).index(language) % len(others)]


def draw_cover(language, book):
    work, title, author, *_ = book
    path = CACHE / "classics" / f"{language}-{work}.jpg"
    if not path.exists():
        path.parent.mkdir(parents=True, exist_ok=True)
        image = covers.cover(painting_of(work, language), title, author)
        image.resize(COVER_SIZE, Image.LANCZOS).save(path, quality=88)


def photo(author):
    """The portrait of an author, if there is one."""
    path = CACHE / "authors" / f"{author}.avif"
    try:
        return download(f"https://shlf.bid/a/{author}/192.avif", path).name
    except HTTPError:
        return None


def shelves(language, found):
    work, title, author, *_ = READERS[language]
    matched = found["reading"].get("book") or [0, "", "", 0, 0]
    reader = [matched[0] or work or 1, title, author, *matched[3:]]
    books = [book for book in found["books"]
             if book[0] != reader[0] and is_native(book[1], catalogue_of(language))
             and (language, book[0]) not in MISTITLED]
    described = [book for book in books if book[0] in found["described"]]
    return dict(reader=reader, reading=books[:2], want=books[2:2 + WANTED],
                finished=books[2 + WANTED:][:HISTORY], books=books,
                described=(described or books)[0])


def millis(day, hour=21):
    moment = datetime.datetime.combine(day, datetime.time(hour))
    return int(moment.timestamp() * 1000)


def entries(books, today):
    now = millis(today, 9)
    rated = random.Random(7)

    def entry(book, shelf, **more):
        work, title, author, cover, _ = book
        return dict(work=work, shelf=shelf, title=title, author=author,
                    cover=cover or work, **more)

    rows = [entry(book, "Reading", updated=now - index * 2 * DAY,
                  added=now - (index + 8) * DAY, started=now - (index + 2) * 6 * DAY)
            for index, book in enumerate(books["reading"])]
    rows.append(entry(books["reader"], "Reading", updated=now - DAY,
                      added=now - 60 * DAY))
    rows += [entry(book, "Want", updated=now - (index + 3) * DAY,
                   added=now - (index + 3) * DAY)
             for index, book in enumerate(books["want"])]
    start = datetime.date(today.year, 1, 4)
    span, count = (today - start).days - 6, len(books["finished"])
    for index, book in enumerate(reversed(books["finished"])):
        day = millis(start + datetime.timedelta(days=span * (index + 1) // count))
        rows.append(entry(book, "Read", rating=rated.choice([4, 5, 5, 5, 3, 4]),
                          updated=day, finished=day, added=day - 30 * DAY,
                          started=day - rated.randint(4, 18) * DAY))
    return rows


def activity(today):
    pages = random.Random(today.year)
    choices = [0, 0, 12, 18, 24, 31, 38, 45, 52, 66]
    past = range(today.timetuple().tm_yday)
    days = [today - datetime.timedelta(index) for index in past]
    counts = {str(day): pages.randint(DAILY_GOAL + 2, 48) if index < STREAK
              else pages.choice(choices) for index, day in enumerate(days)}
    return {day: count for day, count in counts.items() if count}


def library_state(language, books, theme, today):
    now = millis(today, 9)
    settings = dict(onboarded=True, language=catalogue_of(language), theme=theme,
                    wallpaperColors=False, dailyGoal=DAILY_GOAL, yearlyGoal=HISTORY + 6,
                    supportAsked=True, checkUpdates=False, catalogueUpdates=False,
                    lastCatalogueCheck=now, lastAppCheck=now)
    return dict(entries=entries(books, today), settings=settings)


def reading_state(books, reading, today):
    work, chapter, pages = str(books["reader"][0]), reading["chapter"], 240
    page = max(1, pages * chapter // max(1, len(reading["chapters"])))
    uri = f"file:///data/data/{PACKAGE}/files/audio/screenshots/silence.m4a"
    tracks = [dict(uri=uri, title=chapter_title(title),
                   millis=(14 + (index * 7 + len(title)) % 23) * MINUTE)
              for index, title in enumerate(reading["chapters"])]
    progress = dict(file=f"{work}.epub", section=reading["section"],
                    offset=reading["offset"], page=page, pages=pages)
    highlights = [reading["highlight"]] if "highlight" in reading else []
    audiobook = dict(tracks=tracks, track=chapter, millis=4 * MINUTE + 12_000)
    started = {str(book[0]): dict(file="", page=page, pages=pages)
               for book, page in zip(books["reading"], (148, 61))}
    return dict(progress={work: progress, **started}, activity=activity(today),
                highlights={work: highlights}, audiobooks={work: audiobook},
                listening=[int(work)])


def query_of(book):
    return book[2].split()[-1]


def prepare(language, found, theme):
    """Everything the app starts from, as the folder the instrumentation copies in."""
    today = datetime.date.today()
    books, reading = shelves(language, found), found["reading"]
    folder = CACHE / "sets" / f"{language}-{theme}"
    shutil.rmtree(folder, ignore_errors=True)
    for name in ("datastore", "books", "audio/screenshots"):
        (folder / "files" / name).mkdir(parents=True)
    states = dict(library=library_state(language, books, theme, today),
                  reading=reading_state(books, reading, today))
    for name, state in states.items():
        (folder / f"files/datastore/{name}.json").write_text(json.dumps(state))
    shutil.copy(epub(language), folder / f"files/books/{books['reader'][0]}.epub")
    shutil.copy(silence(), folder / "files/audio/screenshots")
    shown = [books["reader"], *books["books"]]
    with ThreadPoolExecutor(8) as pool:
        photos = dict(pool.map(lambda author: (author, photo(author)),
                               {book[4] for book in shown if book[4]}))
    written = Counter(book[2] for book in books["books"])
    target = next((book for book in books["books"] if written[book[2]] >= PROLIFIC),
                  books["books"][0])
    plan = dict(locale=language, catalogue=catalogue_of(language), year=today.year,
                main=books["reading"][0][1], reader=books["reader"][0],
                book=books["described"][0], query=query_of(target),
                results=[book[1] for book in books["books"] if book[2] == target[2]],
                covers=[dict(work=book[0], number=book[3] or book[0],
                             image=f"{language}-{book[0]}.jpg") for book in shown],
                photos={author: image for author, image in photos.items() if image},
                scenes=[dict(work=book[0], image=f"{edition}-{book[0]}.jpg")
                        for edition in dict.fromkeys((language, "en"))
                        for book in books["books"][:SCANS]],
                whole=language == "en")
    (folder / "plan.json").write_text(json.dumps(plan))
    return folder


def wood():
    width, height = SCREEN
    noise = numpy.random.default_rng(7)
    streaks = Image.fromarray(noise.normal(128, 40, (height // 60, width)).clip(0, 255)
                              .astype("uint8")).resize(SCREEN, Image.BICUBIC)
    grain = numpy.asarray(streaks) / 255 - 0.5
    plank = numpy.arange(width) // 360
    tint = noise.uniform(-0.06, 0.06, plank.max() + 1)[plank]
    y, x = numpy.mgrid[0:height, 0:width] / height
    light = 1.12 - 0.3 * ((x - 0.22) ** 2 + (y - 0.3) ** 2)
    seam = numpy.where(numpy.arange(width) % 360 < 3, 0.55, 1.0)
    shade = (0.95 + 0.22 * grain + tint) * light * seam
    color = numpy.array([178, 128, 84]) * shade[..., None]
    return Image.fromarray(color.clip(0, 255).astype("uint8")).convert("RGBA")


def volume(front):
    width = round(BOOK_HEIGHT * front.width / front.height)
    sheet = Image.new("RGBA", (width + PAGES, BOOK_HEIGHT + PAGES))
    draw = ImageDraw.Draw(sheet)
    draw.rectangle((PAGES, PAGES, width + PAGES, BOOK_HEIGHT + PAGES), fill="#E9E1D0")
    for offset in range(4, PAGES, 4):
        draw.line((width + offset, offset, width + offset, BOOK_HEIGHT + offset),
                  fill="#CFC5B0")
        draw.line((offset, BOOK_HEIGHT + offset, width + offset, BOOK_HEIGHT + offset),
                  fill="#CFC5B0")
    sheet.paste(front.resize((width, BOOK_HEIGHT), Image.LANCZOS), (0, 0))
    return sheet.rotate(4, Image.BICUBIC, expand=True)


def scene(name):
    """A photo of the book on a table, as the camera would see it.

    The scanner reads Latin letters only, so other scripts show an English edition.
    """
    path = CACHE / "tables" / name
    if path.exists():
        return
    table, book = wood(), volume(Image.open(CACHE / "classics" / name))
    left, top = (SCREEN[0] - book.width) // 2, BOOK_CENTER - book.height // 2
    shadow = Image.new("L", SCREEN)
    shadow.paste(book.getchannel("A").point(lambda alpha: alpha * 0.6),
                 (left + 30, top + 40))
    table.paste((25, 12, 0), mask=shadow.filter(ImageFilter.GaussianBlur(28)))
    table.alpha_composite(book, (max(0, left), top))
    path.parent.mkdir(parents=True, exist_ok=True)
    table.convert("RGB").save(path, quality=92)


def scenes(folders):
    plans = [json.loads((folder / "plan.json").read_text()) for folder in folders]
    names = {each["image"] for plan in plans for each in plan["scenes"]}
    with ProcessPoolExecutor() as pool:
        list(pool.map(scene, names))


def create_avd(name):
    folder = AVDS / f"{name}.avd"
    if folder.exists():
        return
    folder.mkdir(parents=True)
    (folder / "config.ini").write_text(AVD_CONFIG)
    (AVDS / f"{name}.ini").write_text(f"path={folder}\ntarget=android-36\n")


def boot(serial):
    """Emulators keep their covers and a snapshot, so later runs start in seconds."""
    if adb("get-state", serial=serial, timeout=10).strip() == b"device":
        return False
    port = serial.removeprefix("emulator-")
    name = f"shelf-screenshots-{port}"
    create_avd(name)
    command = [SDK / "emulator/emulator", "-avd", name, "-port", port, "-no-window",
               "-no-audio", "-no-boot-anim", "-no-metrics", "-gpu", "host"]
    subprocess.Popen(command, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                     start_new_session=True)
    adb("wait-for-device", serial=serial, timeout=300)
    shell("while [ -z $(getprop sys.boot_completed) ]; do sleep 0.3; done",
          serial=serial, timeout=300)
    return True


def has_whole_status_bar(serial):
    """It is too low until the camera cutout changes once."""
    windows = shell("dumpsys window displays", serial=serial)
    heights = re.findall(r"type=statusBars frame=\[0,0\]\[\d+,(\d+)\]", windows)
    return set(map(int, heights)) == {STATUS_BAR - 1}


def set_up(serial, packs, sets):
    started = boot(serial)
    for apk in (APP, TESTS):
        adb("install", "-r", "-g", apk, serial=serial, timeout=300)
    shell(f"rm -rf {INPUT} {OUTPUT}/*; mkdir -p {INPUT}/catalogue", serial=serial)
    catalogues = {catalogue_of(folder.name.rsplit("-", 1)[0]) for folder in sets}
    wanted = [path for kind in ("core", "ranks") for language in catalogues
              for path in packs.glob(f"{language}-{kind}-*.bin")]
    adb("push", "--sync", *wanted, f"{INPUT}/catalogue/", serial=serial)
    adb("push", *(CACHE / name for name in ("tables", "classics", "authors")),
        *sets, INPUT, serial=serial)
    shell("; ".join([
        "settings put global window_animation_scale 0",
        "settings put global transition_animation_scale 0",
        "settings put global animator_duration_scale 0",
        "settings put global hide_error_dialogs 1",
        "svc wifi disable", "svc data disable",
        "cmd overlay enable-exclusive --category "
        "com.android.internal.systemui.navbar.gestural",
    ]), serial=serial)
    while not has_whole_status_bar(serial):
        shell("; ".join([
            f"cmd overlay disable {CAMERA}", f"cmd overlay enable {OTHER_CAMERA}",
            "sleep 4",
            f"cmd overlay disable {OTHER_CAMERA}", f"cmd overlay enable {CAMERA}",
            "sleep 4",
        ]), serial=serial)
    return started


def demo_mode(serial):
    shell("; ".join([
        "settings put global sysui_demo_allowed 1", f"{DEMO} exit", "sleep 1",
        f"{DEMO} enter",
        f"{DEMO} clock -e hhmm 0941",
        f"{DEMO} battery -e level 100 -e plugged false",
        f"{DEMO} network -e wifi show -e level 4 -e fully true",
        f"{DEMO} network -e mobile hide", f"{DEMO} notifications -e visible false",
    ]), serial=serial)


def instrument(serial, name, *more):
    demo_mode(serial)
    runner = f"{PACKAGE}.test/{PACKAGE}.Screenshots"
    return shell("am", "instrument", "-w", "-e", "set", name, *more, runner,
                 serial=serial, timeout=180)


def is_empty(path):
    """Whether too many of the bands from top to bottom hold a single color."""
    pixels = numpy.frombuffer(path.read_bytes(), "uint8").reshape(*SCREEN[::-1], 4)
    bands = numpy.array_split(pixels[STATUS_BAR:VISIBLE_HEIGHT, :, 1], BANDS)
    return sum(band.std() < 3 for band in bands) >= EMPTY_BANDS


def capture(serial, folder):
    started = time.monotonic()
    report = instrument(serial, folder.name)
    target = CACHE / "raw" / folder.name
    shutil.rmtree(target, ignore_errors=True)
    target.parent.mkdir(exist_ok=True)
    adb("pull", f"{OUTPUT}/{folder.name}", target, serial=serial)
    shell("rm", "-rf", f"{OUTPUT}/{folder.name}", serial=serial)
    failure = re.search(r"failure=(.*)", report)
    shots = [path for path in target.glob("*.rgba") if path.stem in SCREENS]
    shot, empty = len(shots), [path.stem for path in shots if is_empty(path)]
    seconds = time.monotonic() - started
    log(f"{folder.name}: {shot} pages in {seconds:.1f} s"
        + (f", FAILED {failure[1][:600]}" if failure else "")
        + (f", EMPTY {', '.join(empty)}" if empty else ""))
    if shot < len(SCREENS) and not failure:
        log(report[-600:])
    return shot == len(SCREENS) and not empty


def without_band(screen, title_top):
    empty = title_top - SHEET_MARGIN - SCENE_BOTTOM
    band = max(0, min(title_top - SHEET_TITLE_TARGET, empty))
    joined = Image.new(screen.mode, (screen.width, screen.height - band))
    joined.paste(screen.crop((0, 0, screen.width, SCENE_BOTTOM)))
    joined.paste(screen.crop((0, SCENE_BOTTOM + band, *screen.size)), (0, SCENE_BOTTOM))
    return joined


def output_folder(name):
    language, theme = name.rsplit("-", 1)
    if theme == "Dark":
        return ASSETS / "dark"
    folder = {"en": "en-US", **store_folders()}[language]
    return FASTLANE / folder / "images/phoneScreenshots"


def plain(source, page, theme):
    """The bare screen, for the websites."""
    whole = source / f"{page}_whole.rgba"
    pixels = (whole if whole.exists() else source / f"{page}.rgba").read_bytes()
    target = ASSETS / "plain" / theme
    target.mkdir(parents=True, exist_ok=True)
    Image.frombytes("RGBA", SCREEN, pixels).convert("RGB").save(
        target / f"{page}.jpg", quality=90, optimize=True)


def strip(images, gap, radius, target):
    """Rounded pictures side by side."""
    width = sum(image.width for image in images) + gap * (len(images) - 1)
    canvas, left = Image.new("RGBA", (width, images[0].height)), 0
    for image in images:
        canvas.paste(image, (left, 0), tiles.rounded_mask(image.size, radius))
        left += image.width + gap
    canvas.save(target, optimize=True)


def draw_strips():
    """The year in books and the widgets, for the README and the website."""
    def shot(name):
        pixels = (CACHE / "raw/en-Light" / f"{name}.rgba").read_bytes()
        return Image.frombytes("RGBA", SCREEN, pixels).convert("RGB")

    slides = [shot(f"year_{index}").crop(YEAR_AREA).resize(YEAR_SIZE, Image.LANCZOS)
              for index in range(10)]
    strip(slides, 24, 40, ASSETS.parent / "wrapped.png")
    widgets = [shot(f"widget_{index}").crop(
        (0, WIDGET_TOP, width, WIDGET_TOP + WIDGET_HEIGHT))
        for index, width in enumerate(WIDGET_WIDTHS)]
    strip(widgets, 32, 73, ASSETS.parent / "widgets.png")


def draw(name, index):
    language, theme = name.rsplit("-", 1)
    headlines = read_headlines("en") | read_headlines(language)
    source, page = CACHE / "raw" / name, SCREENS[index]
    pixels = (source / f"{page}.rgba").read_bytes()
    screen = Image.frombytes("RGBA", SCREEN, pixels).convert("RGB")
    if language == "en":
        plain(source, page, theme.lower())
    if page == "8_scan":
        screen = without_band(screen, int((source / "8_scan.txt").read_text()))
    size = tiles.headline_size(tuple(headlines.values()))
    tile = tiles.compose(screen, index, headlines[f"headline_{page[2:]}"], size,
                         theme == "Dark")
    target = output_folder(name)
    tile.save(target / f"{page}.jpg", quality=90, optimize=True)


def run(sets, packs, workers, keep):
    waiting, failed = SimpleQueue(), []
    for folder in sets:
        waiting.put(folder)
    drawing = []

    def work(serial, painters):
        started = set_up(serial, packs, sets)
        log(f"{serial} is ready")
        try:
            while True:
                folder = waiting.get_nowait()
                if not (capture(serial, folder) or capture(serial, folder)):
                    failed.append(folder.name)
                    continue
                output = output_folder(folder.name)
                shutil.rmtree(output, ignore_errors=True)
                output.mkdir(parents=True)
                drawing.extend(painters.submit(draw, folder.name, index)
                               for index in range(len(SCREENS)))
                if folder.name == "en-Light":
                    drawing.append(painters.submit(draw_strips))
        except Empty:
            if started and not keep:
                adb("emu", "kill", serial=serial)

    serials = [f"emulator-{5560 + 2 * index}" for index in range(workers)]
    painters = ProcessPoolExecutor(max(2, os.cpu_count() - 4 * workers))
    with painters, ThreadPoolExecutor(workers) as pool:
        for future in [pool.submit(work, serial, painters) for serial in serials]:
            future.result()
        for future in drawing:
            future.result()
    if failed:
        raise SystemExit(f"failed: {', '.join(failed)}")


def build(*tasks):
    subprocess.run(["./gradlew", "-q", *tasks], cwd=ROOT, check=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--locales", nargs="+", choices=READERS, default=list(READERS))
    parser.add_argument("--dark", action="store_true", help="only the dark English set")
    parser.add_argument("--draw", action="store_true", help="only redraw the tiles")
    parser.add_argument("--workers", type=int, default=2, help="emulators at once")
    parser.add_argument("--keep", action="store_true", help="leave the emulators running")
    arguments = parser.parse_args()
    started = time.monotonic()
    names = [] if arguments.dark else [f"{each}-Light" for each in arguments.locales]
    if arguments.dark or "en" in arguments.locales:
        names.append("en-Dark")
    if arguments.draw:
        with ProcessPoolExecutor() as pool:
            list(pool.map(draw, *zip(*[(name, index) for name in names
                                       for index in range(len(SCREENS))])))
        return log(f"drawn in {time.monotonic() - started:.0f} s")

    CACHE.mkdir(parents=True, exist_ok=True)
    languages = list(dict.fromkeys(["en", *(name.rsplit("-", 1)[0] for name in names)]))
    packs = catalogue_packs(languages)
    build("assembleGithubDebug", "assembleGithubDebugAndroidTest")
    found = catalogue_books(languages, packs)
    with ProcessPoolExecutor() as pool:
        for language in languages:
            books = shelves(language, found[language])
            for book in (books["reader"], *books["books"]):
                pool.submit(draw_cover, language, book)
    sets = [prepare(language, found[language], theme)
            for language, theme in (name.rsplit("-", 1) for name in names)]
    scenes(sets)
    log(f"prepared {len(sets)} sets")
    run(sets, packs, min(arguments.workers, len(sets)), arguments.keep)
    log(f"done in {time.monotonic() - started:.0f} s")


if __name__ == "__main__":
    main()
