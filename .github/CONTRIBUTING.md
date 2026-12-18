# Contributing

Contributions are welcome: bug reports, translations, catalogue ideas, code. Forking and
shipping your own build is fine too; the MIT license asks only for attribution.

## Setup

| Part | Needs |
|---|---|
| `android/` | JDK 25, Android SDK 37. `./gradlew assembleGithubDebug` |
| `tooling/server/` | Rust stable, `nasm`. `cargo test` |
| `tooling/` | Python 3.11+ |

Open `android/` in Android Studio for the app; the repo root works for everything else.

## Workflow

1. Fork, branch off `master`.
2. Keep the change focused; one topic per pull request.
3. Run `./gradlew lintGithubDebug testGithubDebugUnitTest` in `android/`,
   `cargo fmt --check && cargo clippy --all-targets -- -D warnings && cargo test` in
   `tooling/server/`.
4. Update `README.md` (users) or this file (internals) when behaviour or layout changes.
5. Open the pull request and describe what changed and how you tested it.

## Style

Follow the surrounding code. Self-documenting names, early returns, shallow nesting, no
commentary that the code already states. `ktlint -F "android/app/src/**/*.kt"` for
Kotlin (configured in `.editorconfig`), `cargo fmt` for Rust.

## How it works

```mermaid
flowchart LR
    A[Open Library + national library dumps] -->|shelf-books/catalogue| B[books.bin]
    B -->|dl.shlf.bid| C[Catalogue packs]
    C -->|download once| D[Shelf]
    D --> E[Your library stays on device]
```

## Search and sort

**Search**: typo-tolerant, completes words, finds authors and ISBNs. Your own books
show first. Filter by genre or publication year, sort by relevance, popularity or date.

**Library**: search, shelf chips, and a sort and filter sheet (sort, genre, grid or
list). Genres group books automatically, no collections to maintain.

**Tablets**: navigation rail; wide windows (≥ 840 dp) open books in a pane beside the
list, back closes it. Grids and list view add columns with width. Reader text capped at
640 dp per line, extra width → margins. Window narrows → open book moves to full screen.

## Own books

