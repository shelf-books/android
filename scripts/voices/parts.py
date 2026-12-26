# Copyright the Shelf contributors
# SPDX-License-Identifier: MIT

"""Point voices.json at a download folder that holds files of at most 256 MiB.

python -I parts.py voices.json SHA256SUMS https://dl.shlf.bid/voices-2026-12

SHA256SUMS lists the folder: whole files, and larger ones as <name>.000, <name>.001, …
Every file of voices.json found there gets the folder's URL; a split one also its parts,
which the app downloads, checks and joins (data/Models.kt).
"""

import json
import sys

PART_BYTES = 256 * 1024 * 1024


def main():
    manifest_path, sums_path, base = sys.argv[1:]
    sums = {}
    for line in open(sums_path):
        digest, name = line.split()
        sums[name] = digest
    manifest = json.load(open(manifest_path))
    for model in manifest["models"]:
        for file in model["files"]:
            name = file["name"]
            parts = sorted(part for part in sums if part.rsplit(".", 1)[0] == name)
            parts = [part for part in parts if part.rsplit(".", 1)[1].isdigit()]
            if name not in sums and not parts:
                continue
            file["url"] = f"{base}/{name}"
            file["parts"] = [
                {
                    "name": part,
                    "url": f"{base}/{part}",
                    "size": min(PART_BYTES, file["size"] - index * PART_BYTES),
                    "sha256": sums[part],
                }
                for index, part in enumerate(parts)
            ]
            if not file["parts"]:
                del file["parts"]
    with open(manifest_path, "w") as output:
        json.dump(manifest, output, indent=1, ensure_ascii=False)
        output.write("\n")


if __name__ == "__main__":
    main()
