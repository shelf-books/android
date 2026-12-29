# Writing a source

A source tells Shelf how to find books on a server and download them. It is one JSON file,
data only, and works like a small script with
[`requests.Session(impersonate="chrome")`](https://curl-cffi.readthedocs.io): the same names,
the same cookies between requests, no code.

Create one in the app under Settings › Online libraries › Add source. **Form** covers the
common parts, **File** everything on this page, and **Test** shows each request. To share
sources, use **Export file**; a file may hold one source or a list of them.

Only add servers whose books you may download, and follow their rules.

## How it runs

1. `start` signs in or fetches a token, once per session. Optional.
2. `search` loads one page and picks a list of books from it.
3. `steps` run for each matching book, one after the other. Optional.
4. `download` is the address of the file, or a whole request for it.

## Smallest source

```json
{
  "name": "My server",
  "search": {
    "url": "https://books.example/api/search?q={query}",
    "items": { "json": "results" },
    "fields": {
      "title": { "json": "title" },
      "author": { "json": "authors.0.name" },
      "id": { "json": "id" }
    }
  },
  "download": "https://books.example/files/{id}.epub"
}
```

## Everything at once

This one signs in with a form and a hidden token, looks like Chrome, searches by JSON and
follows a detail page:

```json
{
  "name": "My private library",
  "about": { "en": "Books of our reading group" },
  "impersonate": "chrome",
  "headers": { "Accept-Language": "de-DE,de;q=0.9" },
  "cookies": { "layout": "list" },
  "params": { "client": "shelf" },
  "timeout": 60,
  "start": [
    {
      "url": "https://books.example/login",
      "fields": { "csrf": { "css": "input[name=csrf]", "attr": "value" } }
    },
    {
      "url": "/login",
      "data": { "csrf": "{csrf}", "user": "mara", "password": "secret" },
      "fields": { "token": { "cookie": "token" } }
    }
  ],
  "search": {
    "url": "https://books.example/api/search",
    "headers": { "Authorization": "Bearer {token}" },
    "json": { "text": "{title}", "languages": ["{language}"], "limit": 20 },
    "items": { "json": "data.books" },
    "fields": {
      "title": { "json": "name" },
      "author": { "json": "author" },
      "cover": { "json": "image" },
      "format": { "json": "type", "default": "epub" },
      "page": { "json": "link" }
    }
  },
  "steps": [
    {
      "url": "{+page}",
      "fields": {
        "file": { "css": "a.download", "attr": "href" },
        "size": { "css": ".size", "regex": "(\\d+) bytes", "default": "0" }
      }
    }
  ],
  "download": "{+file}",
  "languages": ["de", "en"]
}
```

## The source

| Name | Default | Meaning |
|---|---|---|
| `name` | required | Name in the app |
| `about` | none | Description by language code |
| `search` | required | A [request](#requests) with `items` and at least the field `title` |
| `steps` | none | List of requests for each book |
| `download` | required | Address of the file, or a [request](#downloads) |
| `cover` | none | Address of a cover, if the search has none |
| `format` | `epub` | Format of the files, unless a field `format` says otherwise. `auto` [detects it](#formats) |
| `languages` | all | Language codes the source has books in |

### Formats

With `"format": "auto"` Shelf looks at the file it gets: the name in `Content-Disposition`, the
`Content-Type`, the ending of the address, and in any case the file itself. Use it if a server
has books in several formats and does not say which in the search. A web page counts as a book
only if `Content-Disposition` names it `.html`, because it is usually an error.

An audio format such as `mp3` makes it a source of audiobooks. It then needs a step with the
field `recording`, see [`librivox.json`](../app/src/main/assets/sources/librivox.json).

### Session

These belong next to `name` and apply to every request:

| Name | Default | Meaning |
|---|---|---|
| `impersonate` | none | `"chrome"` connects like Chrome: TLS, HTTP/2 and headers |
| `headers` | none | Headers |
| `cookies` | none | Cookies to begin with. The server can change them |
| `params` | none | Parameters added to each address |
| `auth` | none | `["username", "password"]` for basic authentication |
| `proxy` | system | `http://`, `socks5://` or `socks5h://` address, without a login |
| `verify` | `true` | `false` accepts any certificate, like a self-signed one |
| `timeout` | `120` | Seconds for one request. Downloads may take longer |
| `start` | none | Requests that open the session |

`headers`, `cookies`, `params` and `auth` go only to the host in the address of `search`, also
after redirects. Cookies set by a server go back to that server.

With `verify` off, anyone in the same network can read and change what you load, passwords
included. Use it only at home.

The fields of `start` can be used everywhere. When the server answers 401 or 403 later, Shelf
opens the session again and repeats the search once. The session ends with the app.

### Impersonating Chrome

Some servers turn away everything that is not a browser, and recognise it by how it connects.
`"impersonate": "chrome"` makes requests look like Chrome on a Mac and adds a `Referer`. It
does not run JavaScript, but a source can solve a [proof of work](#proof-of-work) itself.
Captchas stay closed. Leave it out if the source works without.

Shelf uses the Chromium network library that Android has built in since version 14. On older
devices, with an own `proxy` or with `verify` off, only the headers are those of Chrome, which
is enough for some servers.

## Requests

For `search`, `steps`, `start` and [`download`](#downloads):

| Name | Default | Meaning |
|---|---|---|
| `url` | required | Address. After the first request it may be relative |
| `method` | `GET`, with content `POST` | `GET`, `HEAD`, `POST`, `PUT`, `PATCH`, `DELETE` or `OPTIONS`. `GET` and `HEAD` have no content |
| `params` | none | Parameters added to the address |
| `headers` | none | Headers. They replace those of the session with the same name |
| `cookies` | none | Cookies for this request only. They replace those of the session with the same name |
| `data` | none | Form fields |
| `json` | none | JSON of any shape |
| `body` | none | Text as it is, sent as a form unless a header says otherwise |
| `allow_redirects` | `true` | `false` stops at the redirect, to read its headers |
| `items` | in `search` | [Rule](#rules) that finds the books |
| `fields` | none | Rules by name. Each fills a [variable](#variables) |

Use one of `data`, `json` and `body`. A step ends the search for a book if one of its fields
finds nothing and has no `default`.

`headers` and `cookies` of a request may contain variables, those of the session may not. They
follow redirects on the same server. To another one only `Accept`, `Accept-Encoding`, `Range`
and `User-Agent` go along.

### Status codes

Any status is fine as long as the rules of the request find what they look for, so a challenge
sent with 403 or 503 can be read like any page. An error status counts only if `items` or a
field finds nothing, or if the request has no rules. A field with a `default` always finds
something. `download` needs a 2xx status.

### Downloads

Often the address is enough:

```json
"download": "https://books.example/files/{id}.epub"
```

If the server wants more, write a request, with everything from the table above except `items`,
`fields` and `allow_redirects`:

```json
"download": {
  "url": "{+file}",
  "headers": { "X-Token": "{token}" },
  "cookies": { "pass": "{answer}" }
}
```

It may use every variable found before, like the answer to a [proof of work](#proof-of-work)
in `steps`. For audiobooks it can only be an address.

## Rules

A rule picks text from a page. Its parts apply in this order, each on what the one before
found:

| Name | Picks |
|---|---|
| `header` | A header of the answer, instead of the page |
| `cookie` | A cookie the answer set, instead of the page |
| `css` | Elements, by [selector](https://jsoup.org/cookbook/extracting-data/selector-syntax). XML works too |
| `json` | A value, by path: `data.books.0.title`. `.` is everything |
| `attr` | An attribute. Links become absolute |
| `unless` | Drops everything that matches this regular expression |
| `regex` | The first group, or the whole match. [RE2 syntax](https://github.com/google/re2/wiki/Syntax) |
| `default` | This text if nothing was found |
| `pow` | Solves a [proof of work](#proof-of-work), instead of the page. Stands alone |

`items` returns all matches, a field the first one.

Some fields have a meaning:

| Field | Meaning |
|---|---|
| `title` | Required in `search`. Books with another title are dropped |
| `author` | Books by someone else are dropped |
| `cover` | Address of an image |
| `format` | Format of this file, like `pdf` or `application/pdf` |
| `size` | Size in bytes |
| `skip` | Drops the book if it finds anything |
| `recording` | Tracks of an audiobook |

## Proof of work

Some servers let you in only after your device has calculated for a moment: they send a
challenge, and you look for a number that gives it a rare hash. `pow` counts up from 0 until
the hash fits:

```json
"start": [
  {
    "url": "https://books.example/challenge",
    "fields": {
      "challenge": { "json": "challenge" },
      "difficulty": { "json": "difficulty" },
      "answer": {
        "pow": {
          "hash": "sha256",
          "text": "{challenge}{number}",
          "bits": "{difficulty}"
        }
      }
    }
  },
  {
    "url": "/verify",
    "data": { "challenge": "{challenge}", "answer": "{answer}" }
  }
]
```

Many servers send the challenge with an error like 403 or 503. That works by itself, see
[status codes](#status-codes).

| Name | Default | Meaning |
|---|---|---|
| `hash` | `sha256` | `md5`, `sha1`, `sha256`, `sha384` or `sha512` |
| `text` | required | What to hash, as UTF-8. Must contain `{number}`, the number to find |
| `bits` | none | The hash starts with this many zero bits |
| `zeros` | none | The hash starts with this many zeros, written as hex |
| `digest` | none | The hash starts with this hex text, or is it |
| `at` | `0` | Byte of the hash where `digest`, `bits` or `zeros` begins. `0x` reads it as hex |
| `result` | `{number}` | What the field becomes. `{hash}` is the hash that fits, as hex |

Use one of `bits`, `zeros` and `digest`. Every value is text and may contain variables, also
those of fields above it in the same request.

| The server wants | Write |
|---|---|
| SHA-1 with 20 zero bits, like Hashcash | `"hash": "sha1", "text": "{challenge}{number}", "bits": "20"` |
| 4 zeros in the hex hash, and that hash back | `"text": "{challenge}{number}", "zeros": "4", "result": "{hash}"` |
| The number behind a salted hash, like ALTCHA | `"text": "{salt}{number}", "digest": "{challenge}"` |
| Challenge and number together | `"text": "{challenge}{number}", "bits": "16", "result": "{challenge}{number}"` |
| `c0de` at a place the first hex digit of the challenge names | `"text": "{challenge}{number}", "digest": "c0de", "at": "0x{first}"`, with a field `first` above: `"regex": "[0-9a-f]"` on the challenge |

Each further bit doubles the work. Shelf gives up after a minute. Put `pow` in `start` or
`steps`: in `search` it would run for every book found.

## Variables

`{name}` inserts a variable. In `url`, `download`, `cover` and `body` it is URL-encoded, and
`{+name}` inserts it as it is, for example for whole links. In `params`, `headers`, `data` and
`json` both insert the plain value, and Shelf encodes it where needed.

| Variable | Example |
|---|---|
| `{query}` | `Die Verwandlung Franz Kafka` |
| `{title}` | `Die Verwandlung: Erzählung` |
| `{titleWords}` | `die verwandlung` |
| `{titleTerms}` | `die verwandlung`, keeps apostrophes |
| `{author}` | `Franz Kafka` |
| `{surname}` | `kafka` |
| `{language}` | `de` |
| `{language3}` | `ger` |
| `{languageCode}` | `deu` |
| `{languageName}` | `German` |
| `{languageNameLower}` | `german` |
| `{isbn}` | `9783150099001`. Tries up to five ISBNs, one by one |
| `{isbns}` | All ISBNs with commas |

A search by ISBN keeps every result, whatever its title.

## Coming from Python

| `requests.Session` of curl_cffi | Source |
|---|---|
| `Session(impersonate="chrome")` | `"impersonate": "chrome"` |
| `headers`, `cookies`, `params`, `auth`, `proxy`, `verify`, `timeout` | The same names |
| `session.get(url, headers={…}, cookies={…})` | `"headers": {…}, "cookies": {…}` in the request |
| `session.post(url, data={…})` | `"data": {…}` |
| `session.post(url, json={…})` | `"json": {…}` |
| `session.put(url)` | `"method": "PUT"` |
| `allow_redirects=False` | `"allow_redirects": false` |
| `response.raise_for_status()` | [By itself](#status-codes), if the rules find nothing |
| `response.cookies["token"]` | `{ "cookie": "token" }` |
| `response.headers["Location"]` | `{ "header": "Location" }` |
| `response.json()["books"]` | `{ "json": "books" }` |
| A loop over `hashlib.sha256(…)` | [`pow`](#proof-of-work) |

Not there: other browsers, own TLS fingerprints (`ja3`, `akamai`), client certificates, file
uploads and WebSockets.

## Before you share it

Exported files contain your headers, cookies, passwords and tokens. Remove them first.

To offer a source to everyone, add it to
[`assets/sources/`](../app/src/main/assets/sources) with an `about` in English and open a
pull request, see [CONTRIBUTING.md](CONTRIBUTING.md). `RecipeStep`, `Recipe` and `Pick` in
[`data/Recipes.kt`](../app/src/main/java/dev/tn3w/shelf/data/Recipes.kt) define the format.
