# Copyright the Shelf contributors
# SPDX-License-Identifier: MIT

"""Build Wiktionary dictionaries and add them to voices.json.

python dictionary.py voices.json OUT_FOLDER

Each language comes from its own Wiktionary edition as extracted by Wiktextract
(kaikki.org, CC BY-SA 4.0) and is written as an uncompressed StarDict pair whose index
is sorted the way the app searches it. Upload OUT_FOLDER's files to the release.
"""

import gzip
import hashlib
import html
import json
import sys
import urllib.request
from collections import defaultdict
from pathlib import Path

from manifest import DOWNLOAD

KAIKKI = "https://kaikki.org/dictionary"
LANGUAGES = ["de", "en", "es", "fr", "it", "nl", "pt"]
MAX_SENSES = 8
BASE_PARTS = 2
BASE_SENSES = 4
VERSION = "2026-12"


def source(language):
    if language == "en":
        return f"{KAIKKI}/raw-wiktextract-data.jsonl.gz"
    return f"{KAIKKI}/downloads/{language}/{language}-extract.jsonl.gz"


def entries(language):
    request = urllib.request.Request(source(language), headers={"User-Agent": "Shelf"})
    with urllib.request.urlopen(request, timeout=60) as response:
        for line in gzip.open(response, "rt", encoding="utf-8"):
            entry = json.loads(line)
            if entry.get("lang_code") == language and "word" in entry:
                yield entry


def gloss(sense):
    return sense["glosses"][-1] if sense.get("glosses") else None


def base_word(sense):
    links = sense.get("form_of") or sense.get("alt_of") or []
    return links[0].get("word") if links else None


def pronunciation(entry):
    sounds = entry.get("sounds", [])
    return next((sound["ipa"] for sound in sounds if "ipa" in sound), None)


def part(entry):
    senses = [sense for sense in entry.get("senses", []) if gloss(sense)][:MAX_SENSES]
    if not senses:
        return None
    return {
        "pos": entry.get("pos_title") or entry.get("pos", ""),
        "proper": entry.get("pos") == "name",
        "ipa": pronunciation(entry),
        "glosses": list(dict.fromkeys(gloss(sense) for sense in senses)),
        "bases": [word for sense in senses if (word := base_word(sense))],
    }


def senses_html(part):
    numbered = enumerate(part["glosses"], 1)
    lines = [f"{number}. {html.escape(text)}" for number, text in numbered]
    return f"<b>{html.escape(part['pos'])}</b><br>" + "<br>".join(lines)


def meaning(word, words):
    parts = [
        part
        for part in words.get(word, [])
        if not part["proper"] and len(part["bases"]) < len(part["glosses"])
    ][:BASE_PARTS]
    if not parts:
        return None
    shortened = [part | {"glosses": part["glosses"][:BASE_SENSES]} for part in parts]
    blocks = [senses_html(part) for part in shortened]
    return f"<b><i>{html.escape(word)}</i></b><br>" + "<br><br>".join(blocks)


def render(word, parts, words):
    ordered = sorted(parts, key=lambda part: part["proper"])
    ipa = next((part["ipa"] for part in ordered if part["ipa"]), None)
    blocks = [senses_html(part) for part in ordered]
    linked = [base for part in ordered for base in part["bases"] if base != word]
    bases = dict.fromkeys(linked)
    blocks += [text for base in bases if (text := meaning(base, words))]
    heading = f"<i>{html.escape(ipa)}</i><br><br>" if ipa else ""
    return heading + "<br><br>".join(blocks)


def folded(word):
    return bytes(byte + 32 if 65 <= byte <= 90 else byte for byte in word.encode())


def collect(language):
    words = defaultdict(list)
    for entry in entries(language):
        word = entry["word"].strip()
        if word and "\0" not in word and (found := part(entry)):
            words[word].append(found)
    merged = defaultdict(list)
    for word in sorted(words, key=lambda word: word != word.lower()):
        merged[folded(word)].append(render(word, words[word], words))
    return merged


def write(language, folder):
    name = f"shelf-dictionary-{language}-{VERSION}"
    index = bytearray()
    offset = 0
    with open(folder / f"{name}.dict", "wb") as definitions:
        for key, texts in sorted(collect(language).items()):
            body = "<br><br>".join(dict.fromkeys(texts)).encode()
            definitions.write(body)
            index += key + b"\0"
            index += offset.to_bytes(4, "big") + len(body).to_bytes(4, "big")
            offset += len(body)
    if offset >= 2**32:
        sys.exit(f"{name}: definitions exceed 32-bit offsets")
    (folder / f"{name}.idx").write_bytes(index)
    return [folder / f"{name}.idx", folder / f"{name}.dict"]


def model(language, paths):
    files = [
        {
            "name": path.name,
            "url": f"{DOWNLOAD}/{path.name}",
            "size": path.stat().st_size,
            "sha256": hashlib.sha256(path.read_bytes()).hexdigest(),
        }
        for path in paths
    ]
    return {
        "id": f"dictionary-{language}",
        "kind": "dictionary",
        "version": VERSION,
        "licence": "CC-BY-SA-4.0",
        "language": language,
        "attribution": f"Wiktionary ({language}), CC BY-SA 4.0; extracted by Wiktextract "
        "(kaikki.org)",
        "source": source(language),
        "files": files,
    }


def main():
    manifest_path, folder = Path(sys.argv[1]), Path(sys.argv[2])
    folder.mkdir(parents=True, exist_ok=True)
    manifest = json.loads(manifest_path.read_text())
    built = {}
    for language in LANGUAGES:
        built[language] = model(language, write(language, folder))
        size = sum(file["size"] for file in built[language]["files"]) / 1e6
        print(f"dictionary-{language} {size:8.0f} MB")
    kept = [entry for entry in manifest["models"] if entry["kind"] != "dictionary"]
    manifest["models"] = kept + list(built.values())
    manifest_path.write_text(json.dumps(manifest, indent=1) + "\n")


if __name__ == "__main__":
    main()
