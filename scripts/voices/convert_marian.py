# Copyright the Shelf contributors
# SPDX-License-Identifier: MIT

"""Convert Firefox translation models to the GGUF that app/src/main/cpp/translator.c reads
and list them in voices.json.

uv run --with gguf --with numpy --with sentencepiece --with protobuf -- \
    python -I convert_marian.py voices.json OUT

Sources are cached in ~/.cache/shelf-voices/firefox. The 8 bit weights keep their values:
Marian stores one scale per matrix, Q8_0 repeats it for every block. Marian already keeps
matrices with one row per output, although their shape says otherwise. Vocabulary, licence
and the characters a model writes differently than NFKC (Serbian becomes Latin) are embedded.
"""

import gzip
import hashlib
import json
import re
import struct
import sys
import unicodedata
from concurrent.futures import ProcessPoolExecutor
from pathlib import Path

import gguf
import numpy as np
from sentencepiece import SentencePieceProcessor, sentencepiece_model_pb2

sys.path.insert(0, str(Path(__file__).parent))
from convert_pocket import fetch  # noqa: E402
from manifest import RUNTIME_RAM  # noqa: E402

FIREFOX = (
    "https://storage.googleapis.com/moz-fx-translations-data--303e-prod-translations-data"
)
VERSION = "2026-12"
DOWNLOAD = f"https://dl.shlf.bid/voices-{VERSION}"
SAME_AS_NORWEGIAN = {"en-nb", "nb-en"}
CACHE = Path.home() / ".cache/shelf-voices/firefox"
LICENCE = "https://raw.githubusercontent.com/mozilla/translations/main/LICENSE"
INT8 = 0x4101
FLOAT = 0x404
EXPECTED = {
    "type": "transformer",
    "dec-cell": "ssru",
    "transformer-decoder-autoreg": "rnn",
    "transformer-heads": "8",
    "transformer-ffn-depth": "2",
    "transformer-ffn-activation": "relu",
    "transformer-preprocess": '""',
    "transformer-postprocess": "dan",
    "transformer-postprocess-top": '""',
    "transformer-tied-layers": "[]",
    "transformer-train-position-embeddings": "false",
}
PARTS = {
    "self": "self",
    "context": "cross",
    "rnn": "state",
    "ffn": "ffn",
}
LINEARS = {
    "self": {"q": "query", "k": "key", "v": "value", "o": "output"},
    "context": {"q": "query", "k": "key", "v": "value", "o": "output"},
    "rnn": {"": "candidate", "f": "forget"},
    "ffn": {"1": "up", "2": "down"},
}
LAYER = re.compile(r"(encoder|decoder)_l(\d+)_(self|context|rnn|ffn)_(.+)")
NORM = re.compile(r"(?:Wo|ffn)_ln_(scale|bias)")


def released(models):
    for pair, versions in models.items():
        statuses = {version["releaseStatus"] for version in versions}
        status = "Release Android" if "Release Android" in statuses else "Release"
        choices = [version for version in versions if version["releaseStatus"] == status]
        if choices and pair not in SAME_AS_NORWEGIAN:
            yield pair, max(choices, key=lambda it: it["modelStatistics"]["parameters"])


def read_marian(data):
    _, count = struct.unpack_from("<QQ", data)
    headers = [struct.unpack_from("<4Q", data, 16 + 32 * index) for index in range(count)]
    at = 16 + 32 * count
    names, shapes = [], []
    for length, *_ in headers:
        names.append(data[at : at + length - 1].decode())
        at += length
    for _, _, dimensions, _ in headers:
        shapes.append(struct.unpack_from(f"<{dimensions}i", data, at))
        at += 4 * dimensions
    at += 8 + struct.unpack_from("<Q", data, at)[0]
    for name, shape, (_, kind, _, size) in zip(names, shapes, headers):
        yield name, kind, shape, data[at : at + size]
        at += size


def renamed(name):
    embedding = {"Wemb": "target.weight", "decoder_Wemb": "target.weight"}
    embedding |= {"encoder_Wemb": "source.weight", "decoder_ff_logit_out_b": "target.bias"}
    if name in embedding:
        return embedding[name]
    stack, layer, part, rest = LAYER.fullmatch(name).groups()
    prefix = f"{stack}.{int(layer) - 1}.{PARTS[part]}"
    norm = NORM.search(rest)
    if norm:
        return f"{prefix}.norm.{'weight' if norm[1] == 'scale' else 'bias'}"
    kind = "weight" if rest[0] == "W" else "bias"
    return f"{prefix}.{LINEARS[part][rest[1:]]}.{kind}"


def quantized(rows, columns, data):
    (multiplier,) = struct.unpack_from("<f", data, rows * columns)
    blocks = np.frombuffer(data, np.int8, rows * columns).reshape(rows, -1, 32)
    scale = np.full((*blocks.shape[:2], 1), 1 / multiplier, np.float16).view(np.uint8)
    scale = scale.reshape(*blocks.shape[:2], 2)
    joined = np.concatenate([scale, blocks.view(np.uint8)], axis=2)
    return joined.reshape(rows, -1)


