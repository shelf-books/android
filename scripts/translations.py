#!/usr/bin/env python3
# Copyright the Shelf contributors
# SPDX-License-Identifier: MIT

"""Texts for shlf.bid/translate, and what was translated there.

translations.py export OUT.json   all texts of the app and its store page
translations.py apply             write the accepted translations of shlf.bid
"""
import html
import json
import re
import sys
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
RESOURCES = ROOT / "app/src/main/res"
HEADLINES = ROOT / "app/src/androidTest/res"
ANDROID_CODES = {"he": "iw"}
STORE = ROOT / "app/fastlane/metadata/android"
ACCEPTED = "https://shlf.bid/translations/android/accepted"
STORE_LIMITS = {"short_description": 80, "full_description": 4000}
CHANGELOG_LIMIT = 500
QUANTITIES = {"zero", "one", "two", "few", "many"}
STRING = re.compile(
    r'    <string name="(\w+)">(.*)</string>\n'
    r'|    <plurals name="(\w+)">\n((?:        <item .*\n)+)    </plurals>\n'
)
ITEM = re.compile(r'<item quantity="(\w+)">(.*)</item>')


def decode(text):
    unescape = lambda match: "\n" if match[1] == "n" else match[1]
    return re.sub(r"\\(.)", unescape, html.unescape(text))


def encode(text):
    for plain, escaped in [("\\", "\\\\"), ("&", "&amp;"), ("<", "&lt;"),
                           ("'", "\\'"), ('"', '\\"'), ("\n", "\\n")]:
        text = text.replace(plain, escaped)
    return text


def strings_file(language, resources=RESOURCES):
    code = ANDROID_CODES.get(language, language).replace("-", "-r")
    folder = "values" if language == "en" else f"values-{code}"
    return resources / folder / "strings.xml"


def read_strings(language, resources=RESOURCES):
    file = strings_file(language, resources)
    texts = {}
    for name, text, plural, items in STRING.findall(
        file.read_text() if file.exists() else ""
    ):
        if name:
            texts[name] = decode(text)
        for quantity, form in ITEM.findall(items):
            texts[f"{plural}#{quantity}"] = decode(form)
    return texts


def write_strings(language, changes, resources=RESOURCES):
    file = strings_file(language, resources)
    plurals = {}
    entries = {}
    for key, text in changes.items():
        name, _, quantity = key.partition("#")
        if quantity:
            plurals.setdefault(name, {})[quantity] = encode(text)
        else:
            entries[name] = f'    <string name="{name}">{encode(text)}</string>\n'
    for name, forms in plurals.items():
        items = "".join(f'        <item quantity="{quantity}">{text}</item>\n'
                        for quantity, text in forms.items())
        entries[name] = f'    <plurals name="{name}">\n{items}    </plurals>\n'
    content = file.read_text()
    content = STRING.sub(lambda match: entries.pop(match[1] or match[3], match[0]),
                         content)
    added = "".join(entries.values())
    file.write_text(content.replace("</resources>", f"{added}</resources>"))


def app_languages():
    names = {code: language for language, code in ANDROID_CODES.items()}
    codes = [file.parent.name.removeprefix("values-").replace("-r", "-")
             for file in RESOURCES.glob("values-*/strings.xml")]
    return {names.get(code, code) for code in codes}


def store_folders():
    """The store names some languages with a region the app does not use."""
    known = app_languages()
    folders = [folder.name for folder in STORE.iterdir() if folder.name != "en-US"]
    return {name if name in known else name.split("-")[0]: name for name in folders}


def store_files():
    changelogs = (STORE / "en-US/changelogs").glob("*.txt")
    newest = max(changelogs, key=lambda file: int(file.stem))
    return [*STORE_LIMITS, f"changelogs/{newest.stem}"]


def read_store(folder):
    files = {name: STORE / folder / f"{name}.txt" for name in store_files()}
    return {f"store/{name}": file.read_text().strip()
            for name, file in files.items() if file.exists()}


def read_headlines(language):
    """The texts on the store screenshots."""
    return read_strings(language, HEADLINES)


def texts_of(language, folders):
    base = language.split("-")[0]
    store = read_store(folders[language]) if language in folders else {}
    return {**read_strings(base), **read_strings(language),
            **read_headlines(base), **read_headlines(language), **store}


def export(output):
    source = {**read_store("en-US"), **read_strings("en"), **read_headlines("en")}
    folders = store_folders()
    texts = []
    for key, text in source.items():
        limit = STORE_LIMITS.get(key.removeprefix("store/"), CHANGELOG_LIMIT)
        is_store = key.startswith("store/")
        texts.append({"key": key, "text": text} | ({"limit": limit} if is_store else {}))
    languages = {language: texts_of(language, folders)
                 for language in sorted(app_languages() | folders.keys())}
    data = {"texts": texts, "languages": languages}
    Path(output).write_text(json.dumps(data, ensure_ascii=False, sort_keys=True))


def is_in_use(key, known):
    """Plural forms English lacks, like `books#few`, belong to `books#other`."""
    name, _, quantity = key.partition("#")
    return key in known or quantity in QUANTITIES and f"{name}#other" in known


def apply():
    request = urllib.request.Request(ACCEPTED, headers={"User-Agent": "Shelf"})
    with urllib.request.urlopen(request) as response:
        accepted = json.load(response)
    folders = store_folders()
    headlines = read_headlines("en")
    known = {*read_store("en-US"), *read_strings("en"), *headlines}
    for language, texts in accepted.items():
        current = texts_of(language, folders)
        new = {key: text for key, text in texts.items()
               if is_in_use(key, known) and current.get(key) != text}
        strings = {key: text for key, text in new.items()
                   if not key.startswith("store/")}
        is_known = language in app_languages()
        if strings and is_known:
            plurals = {key.split("#")[0] for key in strings if "#" in key}
            forms = {key: text for key, text in current.items()
                     if "#" in key and key.split("#")[0] in plurals}
            shown = {key: strings.pop(key) for key in headlines if key in strings}
            write_strings(language, forms | strings)
            write_strings(language, shown, HEADLINES)
        for key in new.keys() - strings.keys():
            folder = STORE / folders.get(language, language)
            file = folder / f"{key.removeprefix('store/')}.txt"
            file.parent.mkdir(parents=True, exist_ok=True)
            file.write_text(f"{new[key]}\n")
        note = "" if is_known else ", app texts left out: not a language of the app yet"
        print(f"{language}: {len(new)} new texts{note}")


if __name__ == "__main__":
    match sys.argv[1:]:
        case ["export", output]:
            export(output)
        case ["apply"]:
            apply()
        case _:
            sys.exit(__doc__)
