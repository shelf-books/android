# Copyright the Shelf contributors
# SPDX-License-Identifier: MIT

"""Writes the smallest model app/src/main/cpp/translator.c accepts, to start fuzzing from."""

import struct
import sys

WIDTH, HIDDEN, VOCABULARY = 32, 1536, 8
FLOAT, QUANTIZED = 0, 8


def tensor(name, kind, *shape):
    encoded = name.encode()
    sizes = struct.pack(f"<{len(shape)}Q", *shape)
    return (
        struct.pack("<Q", len(encoded)) + encoded
        + struct.pack("<I", len(shape)) + sizes
        + struct.pack("<IQ", kind, 0)
    )


def linear(name, columns=WIDTH, rows=WIDTH):
    return [tensor(f"{name}.weight", QUANTIZED, columns, rows)]


def norm(name):
    return [tensor(f"{name}.norm.{part}", FLOAT, WIDTH) for part in ("weight", "bias")]


def attention(name):
    parts = ("query", "key", "value", "output")
    return [each for part in parts for each in linear(f"{name}.{part}")] + norm(name)


def feed_forward(name):
    return linear(f"{name}.up", WIDTH, HIDDEN) + linear(f"{name}.down", HIDDEN, WIDTH) + norm(name)


tensors = (
    linear("target", WIDTH, VOCABULARY)
    + attention("encoder.0.self") + feed_forward("encoder.0.ffn")
    + linear("decoder.0.state.candidate") + linear("decoder.0.state.forget")
    + norm("decoder.0.state")
    + attention("decoder.0.cross") + feed_forward("decoder.0.ffn")
)
with open(sys.argv[1], "wb") as file:
    file.write(b"GGUF" + struct.pack("<IQQ", 3, len(tensors), 0) + b"".join(tensors))