Book missing from the catalogue? Library › **+**, or search it and tap
**Add "…" as own book**. Title, author and shelf stay on device. Cover drawn on device,
or tap it, in the sheet or on the book page, to pick your own image.
Library › file icon imports a book file instead (see [Formats](#formats)). Same file
twice → same book. Imported files and own covers move along on device transfer; cloud
backup keeps the library only, so re-import files there.

## Formats

Detected by content (magic bytes), extension only as fallback: a CBR that is really a ZIP
still opens. Title and author read on import where the format has them. Cover inside an
imported EPUB, PDF or comic beats the catalogue cover; a cover you chose beats both, and
**Original cover** on the book page switches back to the catalogue's. Without a table
of contents, chapters start at `h1`–`h3` headings or a short centered first line. Same
file under another extension → same book, progress kept.

<table>
<tr><th width="1%">Kind</th><th width="1%">Extensions</th><th width="1%">Reads</th></tr>
<tr><td>EPUB</td><td><code>epub</code> <code>kepub</code></td><td>spine, nav/NCX chapters (also <code>#anchors</code> inside one file), images, styles</td></tr>
<tr><td>Kindle</td><td><code>mobi</code> <code>azw</code> <code>azw3</code> <code>kf8</code> <code>prc</code></td><td>MOBI 6 and KF8 (also joint files), PalmDOC and HUFF/CDIC, images, EXTH metadata; DRM refused. Chapters: MOBI 6 guide TOC, else page breaks</td></tr>
<tr><td>Palm</td><td><code>pdb</code></td><td>PalmDOC text or HTML, MOBI</td></tr>
<tr><td>FictionBook</td><td><code>fb2</code> <code>fbz</code> <code>fb2.zip</code></td><td>sections, styles, embedded images</td></tr>
<tr><td>PDF</td><td><code>pdf</code></td><td>pages via <code>PdfRenderer</code></td></tr>
<tr><td>Comics</td><td><code>cbz</code> <code>cbr</code> <code>cb7</code> <code>cbt</code></td><td>image pages, natural order; CBR only as ZIP</td></tr>
<tr><td>Office</td><td><code>docx</code> <code>odt</code> <code>rtf</code></td><td>headings (any Word language), bold/italic (DOCX), images (DOCX, ODT); comments skipped</td></tr>
<tr><td>Web, text</td><td><code>html</code> <code>htm</code> <code>xhtml</code> <code>htmlz</code> <code>txt</code> <code>txtz</code> <code>md</code></td><td>headings, styles; UTF-8 or Windows-1252</td></tr>
</table>

A plain `zip` opens as whatever it holds: EPUB, DOCX, ODT, FB2, HTML, images or text.
ZIP, 7z and tar via `java.util.zip` and
[Commons Compress](https://commons.apache.org/proper/commons-compress/); 7z and tar pages
unpack to the cache while open (2 GB cap), cleared on start. Kindle reader in
`data/Mobi.kt`, everything else in `data/Documents.kt`. Long scans use one `Matcher`
(`Regex.scan`): `findAll` re-copies the input per match on Android.

## Free books

Settings › **Free books**: one switch per source, all off by default. Book page › cloud
icon (online, no file yet) → sheet. Only switched-on sources serving the catalogue
language are contacted, in parallel. Per source: up to 8 title/author matches → their
`steps` (file, size, cover) → up to 5 offers. Tap one → file saved like an import,
reader opens. Failed or cancelled → nothing kept, tap to retry.

### Sources

Every source is a JSON recipe: data only, nothing executed. Built-ins ship in
[`assets/sources/`](../android/app/src/main/assets/sources) (file name = id) and serve as examples:
[Standard Ebooks](../android/app/src/main/assets/sources/standard-ebooks.json) (Atom feed),
[Project Gutenberg](../android/app/src/main/assets/sources/gutenberg.json) (OPDS + step),
[Wikisource](../android/app/src/main/assets/sources/wikisource.json) (JSON API, `skip`),
[Internet Archive](../android/app/src/main/assets/sources/internet-archive.json) (Lucene query, regex over JSON).

Own sources: Settings › Free books › **Own sources**. Create in form or file, import or
export `shelf-sources.json` (device only, not backed up). **Test** traces each request.

| Key | Meaning |
|---|---|
| `name`, `about` | settings row; `about` = language → text |
| `search` | `url`, optional `body` (POST), `items` rule, `fields` (`title` required) |
| `steps` | extra requests per candidate; each adds its `fields` |
| `download`, `cover` | file URL, optional cover URL |
| `format`, `languages` | `epub` default; empty `languages` = all |
| `headers` | sent only to the search host |

Rules: `css` → `json` (dot path) → `attr` → `regex` (first group); `<?xml` pages parse as
XML. Fields `size`, `format` describe the file, `skip` drops the item. `{name}` inserts
URL-encoded, `{+name}` raw. Variables: `{query}`, `{title}`, `{author}`,
`{titleWords}`, `{surname}`, `{language}`, `{language3}` (`ger`), `{languageName}`
(`German`), `{isbn}`, `{isbns}`, plus every field. Limits: https only, pages 5 MB,
files 200 MB, regex 2 s.

## Scan a cover

Search › scan icon (hidden without camera). Hold a cover in view: frames are matched
live against the **selected catalogue**; clear leader → vibration, frozen frame with
dots on the read title, sheet with book, shelf picker, **Scan again**. Tap → capture
with a lower threshold. ISBN barcodes (EAN-13, QR) are read with ZXing and looked up in
every installed catalogue.

On device, pure Kotlin, no network; camera via CameraX:

- `data/Lines.kt`: 1280×960 grayscale, deskew and line finding at ≤ 640 px, 48 px crops
  from the full frame
- `data/Recognizer.kt`: CNN for `assets/scan.bin` (PP-OCRv6 tiny, Apache-2.0,
  300 Latin characters, 1.2 MB), warmed up on open
- `data/Scan.kt`: orientation probed once and kept, top 8 lines read in parallel,
  typo-tolerant title/author matching; generic titles need the author, series names
  count half; stop rule over decaying scores

`scan.bin`: `SCAN`, version 3, line height, alphabet, layers (grouped/strided conv,
8/16-bit weights, squeeze-excite, pool). Built from source, byte for byte:

```sh
apt install python3-onnx python3-yaml python3-numpy   # or pip install onnx pyyaml numpy
python3 tooling/scan.py [out]                         # default: assets/scan.bin
```

`tooling/scan.py` downloads `PaddlePaddle/PP-OCRv6_tiny_rec_onnx` at a pinned Hugging
Face commit, checks SHA-256, folds batch norm, keeps Latin characters, quantizes to
16 bit. Math in float64 → same bytes across numpy/BLAS versions. CI `scan` job
rebuilds it on Debian trixie and fails on any diff. F-Droid recipe: `rm` the asset,
`sudo` installs the three packages, `build: python3 ../../tooling/scan.py`.
Bench data and training: gitignored `scanbench/`; `./gradlew scanBench` simulates
real-time scanning (`--tune`, `--rematch` rescores stored lines without OCR).

## Catalogue

<table>
<tr><th width="1%">Type</th><th width="1%">Contents</th></tr>
<tr><td>Languages</td><td>English · Deutsch · Français · Español · Eesti · Svenska · Polski · Čeština · 한국어 · Suomi · 日本語 · Latviešu · Português · Русский · Italiano · 中文 · Nederlands · Dansk · Norsk · Magyar · Română · Türkçe · Hrvatski · Català · Ελληνικά · Українська · Български · Српски · العربية · עברית · తెలుగు · हिन्दी</td></tr>
<tr><td>Genre packs</td><td>fantasy · scifi · mystery · romance</td></tr>
<tr><td>More packs</td><td>kids · young-adult · nonfiction · general</td></tr>
</table>

English `core` and `ranks` ship in the APK (`bundledLanguage`). Other languages and
packs download on demand, verified by SHA-256; onboarding requires the chosen
language's `core` unless it is installed. Language pickers (app and catalogue) show
native names as chips: English, Deutsch, Français, Español plus the chosen and installed
ones; **Show all** reveals the rest. ✓ marks the chosen one, a download mark installed
catalogues. Catalogue language ≠ app language: `LANGUAGES` (catalogues) extends
`APP_LANGUAGES` (Weblate strings) in `Packs.kt`; `APP_LOCALES` adds regional variants
(`pt-PT`, `values-pt-rPT` overrides only differing strings over `values-pt`, Brazilian).
Other regions (en-GB, de-AT, fr-CA, es-MX, …) fall back to the base language. Builder
`LANGUAGES` already has pt, ru, it; move them into the app's `LANGUAGES` once a catalogue
release contains their packs.
Packs include ISBNs of editions in their language; older apps ignore them.

<table>
<tr><th width="1%">Source</th><th width="1%">Use</th><th width="1%">Licence</th></tr>
<tr><td><a href="https://openlibrary.org/developers/dumps">Open Library</a></td><td>works, editions, readers, covers</td><td>CC0</td></tr>
<tr><td><a href="https://data.dnb.de/opendata/">DNB</a> title dump</td><td>German editions, series, volumes, ISBNs, audience, publishers, credits</td><td>CC0</td></tr>
<tr><td><a href="https://data.digar.ee/">ERB</a> Estonian books</td><td>Estonian editions, series, volumes, ISBNs, genres, DIGAR covers</td><td><a href="https://doi.org/10.5281/zenodo.8228805">CC0</a></td></tr>
<tr><td><a href="https://www.bnf.fr/fr/les-donnees-de-la-bnf">BnF</a> Bibliographie nationale</td><td>French editions, series, volumes, ISBNs, audience</td><td>Licence Ouverte</td></tr>
<tr><td><a href="https://libris.kb.se/">LIBRIS</a> instances + persons</td><td>Swedish editions, series, ISBNs, genres, authors, publishers, credits</td><td>CC0</td></tr>
<tr><td><a href="https://data.bn.org.pl/">BN</a> books, e-books</td><td>Polish editions, series, volumes, ISBNs, genres</td><td>CC0</td></tr>
<tr><td><a href="https://aleph.nkp.cz/data/">NKP</a> national catalogue</td><td>Czech editions, series, volumes, ISBNs, genres</td><td>CC0</td></tr>
<tr><td><a href="https://lod.nl.go.kr/">NLK</a> LOD books</td><td>Korean editions, series, ISBNs, KDC forms, publishers, credits</td><td>KOGL type 1</td></tr>
<tr><td><a href="https://data.nationallibrary.fi/">Fennica</a></td><td>Finnish editions, series, volumes, ISBNs, genres</td><td>CC0</td></tr>
<tr><td><a href="https://bl.iro.bl.uk/server/api/core/items/d194ffaf-4d53-4313-b6f2-25a97f92e99f">BNB</a> linked data (2018)</td><td>English series, titles, publishers and credits for Open Library works</td><td>CC0</td></tr>
<tr><td><a href="https://www.bne.es/es/catalogos/datos-enlazados">BNE</a> MARC21 + persona authorities</td><td>Spanish editions, series, volumes, ISBNs, genres, translators, VIAF/ISNI/Wikidata authors</td><td>CC0</td></tr>
<tr><td><a href="https://support.nii.ac.jp/en/cinii/api/api_outline">CiNii Books</a> (NACSIS-CAT)</td><td>Japanese editions (NCID), ISBNs, series, translators</td><td>CC BY 4.0, NII</td></tr>
<tr><td><a href="https://dati.lnb.lv/en/dataset/retrospective_bibliography">LNB</a> retrospective bibliography (1525–, yearly)</td><td>Latvian and Russian editions, ISBNs, genres, original language</td><td>CC0</td></tr>
<tr><td><a href="https://opendata.bnportugal.gov.pt/eng_index.htm">BNP</a> catalogue (UNIMARC MarcXchange)</td><td>Portuguese editions, series, ISBNs, UDC forms, audience</td><td>CC0</td></tr>
<tr><td><a href="https://www.loc.gov/cds/products/MDSConnect-books_all.html">Library of Congress</a> Books All 2016</td><td>Portuguese, Russian, Italian, Hindi, Chinese, Danish, Norwegian, Hungarian, Romanian, Turkish, Croatian, Catalan, Greek, Ukrainian, Bulgarian, Serbian, Arabic and Hebrew editions, ISBNs, series, genres</td><td>public domain</td></tr>
<tr><td><a href="https://www.bib-bvb.de/web/b3kat/open-data">B3Kat</a> union catalogue (BVB, KOBV; MARCXML)</td><td>Italian, Danish, Norwegian, Hungarian, Romanian, Turkish, Croatian, Catalan, Greek, Ukrainian, Bulgarian, Serbian, Arabic and Hebrew editions, ISBNs, series, genres</td><td>CC0</td></tr>
<tr><td><a href="https://wiki.k10plus.de/display/K10PLUS/Open+Data">K10plus</a> union catalogue (GBV, SWB; MARCXML)</td><td>Italian, Danish, Norwegian, Hungarian, Romanian, Turkish, Croatian, Catalan, Greek, Ukrainian, Bulgarian, Serbian, Arabic and Hebrew editions, ISBNs, series, BK classes</td><td>CC0</td></tr>
<tr><td><a href="https://library.harvard.edu/services-tools/harvard-library-apis-datasets">Harvard Library</a> bibliographic dataset (MARCXML)</td><td>the shared languages above, editions, ISBNs, original titles (240 <code>$l</code>), series</td><td>CC0</td></tr>
<tr><td><a href="https://lito.cul.columbia.edu/extracts/ColumbiaLibraryCatalog/">Columbia University Libraries</a> catalogue extracts (MARCXML)</td><td>the shared languages above, editions, ISBNs, original titles (240 <code>$l</code>), series</td><td>CC0</td></tr>
<tr><td><a href="https://ndlsearch.ndl.go.jp/help/api/specifications">NDL</a> full OAI-PMH dump (DC-NDL), filtered once by <code>tooling/ndl.py</code></td><td>Japanese literature (NDC 9xx, 726.1 comics, 726.6 picture books) with ISBN, series, volumes, translators, original titles and languages</td><td>NDL Public Data License 1.0</td></tr>
<tr><td><a href="https://opendata.swiss/en/dataset/swiss-book-2001">Swiss Book</a> (Swiss National Library, OAI-PMH MARC21, harvested by <code>tooling/oai.py</code>)</td><td>German, French and Italian editions published in Switzerland, ISBNs, series, GND genres</td><td>open, no restrictions</td></tr>
<tr><td><a href="http://client.asp.hunteka.hu/mnm-oai/repositories/mnmkvt-bib?verb=Identify">Hungarian National Museum library</a> (OAI-PMH MARC21, <code>tooling/oai.py</code>)</td><td>the few Hungarian literary books of a history library (008/33 only)</td><td>CC0</td></tr>
<tr><td><a href="https://data.norge.no/en/datasets/d1da7028-d509-3478-86ad-ea65b2089993">Norwegian national bibliography</a> (National Library of Norway via Sikt Bibsys, OAI-PMH MARC21 set <code>norbok</code>, <code>tooling/oai.py</code>)</td><td>Norwegian (Bokmål, Nynorsk) editions, ISBNs, series, ntsf genres, original titles</td><td>NLOD 2.0, Nasjonalbiblioteket</td></tr>
<tr><td><a href="https://labs.onb.ac.at/en/dataset/catalogue/">ÖNB</a> catalogue (Austrian National Library, OAI-PMH MARC21 set <code>FULLMARC</code>, <code>tooling/oai.py</code>)</td><td>German editions held in Austria, ISBNs, series, GND genres</td><td>CC0, ÖNB Labs</td></tr>
<tr><td><a href="https://data.gov.lt/datasets/2625/">LIBIS bibliographic records</a> (National Library of Lithuania, data.gov.lt JSON API, UDC 821 and 929 books paged once by <code>tooling/lnb.py</code>)</td><td>Lithuanian and Russian printed literature with ISBNs, series, UDC forms, audience</td><td>CC BY-NC 4.0, LNB</td></tr>
<tr><td><a href="https://www.donneesquebec.ca/recherche/dataset/documents_publies_quebec">BAnQ Documents publiés au Québec</a> (CSV, Windows-1252)</td><td>French editions from Quebec legal deposit, ISBNs, genres, Dewey labels</td><td>CC BY 4.0</td></tr>
<tr><td><a href="https://data.bibliotheken.nl/id/dataset/nbt">KB NBT</a> Nederlandse Bibliografie Totaal</td><td>Dutch editions, series, volumes, ISBNs, genres, original titles, publishers, translators</td><td>ODC-By 1.0, KB</td></tr>
<tr><td><a href="https://www.wikidata.org">Wikidata</a> via <a href="https://qlever.dev">QLever</a></td><td>work Q ids, labels, original language, publication year (also of works only linked by their author and title), main subjects and genres (themes), series names per language and volume numbers, OL ids, author GND/VIAF/ISNI (sidecars, author guard)</td><td>CC0</td></tr>
<tr><td><a href="https://www.gutenberg.org/ebooks/offline_catalogs.html">Project Gutenberg</a> RDF</td><td><code>pg:</code> ids, summaries (sidecars)</td><td>public domain</td></tr>
</table>

The catalogues and `books.bin` are built by [shelf-books/catalogue](https://github.com/shelf-books/catalogue): sources, cleaning, linking across languages, ids and formats are documented in its README and `docs/`.

## Website database

`books.bin` holds every catalogue in one file made for lookups: nothing has to be unpacked
or built in memory, so a program can map it and answer a search in well under a
millisecond. shelf-books/catalogue writes it, the server reads it
through `packages/rust/src/offline/books.rs` of
[bookinfo](https://github.com/tn3w/bookinfo). It is open data like the rest of a release:

```sh
base=https://dl.shlf.bid/catalogue-2026-12-12
curl "$base/books.json?$(date +%s)" -o books.json
version=$(jq -r .sha256 books.json)
jq -r '.parts[]' books.json | xargs -P 8 -I{} curl -s "$base/{}?$version" -o {}
cat $(jq -r '.parts[]' books.json) | sha256sum
```

A release can be built again under the same name. The part after `?` keeps caches from
answering with files of the build before. The Rust crate
[bookinfo](https://github.com/tn3w/bookinfo/tree/main/packages/rust#offline) does all this.

**Parts.** The file comes as `books.bin.000`, `books.bin.001`, … of 25 MiB, the most
Cloudflare Pages takes. `books.json` is written and uploaded last: `format` (3), `release`,
`size` and `sha256` of the whole file, and `parts` in order. The parts are simply cut, so
`cat books.bin.* > books.bin` gives the whole. Their size is a multiple of the memory page,
so they can also be mapped directly one behind the other.

**Layout.** Little endian. `SHWB`, u32 version (3), u32 section count, then per section a
24 byte NUL padded name, u64 offset and u64 length. Sections start at multiples of 8. Most
are arrays of fixed-width rows: row `n` starts at `offset + n * row size`. A section
`x_starts` (u32) cuts another one into lists: list `n` is items `starts[n]` to
`starts[n + 1]`. A *varint* has 7 bits per byte, lowest first, the top bit set on all but the
last. A *text* is a varint length and UTF-8, *numbers* are a varint count and that many
varints, *texts* and *pairs* a varint count and that many (pairs of) texts.

**Numbers instead of ids.** An *edition* is a book in one language. Editions are numbered
from the most to the least popular (reader score relative to the most read book of their
language), so the first matches of any list are the best known ones. Editions of one book
form a *group*. Authors, credits (a name as printed), series, terms and tags have numbers of
their own. `ids` and `author_ids` lead from public ids to them.

| Section | Rows |
|---|---|
| `meta` | `key=value` lines: `format`, `month`, `languages` (codes in order) |
| `editions` | 44 bytes: u32 work id, group, offset in `cards`, series + 1, volume, cover, readers, ratings, f32 popularity 0–1, u16 year, u8 language, rating × 20, editions, cover source, 1 for companions (study guides, box sets), 0 |
| `cards` | per edition: title terms (numbers), how many belong to the main title, the same for the alternate title, subtitle terms, credits (numbers), varint count and one byte per tag, texts title, subtitle, alternate title |
| `groups`, `member_starts`/`members` | u32 unified work id; editions by language |
| `ids` | sorted u32 work id (unified, per language or old), u32 group |
| `isbns` | sorted u32 ISBN (digits 4–12 of the ISBN-13 starting with 978), u32 edition |
| `credit_authors`, `credit_starts`/`credits` | u32 author; name terms (numbers), name |
| `credit_hashes` | sorted u32 FNV-1a of the name's words joined by spaces, u32 credit |
| `credit_name_starts`/`credit_names` | per credit the terms (numbers) of its author's other names, which are in `postings` too |
| `foreign_title_starts`/`foreign_titles` | per group the terms (numbers) of its titles in languages that hold no edition, u32 max − 1 after each title. They are in `postings` and `title_hashes` of the group's most popular edition |
| `title_hashes` | sorted u32 FNV-1a of the words of a whole or main title without its leading article, u32 edition |
| `authors` | 32 bytes, one row more than authors: u32 number, credit, year born, year died, first item in `author_works`, 0, u64 bit set of languages |
| `author_works`, `author_ids` | groups, most read first; sorted u32 number or alias, u32 author |
| `people_starts`/`people` | zstd: texts language of the bio, bio; texts other names, identifiers; pairs language, translated bio |
| `series_starts`/`series`, `volume_starts`/`volumes` | name terms (numbers), name; u32 volume, u32 group |
| `details_starts`/`details` | zstd: u8 1 if the description is translated, its text, ISBNs (numbers), pairs language, machine title; then the record of `extras.bin` |
| `people_dictionary`, `details_dictionary` | zstd dictionaries of the two. Each record is a frame of its own; empty if nothing is known |
| `listed_starts`/`listed`, `listed_years` | per language its editions; parallel to it u16 year, top bit set with a cover |
| `tag_starts`/`tags` | per language its tags: texts slug, label, category, varint works, f32 rarity |
| `tagged_starts`/`tagged` | per tag, languages one after the other: places in `listed` of the language |
| `term_starts`/`terms` | every word of titles and names, folded and sorted by bytes, as `tokenize` makes them |
| `posting_starts`/`postings` | per term the editions with it in title, alternate title, series or author |
| `prefixes`, `prefix_matches` | for beginnings of more than 32 terms: u32 first term, end, first item; the 256 most popular editions with any of them. The last row only marks the end |
| `typos` | sorted u32 FNV-1a of a term's first 7 characters without up to two of them, u32 term |

Cover sources: 1 DNB (by ISBN), 2 DIGAR (file id), 3 Open Library by ISBN, 4 BookBites (by
ISBN), 5 Open Library cover id.

**Example.** The most popular books with a word in the title or by an author:

```python
import json
import mmap
import struct

parts = json.load(open("books.json"))["parts"]
with open("books.bin", "w+b") as file:
    for part in parts:
        file.write(open(part, "rb").read())
    file.flush()
    data = mmap.mmap(file.fileno(), 0)

sections = {}
for entry in range(struct.unpack_from("<I", data, 8)[0]):
    name, offset, length = struct.unpack_from("<24sQQ", data, 12 + 40 * entry)
    sections[name.rstrip(b"\0").decode()] = offset, length


def numbers(section, start, count):
    return struct.unpack_from(f"<{count}I", data, sections[section][0] + 4 * start)


def varint(at):
    value = shift = 0
    while True:
        byte = data[at]
        value |= (byte & 127) << shift
        at, shift = at + 1, shift + 7
        if byte < 128:
            return value, at


def title(edition):
    at = sections["cards"][0] + numbers("editions", 11 * edition, 3)[2]
    for extra in (1, 1, 0, 0):
        count, at = varint(at)
        for _ in range(count + extra):
            _, at = varint(at)
    tags, at = varint(at)
    length, at = varint(at + tags)
    return data[at : at + length].decode()


def term(number):
    start, end = numbers("term_starts", number, 2)
    terms = sections["terms"][0]
    return data[terms + start : terms + end].decode()


def search(word):
    low, high = 0, sections["term_starts"][1] // 4 - 2
    while low < high:
        middle = (low + high) // 2
        if term(middle).encode() < word.encode():
            low = middle + 1
        else:
            high = middle
    if term(low) != word:
        return []
    start, end = numbers("posting_starts", low, 2)
    return [title(edition) for edition in numbers("postings", start, min(end - start, 5))]


print(search("dune"))
```

A change of the layout raises `VERSION` in shelf-books/catalogue and `FORMAT` in bookinfo, which has to be
released and updated in `tooling/server/` first, and needs a new test fixture here and there:
in shelf-books/catalogue. Readers refuse other versions.

## Build

```sh
cd android
./gradlew assembleGithubDebug
./gradlew testGithubDebugUnitTest testFdroidDebugUnitTest
./gradlew assembleGithubRelease -PlocalCatalogue=<catalogue app dir>
```

Flavors, set in `distributions` (`app/build.gradle.kts`):

<table>
<tr><th width="1%">Flavor</th><th width="1%">Catalogue</th><th width="1%">scan.bin</th><th width="1%">Updater</th><th width="1%">Transfer service</th><th width="1%">Release asset</th></tr>
<tr><td><code>github</code></td><td>core, ranks</td><td>yes</td><td>yes</td><td>yes</td><td><code>shelf.apk</code></td></tr>
<tr><td><code>update</code></td><td>manifest only</td><td>no</td><td>yes</td><td>yes</td><td><code>shelf-update.apk</code></td></tr>
<tr><td><code>fdroid</code></td><td>manifest only</td><td>yes</td><td>no</td><td>no</td><td><code>shelf-fdroid.apk</code></td></tr>
</table>

`fdroid` permissions: camera, internet only. `src/fdroid/AndroidManifest.xml` removes
install, foreground service and androidx dynamic receiver permissions, so transfers run
without a foreground notification.

In-app update downloads `shelf-update.apk` (smaller). Before install, bundled packs and
`scan.bin` are copied to app storage, so they survive; a full APK deletes the copies on
start. `shelf-fdroid.apk` is the F-Droid recipe's `Binaries:` reference: F-Droid
rebuilds it from source and ships it only if the builds match.

Size: only app locales and compressed native libs ship. `inter.ttf` is Inter at `opsz`
14, `wght` 400–800, without private-use glyphs (`fonttools varLib.instancer`,
`pyftsubset`).

Format with `ktlint -F "android/app/src/**/*.kt"`.

Store screenshots (root AVD `shelf-screenshots` or `SHELF_AVD`, serial `emulator-5554` or
`SHELF_SERIAL`, current build installed, `ffmpeg`):
`python3 tooling/screenshots.py [--locales en de] [--dark] [--compose-only]`.
The script keeps only work ids: `./gradlew screenshotBooks` (`ScreenshotBooks.kt`) reads
titles and covers from each catalogue pack, a reading history from its popular fiction and
the reader book's chapters with the app's own EPUB parser. Packs, Gutenberg EPUBs and covers
are cached in the temp folder and pushed with the seeded `library.json` and `reading.json`,
so no screen downloads anything. One pass per language: audiobook player, reader, home with
the dock player, library, book page, recommendations, Wrapped, then the scan. The audiobook
is a silent track per chapter. Scan shot: the emulator camera plays a rendered
book-on-table loop (`camera.mp4`, swapped per language); the recognizer reads Latin text
only. Russian, Portuguese and Italian use the English catalogue until their packs ship
(drop `catalogue` in `screenshots.py`). Labels come from `values-<lang>/strings.xml`, so
Weblate translations reach the screenshots. Hangul headlines use Noto Sans CJK KR, kana and
kanji Noto Sans CJK JP (`fc-match`); a space in a CJK headline marks its line break.

GitHub social preview: `python3 tooling/thumbnail.py [out]` → `android/design/thumbnail.jpg`
(1280×640, phones cut from en-US store screenshots). Upload it in repo Settings › Social
preview; Pages serves it as `og:image`.

Scanner bench (local `scanbench/cache` clips; `--tune` grid-searches the stop rule):

```sh
cd android
./gradlew scanBench --args="bench tune [--reuse] [--tune]"
```

## Project

<table>
<tr><th width="1%">Path</th><th width="1%">Role</th></tr>
<tr><td><code>android/</code></td><td>App</td></tr>
<tr><td><code>tooling/suggest.mjs</code></td><td>Sends many changes and images to the review queue of <code>shlf.bid</code> from a JSON file, without the key</td></tr>
<tr><td><code>tooling/server/</code></td><td>Website, book pages, API, AVIF covers at <code>shlf.bid</code> (<a href="../tooling/server/README.md">README</a>)</td></tr>
<tr><td><code>tooling/</code></td><td>Screenshots, thumbnail, translation, promo, scanner model</td></tr>
</table>

## Translate

App strings (component `app`) and store listing (component `fastlane`: title, short and
full description, changelogs `1`–`16` per language under
`android/app/fastlane/metadata/android/<lang>/`) are translated on
[Hosted Weblate](https://hosted.weblate.org/engage/shelf/). Weblate opens pull requests
from its `weblate` branch. Store texts are limited to 30 (title), 80 (short), 4000 (full)
and 500 (changelog) characters. Store folders: `pt-BR` and `pt-PT` (European wording),
`it-IT`, `ru-RU`; other locales use the bare language. App languages: `APP_LANGUAGES`
(all catalogue languages plus Russian, Portuguese and Italian).

## Reporting

Use the issue templates. Security issues go to [SECURITY.md](SECURITY.md) instead of the
tracker.
