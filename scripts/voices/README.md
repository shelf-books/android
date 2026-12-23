# Voice models

Tooling for the optional models the app downloads (`data/Models.kt`).

## Manifest

The app lists models from `voices.json`, bundled in `app/src/main/assets`, so
listing them needs no network. `manifest.py` builds it: the speaker model (GitHub
release, hash from its `.sha256`) and Pocket TTS per language in standard (6 layers)
and high (24 layers) quality, plus English fast, standard and high, all pinned to one
Hugging Face revision.

```sh
python -I manifest.py app/src/main/assets/voices.json GGUF_FOLDER
```

The files are served from `dl.shlf.bid/voices-<month>/`, none larger than 256 MiB:
larger ones as `<name>.000`, `<name>.001`, …, which the app downloads, checks and joins.
`parts.py` points `voices.json` at such a folder from its `SHA256SUMS`:

```sh
python -I parts.py app/src/main/assets/voices.json SHA256SUMS \
    https://dl.shlf.bid/voices-2026-12
```

Older apps use `voices-2026-11`, whose models redirect to the GitHub release.

Every model and voice carries licence, attribution and source; the script and the app
accept only open licences. Voices also carry gender and, where documented, age in
years (VCTK speaker info); the app turns them into the casting pool.

Voices: 22 of 27 Pocket presets. Excluded: cosette (Expresso, CC BY-NC), jean (EARS,
CC BY-NC), juergen, rafael, daan (source and licence not stated).

Genders not taken from VCTK were checked by median pitch (librosa pYIN) and
`alefiury/wav2vec2-large-xlsr-53-gender-recognition-librispeech`, on the source
recordings and on English speech generated from each preset (VCTK anna and paul as
controls). Agree with the manifest: caro_davy, bill_boerst, peter_yearsley,
stuart_bell, estelle, giovanni, lola, javert. Disagree: alba is listed Female but
measures male (115–124 Hz, classifier male). Unclear: marius is listed Male and
classified male, but its pitch is 244–287 Hz (possibly a young speaker).

## Dictionaries

Entries with `"kind": "dictionary"` and a `language` are offered under Settings → Reading
and looked up by long-pressing a word. Their `files` are one uncompressed StarDict pair
(`.idx` with 32-bit offsets, `.dict`), e.g. a Wiktionary export (CC-BY-SA-4.0).
`python dictionary.py voices.json OUT_FOLDER` builds them from Wiktextract and adds them
to `voices.json`.

## Fonts

The `"kind": "font"` entry is OpenDyslexic (OFL-1.1), pinned to a commit and offered under
Settings → Reading → Typeface. Its `files` are the regular, bold, italic and bold italic
faces, in that order.

## Pocket TTS to GGUF

`convert_pocket.py` turns each Pocket model plus its open voices into one GGUF
(Q8_0/F16 weights, F16 voice states, config and tokenizer embedded) with a `.sha256`.

```sh
uv run --with gguf --with numpy -- python -I convert_pocket.py OUT [CONFIG ...]
```

## Whisper to GGUF

The `"kind": "listener"` entry is Whisper tiny (MIT, OpenAI). The app uses it to match an
audiobook with the text of its book on the phone (`app/src/main/cpp/whisper.c`).
`convert_whisper.py` turns the pinned Hugging Face revision into one GGUF (Q8_0/F16
weights, vocabulary, alignment heads and licence embedded) with a `.sha256`.

`ListenerTest` matches a real recording when `SHELF_LISTENER_MODEL`, `SHELF_AUDIOBOOK`
(mono 16 kHz 16 bit PCM) and `SHELF_BOOK` are set and `libshelf.so`, built for the
computer, is on `java.library.path`.

## Firefox Translations to GGUF

The `"kind": "translator"` entries translate one `language` to one `target`, always from or
to English; the app chains two for other pairs (`data/Translator.kt`). They are the released
Firefox Translations models by Mozilla (MPL-2.0). `convert_marian.py` converts all of them
for `app/src/main/cpp/translator.c` and lists them in `voices.json`:

