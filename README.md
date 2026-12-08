# granite-docling-android

An Android app that converts PDFs to Word (.docx) and Markdown on the phone, with no server. It runs IBM's
[Granite Docling V2 500M](https://huggingface.co/ibm-granite/granite-docling-v2-500m) document model through
[llama.cpp](https://github.com/ggml-org/llama.cpp), on the CPU or on the Adreno GPU through OpenCL.

Unofficial. This project is not affiliated with or endorsed by IBM.

**Status: v0.1.0, first version.** The conversion pipeline is tested on a desktop and in the Android emulator
(see *What has been tested*). The arm64 APK builds, but nobody has run it on a phone yet, so the GPU path is
untested. The target test device is a Snapdragon 8 Elite
(SM8750, Adreno 830).

## How it works

```
PDF ──PdfRenderer, 144 DPI──▶ page image ──Granite Docling V2 (llama.cpp + mtmd)──▶ DocLang
DocLang ──DocLangParser──▶ blocks with page positions ──▶ DocxExporter / MarkdownExporter
                                   └── picture and formula regions re-rendered from the PDF at 200 DPI
```

1. Android's built-in `PdfRenderer` draws each page at 144 DPI, the resolution IBM recommends for this model.
2. The model reads the page image and writes [DocLang](https://github.com/doclang-project/doclang), an XML-like
   markup that labels every element (heading, paragraph, list, table, picture, formula, code) and gives its
   position on the page.
3. `DocLangParser` turns that into a document model. It tolerates cut-off or malformed output.
4. Pictures and formulas are cut out of the PDF itself at 200 DPI, so the DOCX gets the original graphics
   rather than anything the model redraws.
5. `DocxExporter` writes Office Open XML directly. From the PDF it takes the page size and orientation, the
   margins, one Word page per PDF page, centred lines, picture widths, caption placement, table cell merges and
   column widths. DocLang has no font information, so the exporter estimates body and heading font sizes from
   the height of each element's box.

## Install

1. Download `granite-docling-android-<version>-arm64.apk` from
   [Releases](https://github.com/MohdPotat/granite-docling-android/releases) and open it on the phone. Android
   asks you to allow installs from your browser or file manager.
2. Open the app and tap **Download model**. It fetches two files, 613 MB in total, from
   [Hugging Face](https://huggingface.co/MohammadAminDHM/granite-docling-v2-500m-llama.cpp), pinned to one commit
   and checked by SHA-256. A broken download resumes where it stopped.
3. **Choose PDF**, then **Convert**, then save the result as **DOCX**, **Markdown** (a zip with the images), or
   **DocLang** (the raw model output).

The app needs Android 12 (API 31) or newer. The release APK contains arm64 code only. Versions 0.x are signed
with a development key; if a later version switches to a dedicated release key, Android will ask you to
uninstall the old version first.

### Copying the model with adb instead

```sh
adb push granite-docling-v2-500m-text-Q4_K_M.gguf granite-docling-v2-500m-mmproj-f16.gguf \
    /sdcard/Android/data/io.github.mohdpotat.gdv2/files/models/
```

Then tap **Verify model** in the app. Open the app once before pushing, because Android creates that folder on
first launch.

## GPU

The app ships llama.cpp's OpenCL backend with the Adreno-specific kernels. It loads the phone's own
`libOpenCL.so` at run time and does not bundle one. When OpenCL or the GPU is missing, or loading on the GPU
fails, the app falls back to the CPU and says so in the log.

The first GPU run compiles the OpenCL kernels for your GPU and caches them in the app's cache folder. Later
runs skip that step. Clearing the app's cache brings the compile back once.

## Benchmarking with adb

The app has a batch mode that runs a whole conversion from the command line and logs timings:

```sh
adb push file.pdf /sdcard/Android/data/io.github.mohdpotat.gdv2/files/in.pdf
adb shell am start -n io.github.mohdpotat.gdv2/.MainActivity \
    --es pdf /sdcard/Android/data/io.github.mohdpotat.gdv2/files/in.pdf \
    --ez gpu true --ei threads 6 --ei pages 3
adb logcat -s gdv2 | grep -E 'GDV2_PAGE|GDV2_DONE'
adb pull /sdcard/Android/data/io.github.mohdpotat.gdv2/files/out/
```

`GDV2_PAGE` lines give per-page render, image encoding plus prompt, and generation times. `GDV2_DONE` gives the
model load time and the total. Optional extras: `--ei maxTokens 8192`.

## What has been tested

| Check | Result |
|---|---|
| Model on desktop CPU, `tools/desktop` harness (i9-13980HX, 8 threads, Q4_K_M) | `samples/sample.pdf` page 1: 448 image tokens, image + prompt 3.8 s, 314 tokens at 84.6 tok/s, 8.0 s wall. Page 2: 6.4 s wall |
| DocLang parser and DOCX / Markdown export | 11 JVM unit tests on the real model output for `samples/sample.pdf` (`app/src/test`) |
| DOCX output | Converted to PDF with LibreOffice 26.2 and checked by eye |
| Android build | arm64 and x86_64 APKs build. The OpenCL backend links against the plain `libOpenCL.so` (checked with `llvm-readelf`), and the APK does not bundle one |
| Android app on the emulator (Android 16, x86_64, CPU only) | Batch mode converted `samples/sample.pdf`: model load 0.9 s, 2 pages in 46.5 s on an emulated CPU without AVX2. DOCX, Markdown zip and DocLang written. Saving through the system file picker produced the same DOCX |
| On a phone, CPU or GPU | **Not tested yet** |

## Build from source

Requirements: JDK 17, Android SDK platform 36, NDK 29.0.13113456, CMake 3.31.6.

```sh
git clone --recurse-submodules --shallow-submodules https://github.com/MohdPotat/granite-docling-android
cd granite-docling-android
./gradlew assembleDebug -Pabis=arm64-v8a      # add x86_64 for the emulator: -Pabis=arm64-v8a,x86_64
./gradlew testDebugUnitTest                   # parser and exporter tests, no device needed
```

`third_party/llama.cpp` is a fork that carries the Granite Docling V2 support from
[llama.cpp PR #33607](https://github.com/ggml-org/llama.cpp/pull/33607), pinned to commit `81efc35`. Move to
upstream llama.cpp once that PR is merged.

### Desktop harness

`tools/desktop` builds `gdv2-convert`, which runs the same engine code on a PNG page:

```sh
cmake -S tools/desktop -B tools/desktop/build -DCMAKE_BUILD_TYPE=Release && cmake --build tools/desktop/build -j
tools/desktop/build/gdv2-convert --text text-Q4_K_M.gguf --mmproj mmproj-f16.gguf --image page.png --cpu -o page.doclang
```

## Code map

| Path | What it does |
|---|---|
| `app/src/main/cpp/docling_engine.cpp` | Loads the model, encodes the page image, greedy decoding |
| `app/src/main/cpp/docling_jni.cpp` | JNI bridge, backend loading, logcat logging |
| `app/src/main/cpp/CMakeLists.txt` | llama.cpp build options: CPU variants, KleidiAI, OpenCL |
| `app/src/main/java/.../doclang/DocLangParser.kt` | DocLang → document model |
| `app/src/main/java/.../export/DocxExporter.kt` | Document model → .docx |
| `app/src/main/java/.../export/MarkdownExporter.kt` | Document model → Markdown + images |
| `app/src/main/java/.../convert/Converter.kt` | Page loop: render, run the model, parse, crop pictures |
| `app/src/main/java/.../engine/ModelFiles.kt` | Model download, resume, SHA-256 check |
| `samples/` | Test PDF, its HTML source and the chart image |

## Limitations

- DocLang carries no fonts, colours or line spacing. The DOCX uses Calibri, with sizes estimated from box
  heights, accurate to about 1 pt.
- Formulas go into the DOCX as pictures cut from the PDF, with the model's LaTeX stored as the picture's
  alt text. Word does not get editable equations.
- The 500M model sometimes labels a code block as plain text. On the sample PDF it did so with the SQL query.
- Password-protected PDFs fail to open.
- Very dense pages can reach the 8192-token limit per page. The log marks such pages `TRUNCATED`.

## Licenses

- This app: MIT, see `LICENSE`.
- llama.cpp: MIT.
- Granite Docling V2 model weights: Apache 2.0, by IBM. The APK does not contain the model. The app downloads
  it at run time.
