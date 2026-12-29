# ZeroPlay

**ZeroPlay** — a fast, modern, all-in-one Android & Android TV media player and universal streaming hub built in pure Kotlin + Jetpack Compose.

One player, every ecosystem:

- **Stremio addons** — add any addon URL, browse catalogs, search, and play.
- **CloudStream `.cs3` plugins** — native compatibility layer so existing `.cs3` extensions run directly.
- **SkyStream `.sky` extensions** — scriptable JS providers with full in-app support.
- **Vega & Nuvio providers** — run community scraper ecosystems in-app (see [`docs/VEGA.md`](docs/VEGA.md)).
- **Universal Scrapers** — HTML selector rules and JSON-API scrapers, no code required.
- **IPTV, Manga & Built-in Torrent Engine** — live playlists, manga reading, and infoHash torrent streaming in one app.

> **Credit:** Built and maintained by **[ZEROeRR1](https://github.com/ZEROeRR1/zeroplay)**, based on the original **[Hikari](https://github.com/codegeasse1/hikari)** by **[codegeasse1](https://github.com/codegeasse1)**.

---

## ✨ Key Features & Enhancements

### Player & Playback
- **Clean Player UI** — streamlined controls with the most-used actions one tap away, customizable buttons, icon sizing, and gestures.
- **Adaptive Server Ranker & Smart Discovery** — remembers your last working server at the top of full search and ranks reliable streams first.
- **Server Exclusion Filters** — hide heavy `4K / 2160p / UHD`, `CAM / TS`, or `3D` releases with automatic fallback when nothing else is available.
- **Fresh Stream Recovery & Network Stability** — automatic stream refresh, OkHttp secure link handling, and slow-connection tuning.
- **Video Enhance & Audio Boost** — GPU color-grading presets (including custom presets), default quality/audio preferences, and 200% volume boost.
- **Focused Playback Behavior** — clean session handling without unwanted auto-PiP or background audio bleed.

### Downloads & 1DM+ Integration
- **Multithreaded Built-in Downloader** — faster parallel downloads with configurable concurrency.
- **Direct 1DM+ & External Downloader Support** — seamless handoff to **1DM+**, **ADM**, and other managers.
- **Smart External Handoff** — adaptive header forwarding, one-shot HLS + IPv4 handling, direct passthrough, and **1DM+ torrent transfer**.
- **Smart Filename Resolver** — automatically resolves clean, readable media filenames before saving.

### Built-in Smart WebView Browser
- **Smart Capture & Stream Transfer** — detects playable video and audio streams (including an advanced music/audio grabber) directly from web pages.
- **Smart Shield** — built-in ad blocker, redirect guard, popup blocker, and Tampermonkey-style userscripts.
- **Native Desktop Viewport & Long-Press Tools** — improved desktop rendering/scrolling, all-links long-press menu, and a dedicated Websites taskbar tab.

### Organization, Customization & Performance
- **Personal Collections & Catalogs** — launch directly into a default collection and switch between collections while browsing or searching.
- **Local Extension Importer & Site Cloner** — import local extension files or clone any extension to a new domain in seconds.
- **Material 3 + TV Layout** — one APK for phone and Android TV, with custom themes, accents, fonts, icons, app lock, profiles, and reduced APK size.
- **Lean Runtime** — optional launch update check toggle, streaming services toggle, smart keyboard dismiss, and reduced background logging overhead.

---

## 📥 Installing ZeroPlay

Signed APK builds (Universal, `arm64-v8a`, and `armeabi-v7a`) are published on GitHub Releases and Telegram:

- **Latest Release (recommended):** <https://github.com/ZEROeRR1/zeroplay/releases/latest>
- **Test Builds (continuous):** <https://github.com/ZEROeRR1/zeroplay/releases/tag/continuous>
- **Telegram Community:** <https://t.me/ZeroPlaybyZeroErr>

1. Download the APK matching your device (`zeroplay-arm64-v8a.apk` for most modern phones, or `zeroplay.apk` universal).
2. Open the APK on your device and allow **Install unknown apps** if prompted.

---

## 🧩 Adding Extensions

Open **ZeroPlay → Extensions** (puzzle-piece tab) to add sources:

- **CloudStream repos (`.cs3`):** Tap **Add CloudStream repo** and paste any `repo.json` URL (or a plain `github.com/owner/repo` link — ZeroPlay resolves the manifest automatically). You can also install individual `.cs3` files via **Install from URL** or **Pick file**.
- **Stremio addons:** Tap **Add Stremio addon** and paste any addon URL serving `manifest.json`.
- **Vega & Nuvio repos:** Open **Vega repos** / **Nuvio** to install providers directly, or add any custom `manifest.json` URL.
- **Universal Scrapers:** Tap **Add scraper** and paste an HTML CSS-selector or JSON-API config.

Installed providers appear in **Home** and **Search** immediately.

---

## 💾 Backup, Restore & Device Sync

Open **Settings → Backup & Restore**:

- **Back up / Restore:** Export your extensions, collections, library, and settings into a single `.json` file and restore on any device.
- **Pair & Sync over Wi-Fi:** Transfer your setup directly between phone and TV via QR code — no cables or files needed.
- **Import from CloudStream:** Import repository lists directly from a CloudStream backup file.

---

## 💬 Support & Bug Reports

- **Telegram:** <https://t.me/ZeroPlaybyZeroErr>
- **GitHub Repository:** <https://github.com/ZEROeRR1/zeroplay>
- **Changelog:** [`CHANGELOG.md`](CHANGELOG.md) & [Releases](https://github.com/ZEROeRR1/zeroplay/releases)

**Reporting a bug (no screenshot needed):**
1. Open **Settings → Logs & Diagnostics**.
2. Tap **Share all** and send the log file with a brief description of the issue.

*(Logs stay strictly on your device until you choose to share or save them.)*

---

## 🛠️ Building from Source

```bash
# CI automatically builds signed release APKs on push to main (.github/workflows/build.yml)
# Local debug build:
gradle assembleDebug
```

---

## 🙏 Credits & License

- **Maintainer:** [ZEROeRR1](https://github.com/ZEROeRR1) — [ZeroPlay](https://github.com/ZEROeRR1/zeroplay)
- **Original Base Project:** [codegeasse1](https://github.com/codegeasse1) — [Hikari](https://github.com/codegeasse1/hikari)
- Distributed under the license in [`LICENSE`](LICENSE).
