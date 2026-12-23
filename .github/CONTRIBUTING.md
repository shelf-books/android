# Contributing

Bug reports, translations, ideas and code are all welcome. Forking and shipping your own
build is fine too; the MIT license asks only for attribution.

- **Bug or idea:** use the [issue templates](https://github.com/shelf-books/android/issues/new/choose).
  Security issues go to [SECURITY.md](SECURITY.md) instead.
- **Wrong or missing book data:** correct it on [shlf.bid/edit](https://shlf.bid/edit), no
  account needed.
- **Translation:** on [shlf.bid/translate](https://shlf.bid/translate), no account
  needed, see [Translate](#translate).

## Where things are

| Path | Holds |
|---|---|
| `app/` | The app |
| `scripts/` | Scanner model, voices, screenshots, promo video |
| [shelf-books/catalogue](https://github.com/shelf-books/catalogue) | Builds the book catalogues: sources, licences, file formats |
| [shelf-books/site](https://github.com/shelf-books/site) | Website, API and covers at shlf.bid |
| [shelf-books/covers](https://github.com/shelf-books/covers) | Cover proxy to host yourself |
| [shelf-books/feedback](https://github.com/shelf-books/feedback) | Turns feedback mails from the app into issues |

## Build

You need JDK 25 and Android SDK 37. Open the repository in Android Studio, or:

```sh
./gradlew assembleGithubDebug
```

| Flavor | For | Differs by |
|---|---|---|
| `github` | Download from GitHub | Bundles the English catalogue, updates itself |
| `update` | The update the app downloads | Bundles no catalogue and no scanner model |
| `fdroid` | F-Droid | No updater, only camera and internet permissions |

F-Droid rebuilds the `fdroid` flavor from source and ships it only if it matches ours, so
builds must stay reproducible.

## Workflow

1. Fork and branch off `master`. One topic per pull request.
2. Make the change, with a test for every bug fix.
3. Run the checks:

   ```sh
   ktlint -F "app/src/**/*.kt"
   ./gradlew lintGithubDebug lintFdroidRelease testGithubDebugUnitTest testFdroidDebugUnitTest
   ```

4. Open the pull request. Say what changed and how you tested it, with light and dark
   screenshots if it is visible.

## Style

Follow the surrounding code: self-documenting names, early returns, shallow nesting, no
comments that repeat the code. Less code beats more code. Tests build their own fixtures
with invented books and authors.

## Common changes

**A source of free books** is a JSON file in
[`assets/sources/`](../app/src/main/assets/sources), data only. Copy one that is
close and try it in the app under Settings › Free books › Own sources, where **Test** shows
every request. `Providers.kt` reads them.

**The scanner model** `scan.bin` is built from source; CI fails if the result differs:

```sh
pip install onnx pyyaml numpy
python3 scripts/scan.py
```

**Store screenshots, the year in books, the widgets and the social preview** need an
emulator and `ffmpeg`. They show classics only, with covers drawn by `scripts/covers.py`
from public domain paintings: modern covers are protected by copyright.

```sh
python3 scripts/screenshots.py --locales en de
python3 scripts/thumbnail.py
```

`scripts/details.py <folder>` draws the README cards from your own screenshots in
`<folder>/light` and `<folder>/dark`.

**Voices** have their own [README](../scripts/voices/README.md).

## Translate

App texts and the store listing are translated on
[shlf.bid/translate](https://shlf.bid/translate). A person checks every text, then the
`Translations` workflow commits it here within a day. Please don't edit
`values-*/strings.xml` by hand. New English texts show up there by themselves.

A new language first needs its `values-<code>` folder; open an issue to ask for one.

Store texts have limits: short description 80, full description 4000,
changelog 500.