def vocabulary(data):
    model = sentencepiece_model_pb2.ModelProto()
    model.ParseFromString(data)
    assert model.trainer_spec.model_type == 1 and not model.trainer_spec.eos_id
    pieces = model.pieces
    return [[piece.piece for piece in pieces], [piece.score for piece in pieces]]


def replacements(data):
    processor = SentencePieceProcessor(model_proto=data)
    for character in map(chr, [*range(1, 0xD800), *range(0xE000, 0x10000)]):
        text = processor.normalize(f"a{character}b").replace("▁", " ").strip()
        composed = unicodedata.normalize("NFKC", f"a{character}b")
        stable = unicodedata.normalize("NFKC", text) == text
        if text != composed and stable and not character.isspace():
            yield character, text[1:-1]


def check_architecture(data):
    config = dict(re.findall(r"^([\w-]+): (.*)$", data.decode(), re.MULTILINE))
    wrong = {key: config.get(key) for key, value in EXPECTED.items()
             if config.get(key) != value}
    if wrong:
        raise ValueError(f"unsupported architecture: {wrong}")


def add_weights(writer, data):
    q8 = gguf.GGMLQuantizationType.Q8_0
    for name, kind, shape, body in read_marian(data):
        if name == "special:model.yml":
            check_architecture(body.rstrip(b"\0"))
        elif "QuantMultA" in name:
            continue
        elif kind == INT8:
            rows, columns = shape if name.endswith("Wemb") else reversed(shape)
            writer.add_tensor(renamed(name), quantized(rows, columns, body), raw_dtype=q8)
        elif kind == FLOAT:
            values = np.frombuffer(body, np.float32, int(np.prod(shape)))
            writer.add_tensor(renamed(name), values)
        else:
            raise ValueError(f"{name} has the unknown type {kind:#x}")


def convert(pair, version, folder):
    files = version["files"]

    def source(kind):
        target = CACHE / Path(files[kind]["path"]).name
        return gzip.decompress(fetch(f"{FIREFOX}/{files[kind]['path']}", target))

    output = folder / f"shelf-translator-{pair.replace('_', '-')}-q8_0.gguf"
    writer = gguf.GGUFWriter(output, "marian")
    writer.add_name(f"Firefox Translations {pair}")
    writer.add_string("general.license", "MPL-2.0")
    writer.add_string("general.license.text", (CACHE / "LICENSE").read_text())
    writer.add_string("general.source.url", f"{FIREFOX}/{files['model']['path']}")
    writer.add_string(
        "general.description",
        "Firefox Translations by Mozilla (MPL 2.0). Converted to GGUF by Shelf.",
    )
    model = source("model")
    if hashlib.sha256(model).hexdigest() != files["model"]["uncompressedHash"]:
        raise ValueError(f"{pair}: checksum mismatch")
    names = {"source": "srcVocab", "target": "trgVocab"}
    if "vocab" in files:
        names = {"source": "vocab"}
    for side, kind in names.items():
        tokens, scores = vocabulary(source(kind))
        writer.add_array(f"{side}.tokens", tokens)
        writer.add_array(f"{side}.scores", scores)
    changed = dict(replacements(source(names["source"])))
    writer.add_array("source.characters", list(changed))
    writer.add_array("source.replacements", list(changed.values()))
    add_weights(writer, model)
    writer.write_header_to_file()
    writer.write_kv_data_to_file()
    writer.write_tensors_to_file()
    writer.close()
    return entry(pair, version, output)


def entry(pair, version, output):
    source, target = (language.replace("_h", "-H") for language in pair.split("-"))
    data = output.read_bytes()
    file = {"name": output.name, "url": f"{DOWNLOAD}/{output.name}", "size": len(data)}
    return {
        "id": f"translator-{source}-{target}",
        "kind": "translator",
        "version": VERSION,
        "licence": "MPL-2.0",
        "language": source,
        "target": target,
        "attribution": "Firefox Translations by Mozilla, MPL 2.0; converted to GGUF by Shelf",
        "source": f"{FIREFOX}/{version['files']['model']['path']}",
        "ram": len(data) + RUNTIME_RAM,
        "files": [file | {"sha256": hashlib.sha256(data).hexdigest()}],
    }


def main():
    manifest, folder = map(Path, sys.argv[1:3])
    folder.mkdir(parents=True, exist_ok=True)
    fetch(LICENCE, CACHE / "LICENSE")
    models = json.loads(fetch(f"{FIREFOX}/db/models.json", CACHE / "models.json"))["models"]
    pairs = list(released(models))
    with ProcessPoolExecutor(6) as pool:
        jobs = [pool.submit(convert, *pair, folder) for pair in pairs]
        entries = [job.result() for job in jobs]

    listed = json.loads(manifest.read_text())
    others = [model for model in listed["models"] if model["kind"] != "translator"]
    listed["models"] = others + entries
    manifest.write_text(json.dumps(listed, indent=1) + "\n")
    size = sum(model["files"][0]["size"] for model in entries)
    print(f"{len(entries)} translators, {size / 1e9:.2f} GB")


if __name__ == "__main__":
    main()