```sh
uv run --with gguf --with numpy --with sentencepiece --with protobuf -- \
    python -I convert_marian.py app/src/main/assets/voices.json OUT
```

The 8 bit weights keep their values. Decoding is greedy and, unlike in Firefox, uses no
lexical shortlist, so a few sentences get another wording than from Mozilla's runtime.

`TranslatorTest` translates with real models when `SHELF_TRANSLATORS` is their folder and
`libshelf.so`, built for the computer, is on `java.library.path`. `bench_translator.c` times
`translator.c`; it reads token ids, one sentence per line, each ending with `0`:

```sh
$NDK/aarch64-linux-android26-clang -O2 -D_GNU_SOURCE -I$C -DVARIANT= \
  -march=armv8.2-a+dotprod -o bench-translator scripts/voices/bench_translator.c \
  $C/translator.c -lm
adb push bench-translator shelf-translator-en-de-q8_0.gguf sentences.ids /data/local/tmp/
adb shell 'cd /data/local/tmp && ./bench-translator \
  shelf-translator-en-de-q8_0.gguf 4 < sentences.ids'
```

## Native speaker benchmark

`bench.c` times prompt, greedy and constrained generation of
`app/src/main/cpp/speaker.c` and prints resident memory after loading. Token
ids are comma separated.

```sh
NDK=~/Android/Sdk/ndk/30.0.16248370/toolchains/llvm/prebuilt/linux-x86_64/bin
C=app/src/main/cpp
$NDK/aarch64-linux-android26-clang -O2 -D_GNU_SOURCE -I$C -DVARIANT= -march=armv8.2-a+dotprod \
  -o bench-dot scripts/voices/bench.c $C/speaker.c -lm
$NDK/aarch64-linux-android26-clang -O2 -D_GNU_SOURCE -I$C -DVARIANT= \
  -o bench-base scripts/voices/bench.c $C/speaker.c -lm
adb push bench-dot bench-base speaker.gguf prompt.ids /data/local/tmp/
adb shell 'cd /data/local/tmp && ./bench-dot speaker.gguf prompt.ids 32 4'
```

Pixel 7a, 4 threads, 551-token prompt, same tokens on every path, 60 s cool-down:

| Path | Prompt | Generation | Constrained | Resident after load |
|---|---|---|---|---|
| dotprod | 76.3 tok/s | 12.9 tok/s | 17.1 tok/s | 1.01 GB |
| NEON without dotprod | 30.6 tok/s | 11.5 tok/s | 15.5 tok/s | 1.01 GB |

The source pages of repacked layers are dropped after loading (1.84 GB resident
before). Workers spin briefly and then sleep, so an idle model costs no CPU. 32-bit
and x86 builds use the scalar path.

`libshelf.so` is byte-identical when built from two different checkout paths (all
four ABIs, NDK 30.0.16248370, CMake 3.31.6).

## Native speech benchmark

`bench_pocket.c` speaks one chunk with `app/src/main/cpp/pocket.c`, reports speed and
processor time and writes the speech as 24 kHz mono float PCM. `taskset` shows how it
copes with the few cores Android leaves an app in the background.

```sh
$NDK/aarch64-linux-android26-clang -O2 -D_GNU_SOURCE -I$C -DVARIANT= \
  -march=armv8.2-a+dotprod -o bench-pocket scripts/voices/bench_pocket.c $C/pocket.c -lm
adb push bench-pocket shelf-tts-de-q8_0.gguf speech.ids /data/local/tmp/
adb shell 'cd /data/local/tmp && taskset 3 ./bench-pocket \
  shelf-tts-de-q8_0.gguf speech.ids alba 4 speech.pcm 3'
```

In the app, `adb logcat -s PocketOutput` shows for every passage how long generating it
took, how much speech is in reserve and how often playback ran dry.
