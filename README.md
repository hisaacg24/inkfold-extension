# Inkfold Extension Repository (for Tachimanga, Mihon & Suwayomi)

Source extension repository for **[Inkfold](https://mnim.app/manga)** (`https://mnim.app/manga`), compatible with **Tachimanga (iOS)**, **Mihon (Android)**, **Suwayomi-Server**, and Tachiyomi forks.

## Features

- **Full Inkfold Catalog (~76,500+ titles)** across MangaKatana, MangaDex, and MangaBat in 33 languages.
- **Low-Memory Streaming Catalog Parser** — streams `/manga/catalog` directly without building a large JSON DOM, then caches the compact catalog in memory for 30 minutes (designed for iOS memory limits in Tachimanga).
- **Complete Search & Filters** — search by title, alternate/Japanese title, or exact `id:<bookId>`, plus Type (Manga/Manhwa/Manhua), Sort (Popular, Highest chapter, A–Z, Z–A), Status, Provider, Language, and multi-select Genres.
- **Dual-Generation API Support** — built against `tachiyomix 1.6.0` with both modern suspend methods and legacy `HttpSource` methods, packaged as both a signed `.apk` and a direct JVM `.jar` for Tachimanga/Suwayomi.
- **All Store Index Formats** — publishes `index.pb` (v2 gzipped protobuf), `index.json`, `index.min.json`, and `repo.json`.
- **Automatic MangaDex Fallback Images** — mirrors Inkfold's fallback image retry behavior when a primary image fails.

## How to Host & Add to Tachimanga

### 1. Push to a GitHub Repository

Create a GitHub repository (e.g., `YOUR_USER/inkfold-extension`) and push this repo's `main` branch:

```bash
git remote add origin https://github.com/YOUR_USER/inkfold-extension.git
git push -u origin main
```

GitHub Actions (`.github/workflows/build.yml`) will automatically build the APK & JVM JAR, run unit tests, and publish the ready-to-use extension store to the **`repo`** branch.

*(Recommended for stable updates)* Generate a release signing key once and store it in your repo's GitHub Secrets (`SIGNING_KEY`, `KEY_STORE_PASSWORD`, `ALIAS`, `KEY_PASSWORD`, `RELEASE_FINGERPRINT`):

```bash
keytool -genkeypair -v -keystore signingkey.jks -alias inkfold \
  -keyalg RSA -keysize 2048 -validity 10000
base64 -w0 signingkey.jks  # paste into SIGNING_KEY secret
```

### 2. Add the Repository URL in Tachimanga

In **Tachimanga**:
1. Go to **More → Extension Repositories → + → Add by URL**
2. Paste your published `repo` branch URL:
   - Preferred (v2 protobuf): `https://raw.githubusercontent.com/YOUR_USER/inkfold-extension/repo/index.pb`
   - Legacy JSON fallback: `https://raw.githubusercontent.com/YOUR_USER/inkfold-extension/repo/index.min.json`
3. Install **Inkfold** from the Extensions tab.

### 3. Unlock 24-Hour Chapter Access

Inkfold's catalog browsing and search are public, while reading chapters (`/manga/book/*` and `/manga/pages/*`) requires Inkfold's 24-hour browser pass:

1. Open **Inkfold** in Tachimanga and tap **Open in WebView** (opens `https://mnim.app/manga`).
2. Complete Inkfold's unlock steps in WebView. Tachimanga automatically shares the resulting session cookie with the extension.
3. Return to the app and refresh the manga/chapter list.

*(Alternative)* If you prefer unlocking in Safari on iOS, you can optionally paste your `mnim.app` `Cookie` header into **Extensions → Inkfold → Settings → Session Cookie**.

## Local Development & Building

```bash
# Run unit tests
./gradlew testDebugUnitTest

# Build release APK, JVM JAR, and metadata
./gradlew assembleRelease createReleaseExtensionJar sourceInfo

# Generate the extension store locally into ./store
APKSIGNER=$(ls -d "$ANDROID_HOME"/build-tools/*/ | sort -V | tail -1)apksigner
FP=$("$APKSIGNER" verify --print-certs build/outputs/apk/release/inkfold-extension-release.apk | sed -n 's/.*SHA-256 digest: //p' | head -1)
python3 scripts/publish-repo.py \
  --apk build/outputs/apk/release/inkfold-extension-release.apk \
  --jar build/outputs/jar/tachiyomi-all.inkfold-v1.6.1.jar \
  --icon src/main/res/mipmap-xxxhdpi/ic_launcher.png \
  --info build/source-info.properties \
  --fingerprint "$FP" \
  --base-url "https://raw.githubusercontent.com/YOUR_USER/inkfold-extension/repo" \
  --out store
```
