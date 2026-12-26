# Copyright the Shelf contributors
# SPDX-License-Identifier: MIT

"""Convert OpenAI's Whisper tiny to the GGUF that app/src/main/cpp/whisper.c reads.

uv run --with gguf --with numpy -- python -I convert_whisper.py OUT

Sources are cached in ~/.cache/shelf-voices/whisper. Large 2D weights become Q8_0, other
matrices F16, vectors F32. The convolutions are stored as matrices over their window of
frames, so the engine runs them like every other matrix. Mel filters, alignment heads,
vocabulary and licence are embedded.
"""

import hashlib
import json
import sys
from pathlib import Path

import gguf
import numpy as np

sys.path.insert(0, str(Path(__file__).parent))
from convert_pocket import add, fetch, read_safetensors  # noqa: E402
from manifest import WHISPER, WHISPER_FILE, WHISPER_REVISION  # noqa: E402

CACHE = Path.home() / ".cache/shelf-voices/whisper" / WHISPER_REVISION
LICENCE = "https://raw.githubusercontent.com/openai/whisper/v20250625/LICENSE"
CONTROL = 3
NORMAL = 1
TIMESTAMPS = 1501


def source(name):
    url = f"https://huggingface.co/{WHISPER}/resolve/{WHISPER_REVISION}/{name}"
    return fetch(url, CACHE / name)


def vocabulary():
    words = json.loads(source("vocab.json"))
    special = json.loads(source("added_tokens.json"))
    names = sorted(words | special, key=(words | special).get)
    names += [f"<|{index * 0.02:.2f}|>" for index in range(TIMESTAMPS)]
    return names, [NORMAL if name in words else CONTROL for name in names]


def main():
    output = Path(sys.argv[1]) / WHISPER_FILE
    output.parent.mkdir(parents=True, exist_ok=True)
    writer = gguf.GGUFWriter(output, "whisper")
    writer.add_name("Whisper tiny")
    writer.add_string("general.license", "MIT")
    writer.add_string("general.license.text", fetch(LICENCE, CACHE / "LICENSE").decode())
    writer.add_string(
        "general.source.url", f"https://huggingface.co/{WHISPER}/tree/{WHISPER_REVISION}"
    )
    writer.add_string(
        "general.description",
        "Whisper tiny by OpenAI (MIT). Converted by Shelf: weights quantized to Q8_0/F16.",
    )
    names, types = vocabulary()
    writer.add_array("tokenizer.ggml.tokens", names)
    writer.add_array("tokenizer.ggml.token_type", types)

    heads = json.loads(source("generation_config.json"))["alignment_heads"]
    add(writer, "alignment_heads", np.array(heads))
    filters = json.loads(source("preprocessor_config.json"))["mel_filters"]
    add(writer, "mel_filters", np.array(filters))
    for name, array in read_safetensors(source("model.safetensors")):
        if array.ndim == 3:
            array = array.transpose(0, 2, 1).reshape(len(array), -1)
        if "embed_positions" in name:
            array = array.astype(np.float16)
            writer.add_tensor(name.removeprefix("model."), array)
            continue
        add(writer, name.removeprefix("model."), array)
    writer.write_header_to_file()
    writer.write_kv_data_to_file()
    writer.write_tensors_to_file()
    writer.close()
    digest = hashlib.sha256(output.read_bytes()).hexdigest()
    Path(f"{output}.sha256").write_text(f"{digest}  {output.name}\n")
    print(f"{output.name} {output.stat().st_size / 1e6:.1f} MB {digest[:12]}")


if __name__ == "__main__":
    main()
