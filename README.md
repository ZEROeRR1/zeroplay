# ZeroPlay

An optimized, all-in-one Android media streaming, torrent, and Hi-Res audio player with a built-in smart web browser and grabber.

## Key Features
- **Smart Video & Episode Naming:** Shared filename resolver (`MediaFilenameResolver`) strips server/provider/CDN labels, decodes release metadata (`S01E02`, episode titles, years), reads RFC 6266 `Content-Disposition` headers, and extracts embedded FLAC/ID3v2 audio tags so every built-in and 1DM+ download saves with the real title.
- **1DM+ One-Shot HLS & Torrent Transfer:** Native 1DM+ handoff for direct links, disguised HLS playlists via a self-destructing IPv4 `127.0.0.1` manifest proxy, and magnet/`.torrent` links with preserved `Referer`, `User-Agent`, and `Cookie` headers.
- **Isolated 7-Layer Music Grabber:** Activates exclusively on dedicated music platforms (Monochrome, YouTube Music, JioSaavn, SoundCloud, Bandcamp, Spotify, Amazon Music, etc.) with zero overhead on video sites — featuring MSE `SourceBuffer` capture, native JioSaavn 320 kbps DES decryption, BTS/DASH manifest decoding & segment stitching, Web Audio interception, chunked Blob rescue, and pure-Kotlin FLAC Vorbis/Cover-Art tagging.
- **Full-Link Long-Press Menu:** Long-press any web, direct, or magnet link in the built-in browser to route directly to the built-in downloader (Offline or Phone storage), 1DM+, or your default browser.
- **Optimized Playback & Ad Shield:** Pre-load ad/popunder shield, hardware/software decoder failover, real-time GPU color enhancement presets, and clean Picture-in-Picture controls.

## Building
```bash
./gradlew assembleRelease
```

---

Credit: Hikari devs for base Hikari app.
