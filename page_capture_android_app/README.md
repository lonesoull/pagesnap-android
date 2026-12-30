# PageSnap Agent — Dedicated Android App (Kotlin + GitHub Auto-Updates)

Captures every page across any Android app (including Incognito browsers when allowed) with an always-on-top **live session screenshot counter**, **triple-tap edge strip + Volume-Down button** on-demand triggers, **auto page-change & auto-scroll**, **single-PDF export** to `Downloads/PageSnap/`, and **GitHub Releases in-app updates** on open/refresh.

## 1. Build Your First APK on GitHub (No Android Studio Required)
1. Create a new GitHub repository (public, so the in-app updater can read releases without a token).
2. Unzip `page_capture_android_app.zip` and push all files (including `.github/workflows/build_release_apk.yml`) to the `main` branch.
3. **(Recommended once for seamless in-place updates)** Generate a persistent keystore so Android lets new versions install right over old ones without uninstalling:
   ```bash
   keytool -genkey -v -keystore release.keystore -alias pagesnap -keyalg RSA -keysize 2048 -validity 10000
   base64 -w 0 release.keystore
   ```
   Add four GitHub Repository Secrets (*Settings → Secrets and variables → Actions*):
   - `KEYSTORE_BASE64` (the base64 output)
   - `KEYSTORE_PASSWORD`
   - `KEY_ALIAS` (`pagesnap`)
   - `KEY_PASSWORD`
4. Open the **Actions** tab → **Build & Release Android APK** → click **Run workflow** (e.g., `1.0.0`).
5. Download `PageSnap-v1.0.0.apk` from **Releases** onto your Android phone and install it.

## 2. How Automatic Updates Work
- Open the app, enter your `username/repo` under **GitHub Direct Updates**, and grant **Install Updates**.
- Whenever you push a new tag (e.g. `v1.0.1`) or run the GitHub workflow with a higher version number, **reopening the app or tapping Refresh** automatically detects the new release, downloads the APK, and opens Android's one-tap **Update** prompt. *(Android requires that single tap for sideloaded apps for OS security.)*

## 3. Incognito Mode on Android Chrome
- Open `chrome://flags/#incognito-screenshot` in Chrome on Android, set it to **Enabled**, and relaunch Chrome so Android allows screen capture in Incognito tabs.
