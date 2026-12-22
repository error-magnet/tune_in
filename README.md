# Tune In

A movie channel for Android / Google TV. Turn on the TV, open Tune In, and it plays whatever the
schedule says is airing right now, joining mid-movie like real TV.

| CH | Channel | Pool |
|---|---|---|
| 1 | Action | TMDB, English-language, from 1980 on: 500 films mixing the most-voted (rated 6.2+) with the best-rated (500+ votes) |
| 2 | Romedy | TMDB, English-language: romance + comedy from 1980 on, same mix (300+ votes for the acclaimed half) |
| 3 | Classic | TMDB, English-language: released up to 1979, same mix (300+ votes for the acclaimed half) |
| 4 | Thriller & Mystery | TMDB, English-language: thriller or mystery from 1980 on, same mix |
| 5 | IMDb Top 250 | bundled `assets/imdb_top250.json` (community snapshot, Nov 2022), English-language films only; rebuild with `python3 tools/build_top250.py && python3 tools/tag_languages.py` |
| 6 | World Cinema | TMDB: the 250 best-rated non-English films with 1,000+ votes; no Hindi or other Indian-language films |

Without a TMDB token, channels 1–4 fall back to Cinemeta (Stremio's catalog), which gives weaker picks.

## How it works

```
pool (TMDB / bundled list) ─► Scheduler ─► Torrentio ─► StreamPicker ─► TorrentEngine (libtorrent)
                                                                              │
ExoPlayer ◄── http://127.0.0.1:<port>/<infoHash>/<fileIdx> ◄── StreamServer ◄─┘
```

- **Schedule** (`schedule/Scheduler.kt`, `data/ScheduleRepository.kt`): each day starts at 06:00 local. Picks are weighted towards the top of each pool (weight 1/(rank+75) on the mixed genre channels, so deeper finds come up often; 1/(rank+25) on IMDb Top 250), deterministic per channel and day, and skip the last 80 titles aired. Normally only the current and next slot are planned ahead; opening the Schedule plans up to 8 slots. Each new slot is planned as the previous one ends.
- **Stream choice** (`schedule/StreamPicker.kt`): 720p or 1080p (equal), 0.4–3 GB, at least 30 seeders. Torrents with 100+ seeders come first, smallest file first; thinner swarms only after them, also smallest first. No CAM, AV1, remux, Dolby Vision or XviD; DTS/TrueHD go last. The top 3 are kept per slot as fallbacks.
- **Torrents** (`torrent/`): works like Stremio's server. Data goes to disk, not RAM; the head and tail of the file load first, plus a band around the estimated live position (dropped if the guess turns out wrong); then a 32 MB window ahead of the playhead. The DHT state is saved, so later launches find peers sooner. Everything is deleted when the app leaves the screen.
- **Subtitles**: the file's own English track if there is one; otherwise OpenSubtitles, matched by file hash.
- **Movie info**: description, director and cast come from Cinemeta's meta endpoint (`data/MetaClient.kt`) and are cached on disk.
- **Audio**: a +6 dB loudness boost (Android's LoudnessEnhancer, which limits peaks), since stereo downmixes of 5.1 tracks are quiet.
- **Tuning card**: one progress bar over the real start-up work (find sources → read the file's header and index → fetch the first pieces at the live position), with a time estimate.

### Remote

| Key | Action |
|---|---|
| ▲ / ▼ / OK | show the on-screen panel (now playing, description, crew; Channels / Schedule / Subtitles buttons) |
| ◀ / ▶ | move between the panel's buttons; OK selects |
| ▼ or Back | hide the panel |
| In **Channels** | ▲ / ▼ browse what's on now and next on every channel; OK switches; Back returns |
| In **Schedule** | ▲ / ▼ browse the current channel's line-up; Back returns |
| CH+ / CH− / 1–5 | change channel directly |

### Logs

The TCL ROM hides app logs from logcat, so the app also writes them to a file:

```bash
adb shell cat /sdcard/Android/data/dev.tunein.tv/files/tunein.log
```

## Build

Put your TMDB read access token in `local.properties` (git-ignored): `tmdb.token=eyJ...`

Requires Android Studio (its bundled JDK is used):

```bash
export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
```

```bash
./gradlew testDebugUnitTest assembleDebug
```

The APK is `app/build/outputs/apk/debug/app-debug.apk`. It contains 32- and 64-bit ARM builds of libtorrent; the TCL here is 32-bit (armeabi-v7a).

## Sideload to the TCL Google TV

1. **Developer mode**: Settings → System → About → scroll to *Android TV OS build* and press OK 7 times.
2. **Debugging**: Settings → System → Developer options → turn on *USB debugging*. Some builds also have *Wireless debugging*; turn that on if you see it.
3. **TV's IP**: Settings → Network & Internet → your network.
4. **Connect from the Mac** (a prompt appears on the TV; choose *Always allow*):

   ```bash
   adb connect <TV_IP>:5555
   ```

   If the TV only offers *Wireless debugging*, use *Pair device with pairing code* on the TV, then
   `adb pair <TV_IP>:<pair-port>` followed by `adb connect <TV_IP>:<port shown on TV>`.
5. **Install**:

   ```bash
   adb install -r app/build/outputs/apk/debug/app-debug.apk
   ```

6. **Open it**: Tune In appears under Apps (you may need *See all*). You can also launch it from the Mac:

   ```bash
   adb shell am start -n dev.tunein.tv/.ui.MainActivity
   ```

7. **Watch the logs** while it tunes:

   ```bash
   adb logcat -s TuneIn Schedule Cinemeta TorrentEngine TorrentStream StreamServer
   ```

To update, rebuild and run step 5 again; your channel settings are kept.

## Sharing the APK

```bash
./gradlew assembleRelease
```

The signed APK is written to `app/build/outputs/apk/release/TuneIn-<version>-release.apk`.

- It's signed with `release.keystore` (repo root, git-ignored; passwords in `local.properties`). **Back both up.** Every future version must be signed with the same key, or people's installs won't update.
- Bump `versionCode` and `versionName` in `app/build.gradle.kts` before each new shared build.
- The TMDB token is built into the APK, so anyone with the file can extract it. If that matters, use a separate TMDB account's token for shared builds.

**Installing on a friend's Google TV / Android TV:**
1. On the TV: Settings → System → About → click "Android TV OS build" 7 times to enable developer mode.
2. Install the **Downloader** app (by AFTVnews) from the Play Store, and allow it to install unknown apps (Settings → Apps → Security & restrictions → Unknown sources).
3. Put the APK somewhere with a direct download link (Google Drive, Dropbox, GitHub Releases), open the link in Downloader, and install.
   Or from a computer on the same Wi-Fi: `adb connect <tv-ip>:5555` then `adb install TuneIn-<version>.apk`.

Works on 32-bit and 64-bit ARM TVs, Android 7+.
