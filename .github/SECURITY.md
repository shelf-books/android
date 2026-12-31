# Security Policy

## Supported versions

The latest release only.

## Reporting a vulnerability

Report privately through
[GitHub Security Advisories](https://github.com/shelf-books/android/security/advisories/new).
Please do not open a public issue.

Include the affected version, steps to reproduce and the impact you see. Expect a first
reply within seven days and a fix or a plan before any public disclosure.

## Scope

Shelf stores everything on the device. It downloads catalogues over HTTPS and checks
their SHA-256, and Android checks the signature of app updates.
Relevant reports: data leaving the device, APK or catalogue integrity, file handling in
the reader, unsafe intent or storage access.

## What you can expect

- No account, ads or tracking. Your library stays on your phone unless you use a feature
  that sends it, such as backups, KOReader sync or sharing it with your other devices.
- Offline mode blocks every request the app makes.
- A book file, catalogue, source or backup cannot run code, read other files or change
  books it does not belong to.
- Sign-ins are left out of the backups you export and of Android's cloud backup.

Shelf does not protect against someone who controls your unlocked phone or Android itself.
It cannot judge whether an online library you add is honest.

## How Shelf is protected

Everything that comes from outside is untrusted:

| From outside | What could go wrong | Protection |
|---|---|---|
| Book files | Crafted files crash the reader or fill the storage | Kotlin parsers with limits on unpacked size; Android itself draws PDFs. The RAR reader is C and is fuzzed with AddressSanitizer on every change |
| Online libraries and sources | Endless answers, slow rules, passwords sent to the wrong server | Limits on size and time. Sign-ins go only to the server they belong to |
| Catalogues and models | Replaced downloads | HTTPS and SHA-256 |
| App updates | A foreign APK | Android installs an update only with the same signing key |
| Backups and sync | Paths outside the library | File names are checked before use |
| Other devices | Reading or changing a library without permission, faked or broken packets | Each device proves its own key, and pairing needs a code that is valid for five minutes. All traffic is encrypted from device to device. Limits on size, number and time |
| Relays between devices | Reading along | They only pass on encrypted data, and see which devices talk, their addresses and how much they send |
| Other apps | Misuse of what Shelf opens to them | Only opening and sharing files, and media playback, are open to them |

The design keeps the attack surface small: only relays between devices are servers, no code
loaded at runtime, and Android's sandbox around the whole app. A web view draws only the
pages of fixed-layout books, without scripts, internet or access to other files. Native
code is built with stack protection, fortified functions and read-only relocations. CodeQL
and Semgrep check every change. The libraries and the copy of libarchive are checked for
known vulnerabilities every week.

## Verify a release

The APKs are signed with the key whose certificate has this SHA-256:

```
3e2d6f2866c8fa3ea8927ec59747aada5dfd52162fdf087568002095ab654a7d
```

```sh
apksigner verify --print-certs shelf.apk
```

Only the maintainer can create the version tags that start a release, and nobody can move
or delete them. The signing key is available only to the job that builds the release, and
that job cannot change the repository.

F-Droid also builds Shelf from source and publishes it only if the result matches ours.

## Known limits

- Sign-ins are stored unencrypted in the app's private storage, which only Shelf can read.

- The connection between devices (QUIC, TLS 1.3, X25519 and Ed25519 in `app/connect`) is
  our own Kotlin code, because Android has nothing for it and the Rust library was too
  large. It is tested against Java's cryptography and the desktop app, but no independent
  expert has reviewed it.
- A paired device that may change a library can change or delete everything in it. A
  removed device keeps what it already has.
- Direct connections show paired devices each other's network address.
- Someone who floods the app with connections can slow syncing down, but cannot join.
- KOReader sync and servers with HTTP digest sign-in require MD5, which is broken. Use
  them only over HTTPS, and choose a password you use nowhere else.
- Online libraries on your own network may use plain HTTP, which others on that network
  can read. Shelf warns you when you enter a login for one.
