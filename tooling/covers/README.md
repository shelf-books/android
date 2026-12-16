# Cover proxy Worker

A Cloudflare Worker serving the app's cover proxy paths (`/b/{work}/{language}/{160,320,640}.avif`,
`/a/{author}/{96,192}.avif`) as AVIF. Not deployed by Shelf itself; any Shelf user can
deploy their own and enter its address under Settings → Covers.

One request finds the source, transforms it with the Images binding into every width of its
shape, and caches them all, so the other sizes never touch a source again.

Sources, in order: the catalogue's cover (Open Library id or library cover), Open Library,
Google Books and Amazon by the work's ISBNs, then Open Library editions (language-matched
first). Each tier gets a short head start over the next and the first valid image of the
highest tier wins; archived Open Library covers are also fetched from archive.org. Known
placeholders (Google "image not available", Amazon "cover coming soon") are skipped, and
covers are scaled to cover the 2:3 box of each width, keeping their aspect ratio.

## Deploy

```sh
wget -r -np -nd -A '*.bin' -e robots=off -P segments https://dl.shlf.bid/catalogue/
cargo run --release -- segments public
npx wrangler deploy
```

A patch release also needs the files of the release it is based on (`base=` in their meta).

The lookup in `public/` (work → cover and ISBNs, 512 shards per language) is optional:
without it the Worker still finds Open Library covers. Rebuild it for each catalogue release; languages without a catalogue are skipped.

`python3 bench.py <base url> <samples.tsv> 320` compares proxies on `language\twork\tkind` rows.
