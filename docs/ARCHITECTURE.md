# Architecture and technical notes

Details that used to live in the README. For the friendly overview see the [README](../README.md); for contributing see [CONTRIBUTING.md](../CONTRIBUTING.md).

## Direct mode (built-in)

- Library is send-first: "Send a file" is the primary action, "Send article" sits beside it, search is secondary
- Add books from Android document picker (supports EPUB, PDF, TXT, MOBI, AZW3)
- Sharing into the app (`share/ShareHandler.kt`): one file opens the Add sheet; several files are added, then PageDrop asks "Send N books to your Kindle?"; a shared link opens Send article with the link filled in; shared text becomes a note. Share filters accept EPUB, PDF, TXT, MOBI, AZW/AZW3, FB2, CBZ and DJVU
- Send format (`data/SendFormat.kt`): fresh installs default to "keep as is"; installs updated from an earlier version default to "convert to Kindle format". Either stays in place until the user answers a one-time "Where do you read?" question
- Setup tests the connection before saving it; `ConnectionHints` gives port-specific login advice
- On-device EPUB/PDF/TXT → MOBI conversion with custom MobiWriter engine
- Extraction and persistence of cover images from EPUB files
- Local library with duplicate detection and metadata parsing
- Queue and transfer books to Kindle over SSH/SFTP (see Sending below)
- Automatic thumbnail generation (EXTH UUID-based naming, resize to 330×430, upload to `/mnt/us/system/thumbnails`)
- Kindle library rescan trigger via `lipc-set-prop`
- Transfer history tracking with `lastTransferred` timestamps

## Sending

- `transfer/service/SendCoordinator.kt` owns every send. It is a process-wide singleton that keeps the queue (one send at a time, later requests wait) and exposes state flows for progress and results. `BookViewModel` and `ArticlesViewModel` only ask it to send and observe it, so a send carries on when the screen closes.
- `transfer/service/SendWorker.kt` is a WorkManager `CoroutineWorker` that runs the coordinator's job as a foreground service of type `dataSync`, so Android keeps the process alive. Progress is modelled in `transfer/sftp/SendProgress.kt`.
- `transfer/service/NotificationHelper.kt` posts the progress, sent and failed notifications. The notification permission is asked at the first send, not at launch; sends still work if it is refused.
- What still runs in the ViewModels, before the send: format conversion (local MobiWriter or the optional server) in `BookViewModel`, and article extraction and MOBI building in `ArticlesViewModel`.

## Find a book

- Built-in sources (`SourceKind` in `discover/Models.kt`): Project Gutenberg, Standard
  Ebooks, Internet Archive, Digital Library of India, Open Library, Hindi and English
  Wikisource, Hindwi, Rekhta, Faded Page and ManyBooks. User-added OPDS catalogs and
  browser downloads ("Website downloads") are the other two kinds.
- Languages & regions (`discover/Regions.kt`, Settings -> Book sources): a region group
  holds its own built-in sources and website shortcuts, and they are searched or listed
  only while the group is on. Groups are India (Hindi & Urdu: Digital Library of India,
  Hindi Wikisource, Hindwi, Rekhta, ePustakalay) and Brazil (Portuguese: SciELO Brasil,
  Redalyc, BDTD, Portal Domínio Público, Biblioteca Brasiliana USP, Lume/UFRGS). They
  start off unless they match the phone's region or one of its languages. Sources outside
  a group are always available, and each can be switched off.
- Gutenberg falls back to its official search and edition pages when Gutendex
  cannot respond. Faded Page uses its public title-search form and resolves the
  actual EPUB/MOBI/PDF/TXT links on the chosen edition before downloading. Its
  required session cookie stays in memory and is sent only to its HTTPS host.
- Hindi and other scripts retain their letters and vowel marks for ranking,
  duplicate detection, and matching against the phone library. Different languages
  and unresolved Archive editions remain separate.
- Open Archive editions resolve their actual file list before downloading. EPUB
  downloads are checked for their ZIP structure, EPUB mimetype, and container.
