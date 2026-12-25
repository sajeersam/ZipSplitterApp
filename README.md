# ZipSplitter (സിപ്പ് സ്പ്ലിറ്റർ)

An Android APK application (Kotlin + Material 3) to **split ZIP files into exact user-specified sizes**, **create ZIP archives**, **unzip `.zip` files**, and **merge/extract split archives** — with full **Malayalam (മലയാളം)** and **English** language support.

## Features / സവിശേഷതകൾ

- **Split ZIP by Custom Size (സിപ്പ് ഫയൽ മുറിക്കുക):**
  - Choose any size in **KB, MB, or GB** (plus quick presets: `1 MB`, `5 MB`, `10 MB`, `25 MB`, `50 MB`, `100 MB`).
  - Live estimated part count preview.
  - Supports both:
    - **Exact Part Split (`.zip.001`, `.zip.002`, …):** Lossless streaming split with exact byte size limit per part.
    - **Standard Split ZIP (`.z01`, `.z02`, …, `.zip`):** PKWARE multi-volume ZIP format compatible with WinRAR, 7-Zip, and ZArchiver.
- **Create ZIP Archive (സിപ്പ് ഉണ്ടാക്കുക):**
  - Compress multiple files or an entire folder.
  - Select compression level (`Store`, `Fast`, `Normal`, `Maximum`).
  - Optional **Split while zipping** toggle to directly output split parts.
- **Unzip & Join Split Parts (അൺസിപ്പ് & യോജിപ്പിക്കുക):**
  - Preview entries inside a `.zip` file before extracting.
  - Built-in **Zip Slip** path traversal protection.
  - Select split parts (`.zip.001/.002…` or `.z01/.zip`) or a folder containing them to **Merge & Unzip** or **Merge to Single `.zip`**.
- **Modern Android Storage & UX:**
  - Saves to `Downloads/ZipSplitter` by default (zero storage permissions needed on Android 10+) or any custom folder via SAF.
  - One-tap **മലയാളം / English** toggle, light & dark mode, progress bar with cancel support, and built-in Share button.

## Download APK

- **Direct Download (Signed v1.0.0 APK — 4.8 MB):** [ZipSplitter-v1.0.0.apk](https://github.com/sajeersam/ZipSplitterApp/raw/main/releases/ZipSplitter-v1.0.0.apk)
- **Releases Page:** [GitHub Releases](https://github.com/sajeersam/ZipSplitterApp/releases)

## Build from Source

```bash
./gradlew testDebugUnitTest
./gradlew assembleRelease
```

Minimum Android version: **Android 7.0 (API 24)** • Target SDK: **Android 15 (API 35)**.
