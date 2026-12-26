# HoverPDF

A PDF reader for Android that shows the Hindi or English meaning of whatever you select, in a small card next to the text.

## Install on the phone

1. Copy `HoverPDF.apk` to the phone (USB, Drive, WhatsApp to yourself, anything).
2. Tap it in the phone's Files app and allow "install unknown apps" when asked.
3. Open the app once with internet on. It downloads the Hindi language pack for full sentences (about 30 MB, only once).

Works on Android 7.0 and newer, 32-bit and 64-bit phones.

## Use

| Do this | To get |
| --- | --- |
| Tap a word | Meaning of the word |
| Double tap | Meaning of the whole line |
| Long press, then drag | Any selection on the page |
| Drag the blue handles | Adjust the selection |
| Line / Sentence on the card | Grow the selection |
| हिंदी / English at the top | Choose the language; the app remembers it |
| Moon / sun at the top | Dark or light mode; the app remembers it |
| Double tap on an empty spot, or pinch | Zoom |
| Tap the file name | Go to a page |

The folder button opens PDFs from the phone, Google Drive and any other app that offers files. PDFs can also be opened
from other apps with "Open with > HoverPDF".

## Where the meanings come from

- **Words, both languages:** dictionaries inside the app. No network involved.
- **Lines and sentences in Hindi:** Google ML Kit, running on the phone.
- **Lines and sentences in English:** the harder words of the selection are explained one by one.
- **Scanned pages:** text is recognised on the phone (English letters only).

## Build

```
./gradlew :app:testDebugUnitTest :app:assembleRelease
```

Needs JDK 17 or newer and the Android SDK (path in `local.properties`). The result is
`app/build/outputs/apk/release/app-release.apk`. Keep `signing/hoverpdf.jks`: updates only install over the old
version if they are signed with the same key.

`tools/build_dictionaries.py` recreates the files in `app/src/main/assets`.

## Sources and licences

- English definitions: Simple English Wiktionary (CC BY-SA), extracted by kaikki.org; Princeton WordNet 3.0 (WordNet licence)
- Hindi meanings: Wiktionary (CC BY-SA), extracted by kaikki.org; github.com/bdrillard/english-hindi-dictionary ("free-use")
- PDF engine: Pdfium through PdfiumAndroid (Apache 2.0 / BSD)
- Translation and text recognition: Google ML Kit (ML Kit terms)
# HoverPDF
