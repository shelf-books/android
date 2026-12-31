# Contributing

Bug reports, translations, ideas and code are all welcome.

| You want to | Go to |
|---|---|
| Report a bug or share an idea | [Issue templates](https://github.com/shelf-books/android/issues/new/choose) |
| Report a security problem | [SECURITY.md](SECURITY.md) |
| Correct a book | [shlf.bid/edit](https://shlf.bid/edit), no account needed |
| Translate Shelf | [shlf.bid/translate](https://shlf.bid/translate), no account needed |
| Change the code | [Setup](#setup), then [Workflow](#workflow) |

New here? These small tasks need little or no knowledge of the code:

- translate some texts or correct a book, see above
- [add a source of free books](#special-tasks), a single JSON file
- write a test for something in `data/` that has none
- pick an issue marked
  [good first issue](https://github.com/shelf-books/android/labels/good%20first%20issue)

## Who decides

[tn3w](https://github.com/tn3w) maintains Shelf alone: reviews and merges changes, makes the
releases, holds the signing key and answers security reports. Decisions are made in the
open, in issues and pull requests, and anyone can argue for a different one there.
Contributors write code, report bugs and translate; that needs no special access. Everyone
follows the [Code of Conduct](CODE_OF_CONDUCT.md).

You never depend on one person: fork Shelf whenever you want to go another way or if it is
no longer maintained. Everything is here under the [MIT license](../LICENSE): the code, the
tests and the workflows that build it. The [catalogue](https://github.com/shelf-books/catalogue),
the [website](https://github.com/shelf-books/site) and the
[cover proxy](https://github.com/shelf-books/covers) are open too. A fork needs its own app
ID and signing key, and people move their books over with a backup file.

## Setup

You need:

- JDK 21
- Android SDK 37.1, NDK `30.0.16248370` and CMake `3.31.6`, from the SDK Manager in
  Android Studio
- [ktlint](https://github.com/pinterest/ktlint/releases) 1.8.0
- a device or emulator with Android 8.0 (API 26) or newer

Open the repository in Android Studio and pick the `githubDebug` variant, or:

```sh
./gradlew installGithubDebug
```

The first build downloads the book catalogue, so it needs internet.

### Flavors

| Flavor | For | Catalogue | Scanner model | Updates itself |
|---|---|---|---|---|
| `github` | Download from GitHub, development | Five languages bundled | Bundled | Yes |
| `update` | The smaller update the app downloads | Kept from the installed app | Kept from the installed app | Yes |
| `fdroid` | F-Droid | Downloaded in the app | Bundled | No |

F-Droid rebuilds the `fdroid` flavor from source and ships it only if it matches ours, so
builds must stay reproducible. Each release also signs our own F-Droid repository
([`fdroid/`](../fdroid)), which shlf.bid serves from the release file `fdroid-repo.tar.gz`.

## Code map

The app is one Gradle module. Its code is in
[`app/src/main/java/dev/tn3w/shelf`](../app/src/main/java/dev/tn3w/shelf):

| Path | Holds |
|---|---|
| `ShelfApp.kt` | The application: creates shared objects once, loads the catalogue, runs downloads |
| `MainActivity.kt` | Navigation: all routes and the tabs |
| `ui/` | Compose screens. Each view model extends `ShelfViewModel` |
| `data/` | Everything below the screens: storage, catalogue, file formats, network |
| `cover/` | Covers drawn for books without one, one file per art style in `art/` |
| `widget/` | Home screen widgets |
| `Playback.kt` and neighbours | Audiobooks, reading aloud and Android Auto |

And next to it:

| Path | Holds |
|---|---|
| `app/src/main/cpp/` | C engines for the voice, speaker and listening models |
| `app/connect/` | Library that connects two devices directly, in Kotlin. Speaks the protocols of [iroh](https://www.iroh.computer) and knows nothing of Shelf |
| `app/src/main/assets/` | Free book sources, voice list, scanner model |
| `app/src/test/` | Unit tests, with real books in `samples/` |
| `app/src/androidTest/` | Smoke test on an emulator, store screenshots |
| `app/fastlane/` | Store listing and changelogs |
| `scripts/` | Scanner model, voices, screenshots, translations, promo video |

### Where to look

| To change | Start in |
|---|---|
| The reader | `ui/ReaderScreen.kt` and the other `ui/Reader*.kt` |
| A file format | `openDocument` in `data/Documents.kt` |
| Text formatting, styles of books | `data/Html.kt`, which every text format goes through |
| Shelves, progress, settings | `data/Library.kt`, `data/Saved.kt`, `data/Settings.kt`, `data/Stores.kt` |
| Backups and sync | `data/Backup.kt` |
| Sync with other devices | `sync/DeviceEngine.kt`, `data/LibrarySync.kt`, `data/DeviceSync.kt` |
| Where books come from, on the phone or shlf.bid | `data/Books.kt`, `data/LocalBooks.kt`, `data/OnlineBooks.kt` |
| Search | `data/Search.kt` |
| Recommendations | `data/Suggest.kt`, `data/Recommend.kt` |
| Catalogue files and their download | `data/Segment.kt`, `data/Packs.kt` |
| Cover scanning | `data/Scan.kt`, `data/OnlineScan.kt`, `data/Recognizer.kt` |
| Audiobooks | `AudiobookPlayer.kt`, `data/Audiobooks.kt` |
| Reading aloud | `Narrator.kt`, `SpeechOutput.kt`, `data/Speech.kt` |
| Characters in the reader and the voices | `data/Characters.kt`, `data/Voices.kt` |
| Matching audiobooks with text | `Aligner.kt`, `data/Alignment.kt` |

### Good to know

- There is no dependency injection framework. View models get `ShelfApp` and use what it
  holds.
- Your library is stored as JSON in DataStore. The catalogue is read-only binary files.
- All requests go through `http` in `data/Network.kt`, which blocks them in offline mode.
  `data/Connections.kt` sends them, and can look like Chrome for own sources.

### Other repositories

| Repository | Holds |
|---|---|
| [catalogue](https://github.com/shelf-books/catalogue) | Builds the book catalogues: sources, licences, file formats |
| [site](https://github.com/shelf-books/site) | Website, API and covers at shlf.bid |
| [covers](https://github.com/shelf-books/covers) | Cover proxy to host yourself |
| [feedback](https://github.com/shelf-books/feedback) | Turns feedback mails from the app into issues |

## Workflow

1. For a large feature, open an issue first so we can agree on it.
2. Fork and branch off `master`. One topic per pull request.
3. Make the change. Every bug fix and every major new feature needs automated tests.
4. Run the checks:

   ```sh
   ktlint -F "app/src/**/*.kt"
   ./gradlew lintGithubDebug lintFdroidRelease testGithubDebugUnitTest testFdroidDebugUnitTest
   ```

   For a single test: `./gradlew testGithubDebugUnitTest --tests '*SearchTest'`

   CI also runs `scripts/smoke_test.py`, which imports, reads, restores and updates on an
   emulator. It deletes the library there, so use one without your own books.

5. Open the pull request. Say what changed and how you tested it, with light and dark
   screenshots if it is visible.

A maintainer may push fixes to your branch before merging. You stay the author.

### Review

Pull requests from contributors are read line by line before they are merged. A change is
accepted when:

- it fits Shelf, covers one topic and is no larger than needed
- it handles errors, edge cases and offline mode
- it is safe: new dependencies, permissions, requests and workflow changes need a reason
- its tests fail without the change and pass with it
- all checks on GitHub pass

## Style

- Kotlin follows the [official conventions](https://kotlinlang.org/docs/coding-conventions.html),
  which ktlint enforces.
- Follow the surrounding code. Less code beats more code.
- Self-documenting names, early returns, shallow nesting, at most 90 characters per line.
- No comments that repeat the code.
- Every source file starts with the copyright and license lines the others have.
- Tests build their own fixtures with invented books and authors.

## Translations

App texts and the store listing are translated on
[shlf.bid/translate](https://shlf.bid/translate). A person checks every text, then the
`Translations` workflow commits it here within a day.

- Don't edit `values-*/strings.xml` by hand. Add new texts in English to
  `values/strings.xml`; they show up for translation by themselves.
- A new language needs its `values-<code>` folder first. Open an issue to ask for one.
- Store texts have limits: short description 80, full description 4000, changelog 500
  characters.

## Special tasks

<details>
<summary><b>Add a source of free books</b></summary>

A source is a JSON file in [`assets/sources/`](../app/src/main/assets/sources), data only.
Copy one that is close and try it in the app under Settings › Online libraries › Add source,
where **Test** shows every request. [SOURCES.md](SOURCES.md) explains every feature,
`data/Recipes.kt` reads the files and `data/Providers.kt` runs them.
</details>

<details>
<summary><b>Rebuild the scanner model</b></summary>

`scan.bin` is built from source; CI fails if the result differs:

```sh
pip install onnx pyyaml numpy
python3 scripts/scan.py
```
</details>

<details>
<summary><b>Redraw screenshots and README images</b></summary>

Store screenshots, the year in books, the widgets and the social preview need an emulator,
`ffmpeg`, and `pip install pillow numpy defusedxml`:

```sh
python3 scripts/screenshots.py --locales en de
python3 scripts/thumbnail.py
```

They show classics only, with covers drawn by `scripts/covers.py` from public domain
paintings: modern covers are protected by copyright.

`scripts/details.py <folder>` draws the README cards from your own screenshots in
`<folder>/light` and `<folder>/dark`.
</details>

<details>
<summary><b>Work on the voices</b></summary>

See [scripts/voices/README.md](../scripts/voices/README.md).
</details>

## License

Shelf is under the [MIT license](../LICENSE), and so is what you contribute. Forking and
shipping your own build is fine too; the license asks only for attribution.
