# HeraScan — on-device document scanner for Android

> Turkish: [README.tr.md](./README.tr.md)

**Scan paper, get a PDF, read it back. Nothing leaves the phone.**

HeraScan is a single-activity Jetpack Compose app that turns a camera pass or a gallery image into a multi-page PDF, reads text out of it offline with ML Kit, and keeps the result in a local history you can reopen, rename or delete.

Every step — scanning, OCR, history — runs on the device. There is no account, no upload, no server.

![HeraScan · empty home](./docs/screenshots/01-home.png)

---

## Contents

- [What it does](#what-it-does)
- [Screens, one by one](#screens-one-by-one)
  - [1. Home](#1-home)
  - [2. Scan result](#2-scan-result)
  - [3. Crop and rotate](#3-crop-and-rotate)
  - [4. Name the document](#4-name-the-document)
  - [5. History](#5-history)
  - [6. PDF viewer](#6-pdf-viewer)
- [Install](#install)
- [Permissions](#permissions)
- [Where files go](#where-files-go)
- [Build from source](#build-from-source)
- [Known limits](#known-limits)
- [License](#license)

---

## What it does

| Capability | Detail |
|---|---|
| **Document scanner** | ML Kit Document Scanner, FULL mode, gallery import, up to 1,000 pages per document with append support |
| **Outputs** | JPEG per page and a combined PDF (up to 1,000 pages / 1 GB) |
| **Offline OCR** | on-device Latin text recognition, with page-level results saved in history |
| **PDF viewer** | in-app paging through the scanned PDF |
| **Save and share** | PDF and OCR text to `Documents/HeraScan`, share via FileProvider |
| **History** | search titles and recognized text, open the matching PDF page, rename or delete |
| **PDF import** | open a PDF from the file picker or another Android app |
| **Searchable PDF export** | add selectable text and optionally reduce image size while keeping the original |
| **Local backup** | export an unencrypted ZIP and preview an additive restore |
| **Smart naming** | rename dialog with a localized date and time in the default name |
| **Cache hygiene** | temporary sharing files older than 24 hours are removed when the app opens |
| **Languages** | 13 interface languages, with English as the first-launch default |
| **Material 3** | Compose, Coil for thumbnails, dynamic colour off for a stable look |

---

## Screens, one by one

### 1. Home

![Home](./docs/screenshots/01-home.png)

The empty state, and the app's only screen with no document loaded.

- **Header** — logo, `HeraScan`, and the running version (`v0.6.2`).
- **Empty illustration** — *"No Documents Scanned Yet"*, then the hint *"Take a photo or pick from gallery"*.
- **New Scan** — the blue action button, bottom right.

Tapping either the illustration or **New Scan** hands off to ML Kit's scanner. There is no in-app camera preview to learn: the system UI does the capture, cropping and filtering.

### 2. Scan result

![Scan result](./docs/screenshots/02-scan-result.png)

Once a scan is saved, the result card becomes the top of the screen.

- **CURRENT SCAN** — the document name, page count and page thumbnails.
- **PDF block** — the generated file (`Document 27 October 2026 03:10.pdf`), its page count and **View PDF**.
- **ACTIONS** — four paths, each with the destination under it:
  - **Share PDF** → *Choose app*
  - **Save PDF** → *Documents/HeraScan*
  - **Share Image** → *First page*
  - **View PDF** → *In-app*
- **Read Text** — *Extract text with OCR · AI-powered*, the offline OCR pass over every page.

Each action names where it lands, so nothing has to be guessed before tapping.

### 3. Crop and rotate

![Crop and rotate](./docs/screenshots/03-crop-rotate.png)

ML Kit's review step, before the pages are committed.

- **Filters** — the colour and contrast presets applied to the page.
- **Crop & rotate** — per-page corner adjustment and rotation.
- **Page strip** — `Page 1 of N`, add another page, or delete one.
- **Discard scans** — throws the whole batch away.
- **Next** — accepts the batch and moves to naming.

The capture is deliberately left to ML Kit: edge detection and perspective correction are its job, and the app does not re-implement them.

### 4. Name the document

![Name the document](./docs/screenshots/04-name-document.png)

The naming dialog that closes a scan.

- **Title** — *Name Your Document*.
- **Hint** — *"Give it a meaningful name to find it easily later"*.
- **Default** — a localized name with the scan date and time (`Document 27 October 2026 03:06`).
- **Cancel** / **Save**.

The name becomes the PDF filename and the history entry, so the default is readable rather than a random identifier.

### 5. History

![History](./docs/screenshots/05-history.png)

The home screen once documents exist.

- **SCAN HISTORY** — a paged grid of scans, newest first, page size 20.
- Each tile shows the first-page thumbnail, the document name and the date (`27 Oct 2026`).
- **Long-press or the overflow menu** lets you add pages, rename, or delete an entry after confirmation.

History is a Room table plus Paging 3, so a long archive stays cheap to scroll: it does not load every row to render the first screen.

### 6. PDF viewer

![PDF viewer](./docs/screenshots/06-pdf-viewer.png)

The in-app reader, reached from **View PDF** on the result card or from a history entry.

- **Page indicator** — `Page 1 / 2`.
- **Vertical paging** — one page per screen, swipe between them.
- **No editing** — the viewer reads; to change a document you rescan it or delete it.

Opening a scan here is the fastest check that the PDF is readable before sharing it.

---

## Install

HeraScan ships as an APK:

1. Copy `HeraScan-0.6.2.apk` to the device.
2. Allow installation from that source when prompted.
3. Open the app and start a scan through the Google Play services scanner.

Requires Android 7.0 (API 24) or newer and Google Play services for scanning.

## Permissions

| Permission | Why |
|---|---|
| **Camera** | capturing pages, through ML Kit's scanner UI |
| **Storage** | Android 7–9 requests write permission for exports to `Documents/HeraScan` |
| **First-time setup** | Google Play services may need a network connection to download the scanner module |

No account, no analytics, no crash reporting.

## Where files go

| Artifact | Location |
|---|---|
| Exported PDF | `Documents/HeraScan` |
| OCR text | `Documents/HeraScan` |
| History | app-internal Room database, with PDFs and page images in app-private storage |
| Temporary sharing copies | app cache, removed on startup after 24 hours |

Deleting a history entry removes the app's record; files already saved to Documents stay where they are.

## Build from source

Requirements: JDK 17, Android SDK 35, Gradle wrapper in the repo. Set `sdk.dir` in `local.properties` to your Android SDK path.

```powershell
./gradlew test lint assembleDebug
```

Release APK:

```powershell
./gradlew assembleRelease
```

Local release signing reads `keystore.properties`. Release builds require signing configuration and fail without `keystore.properties` or `HERASCAN_RELEASE_KEYSTORE`. The GitHub release workflow uses the `HERASCAN_KEYSTORE_BASE64`, `HERASCAN_STORE_PASSWORD`, `HERASCAN_KEY_ALIAS` and `HERASCAN_KEY_PASSWORD` repository secrets. Use the same release key as existing installations.

## Known limits

- **The package id is `com.seninadin.herascan`.** It is the app's identity on the device: changing it would make every existing install a separate app and break updates. It is unrelated to the source repository name.
- **OCR is Latin only.** Other scripts need a different ML Kit recogniser.
- **No in-app camera.** Scanning goes through Google's ML Kit scanner UI; a device without Google Play services cannot scan.
- **Local backup is manual.** Create and verify a backup before uninstalling or switching devices. It contains the documents and recognized text, so choose a trusted destination.
- **No batch export.** Documents are shared one at a time.

## License

MIT — see [LICENSE](./LICENSE).