- Hindwi, Rekhta, ManyBooks, and Wikisource results open their websites. Wikisource
  exports can be blocked or incomplete depending on the book's chapter structure;
  PageDrop does not guess a downloadable edition. Open Library borrowing also
  stays on its website; open editions are checked for direct downloads.
- Website shortcuts below results (`discover/BookWebSearch.kt`): ePustakalay, Global Grey,
  the Brazilian repositories above, and the website of any built-in source that failed.
  Anna’s Archive and OceanofPDF shortcuts appear only when "Shadow-library shortcuts" is
  turned on in Settings -> Book sources (off by default); the list is filtered at render
  time, so the toggle applies to cached results too. These and source detail links open in PageDrop's
  browser, where the user can browse editions, sign in if needed, and complete website
  verification. OceanofPDF opens its homepage for manual search. Access still depends on each site.
- Server conversion: book files, covers and article links are sent to the conversion
  server only after the one-time upload notice (`ServerUploadConsent`) is accepted. Every
  upload path (Add book sheet, shared links, Articles tool, import conversion) calls
  `PageDropApiClient.confirmUpload()` before any request, including anonymous sign-in. Declining
  switches the server off and converts MOBI on the phone; server-only output formats are not uploaded.
  The "deleted 24 hours after the job" copy relies on the server-side retention job being deployed.
- Tapping a supported book download opens the book sheet with editable title and
  author. Choose Send to Kindle to download, validate, import and convert EPUB, then
  continue into the existing transfer flow; Add to library keeps the original format.
  The downloader uses the browser's user agent and live cookies for each destination,
  including redirects, without forwarding another host's cookies or full referring URL.
  Expired verification can be retried by reopening the source for a fresh download.
  Website guesses never silently reuse an existing library edition.
- Supported website downloads are HTTPS EPUB/MOBI/AZW3/PDF/TXT links or file attachments.
  Blob URLs, DRM readers, and pages without downloadable files remain unsupported.
  No JavaScript-to-native bridge, file access, or certificate-error bypass is enabled.
- Sources can be switched off in Settings → Book sources. Existing switches are
  preserved when new sources are introduced, including an explicit all-off choice.
- Book details lookups (`metadata/`) always ask Open Library. Google Books is optional
  (Settings -> Book details); it starts on, except in builds made with
  `-PPAGEDROP_GOOGLE_BOOKS_DEFAULT=false` (the F-Droid build).

Run the discovery regression tests with `./gradlew testDebugUnitTest --tests
'app.pagedrop.discover.*' --tests 'app.pagedrop.ui.discover.*'`. Real-site checks
are opt-in: `PAGEDROP_LIVE=1 ./gradlew testDebugUnitTest --tests
'app.pagedrop.discover.LiveSmokeTest.indianSourcesAndRealArchiveEpub'`.
For English searches and real EPUB downloads, use `PAGEDROP_LIVE=1 ./gradlew
testDebugUnitTest --tests 'app.pagedrop.discover.LiveSmokeTest.englishSourcesAndRealEpubDownloads'`.

The Android WebView regression tests run on a connected device with
`./gradlew connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=app.pagedrop.ui.discover.SourceBrowserScreenTest`.
They exercise English links, Hindi extensionless attachments, session cookies and
in-app review using local fixtures. Live website CAPTCHAs require user interaction.

## Tools suite

- **Screensaver Optimizer** — pick any image, select Kindle model, auto crop/resize/grayscale, upload to LinkSS; upload is allowed only after the screensaver-hack folder is found on the Kindle
- **Font Installer** — curated catalog of e-ink-tuned fonts, download/validate/install to Kindle and KOReader paths; shows "Installed" only after the copy succeeds
- **Dictionary Installer** — StarDict catalog, tar.bz2 extraction, install to KOReader dict paths
- **Device Dashboard** — read firmware/space/battery/jailbreak status, trigger rescan, reboot, repair recipes under a collapsed "Advanced tools" section (lives in the Kindle tab, `ui/kindle/KindleScreen.kt`)
- **Highlights (KOReader Sync Broker)** — scan `.sdr` folders, parse Lua metadata and highlights, and show them (read-only; nothing is saved on the phone)
- **Article Sideloading** ("Send article", opened from the Library) — share URL, extract readable content, build MOBI, transfer directly to Kindle

