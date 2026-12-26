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

## Known limits

- KOReader sync and servers with HTTP digest sign-in require MD5, which is broken. Use
  them only over HTTPS, and choose a password you use nowhere else.
- Online libraries on your own network may use plain HTTP, which others on that network
  can read. Shelf warns you when you enter a login for one.