## Server-assisted mode

- Optional PageDrop conversion server (Supabase project plus a Calibre worker, see `server/`)
- Per-file decision: skip backend for already-compatible formats
- `server/PageDropApiClient.kt` talks to Supabase directly with OkHttp and
  kotlinx.serialization; there is no Supabase SDK and no `/v1/...` REST API
- Flow: anonymous sign-in (`/auth/v1/signup`), the `create-job` Edge Function, upload to
  the `sources` Storage bucket, PATCH the job to `pending` through PostgREST, poll
  `/rest/v1/jobs`, download the result from the `artifacts` bucket
- Convert and article jobs both go through `create-job` (`jobType` is `convert` or `article`)

## Architecture overview

- Android app: Kotlin, Jetpack Compose, Material 3
- Architecture: MVVM + Repository, Hilt DI, Room persistence
- Navigation: Navigation3 (type-safe nav keys). Two tabs, Library and Kindle. Extras is a pushed screen opened from Kindle → More; it lists Screensavers, Fonts, Dictionaries and "View highlights on your Kindle"
- Transfer: JSch SSH/SFTP
- Local conversion: custom PalmDOC/LZ77 MobiWriter, epublib, PDFBox
- HTTP client: OkHttp with kotlinx.serialization (JSON)
- Image loading: Coil

### Package structure

```
app/src/main/java/app/pagedrop/
├── converter/     EPUB/PDF/TXT → MOBI conversion, MobiWriter, ConversionResult
├── data/          Room database, BookRepository, KindleSettings, send formats, Hilt modules
├── discover/      Book search: sources, OPDS, downloader, region groups (Regions.kt), website shortcuts
├── metadata/      Book details: embedded metadata, Open Library / Google Books lookup, ranking, writers
├── server/        PageDrop API client (Supabase over OkHttp), settings, upload consent
├── share/         Files and links shared into the app
├── security/      Safe file handling, secret storage
├── tools/         Non-UI logic per tool: articles, dashboard, dictionaries, fonts, screensavers, sync
├── transfer/
│   ├── discovery/ Finding the Kindle on the network
│   ├── sftp/      KindleSftpClient, SendProgress
│   ├── ssh/       Client key, host keys, SSH session
│   ├── service/   SendCoordinator (queue, state), SendWorker (foreground service), NotificationHelper
│   └── thumbnails/ KindleThumbnailGenerator
├── update/        Self-update check, APK verification, update prompts
└── ui/
    ├── book/        Library, add/edit sheets, send UI (sends run in SendCoordinator)
    ├── components/  Shared pieces (BookCover, HairlineCard, ScreenChrome, StatusLine)
    ├── connection/  Kindle connection screen
    ├── discover/    Find a book, result sheet, in-app source browser, OPDS catalog
    ├── kindle/      Kindle tab: device dashboard and on-device books (KindleScreen)
    ├── onboarding/  Setup and "Kindle ready" flow
    ├── settings/    Settings, Book sources, server upload notice
    ├── shell/       Main shell and tab navigation
    ├── theme/       Material 3 color scheme, typography
    ├── tools/       ExtrasScreen plus one screen and ViewModel per tool
    │                (articles, dictionaries, fonts, screensavers, sync = highlights;
    │                dashboard has a ViewModel only, its UI is the Kindle tab)
    ├── update/      Update prompt cards
    ├── MainActivity.kt
    ├── Navigation.kt
    └── NavigationKeys.kt
```

### Tests

About 90 unit test files under `app/src/test/java/app/pagedrop/`, grouped like the
main packages: converter, data, discover, metadata, security, server, share, tools,
transfer, ui (ViewModels and screens) and update. Instrumented tests (3 test classes
plus the Hilt runner and a test database module) are under
`app/src/androidTest/java/app/pagedrop/`: navigation, the library screen and the in-app
source browser.

```
./gradlew testDebugUnitTest          # all unit tests
./gradlew connectedDebugAndroidTest  # instrumented tests, needs a device or emulator
```

Server tests (migrations, worker, `create-job`) are listed in
[server/README.md](../server/README.md#tests).
