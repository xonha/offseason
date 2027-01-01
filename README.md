# Local Cache Temporadas

A fork of [Local Cache](https://github.com/heroiamarelo1/Local-Cache) by [heroiamarelo1](https://github.com/heroiamarelo1) that downloads **whole seasons in the background** to a USB drive, from inside Stremio on Android TV.

The app, the local add-on and the play-while-downloading idea are all the original author's work. This fork adds the season queue and what it needs to run unattended. It is not affiliated with or endorsed by the original project: please report problems with this version here, not there.

## What this fork adds

- **Season download.** Every episode's stream list gets a `⬇️ Temporada N` row. Selecting it queues the whole season, one episode at a time.
- **A queue that survives restarts.** It is saved to disk, waits if the drive or the network goes away, and tries up to three sources per episode. When it can, it stays on the same season pack.
- **Playback comes first.** Anything you play interrupts the season download, which carries on afterwards.
- **Pinned files.** Season episodes are never deleted by the automatic cleanup that makes room for new downloads.
- **Downloads in standby.** The app keeps the CPU and Wi-Fi awake while there is something to download, and releases them afterwards.
- **Season controls in `/settings`.** Progress per episode, and buttons to manage each season.
- **Installs beside the original.** Package `app.localcache.temporada`, port **7110**, its own settings, and no update check against the original's releases.
- **Start on boot**, which can be turned off.
- **PIN for the settings pages.** The original leaves them open to anyone on the same network. The TV shows a 6-digit PIN.
- **Gentler torrents on TVs with little memory**, and a clear refusal of files over 4 GB on FAT32 instead of a failed download.
- **Torrent resume fix.** Data that arrived before the file was renamed could make a corrupt file count as complete.

The new texts in the app are in Brazilian Portuguese.

## Status

Early and experimental. Tested on one TV, a TCL 50P7K (Android 12, 32-bit, about 2 GB of RAM).

| | |
|---|---|
| Queueing a season from torrents to a USB stick | Works |
| Downloading with the screen off | Worked for 12 minutes; longer runs still being tested |
| Speed on a FAT32 stick | About 1 MB/s; the cause is still being looked into |
| Playing season episodes in Stremio | Not tested yet |
| External USB hard drive | Not tested yet |
| Debrid sources for seasons | Not tested |
| Start on boot, settings PIN, FAT32 size check | Covered by automated tests, not tried on a TV yet |

### USB drive format

The original recommends exFAT. On the TCL above, that did not work:

| Format | Result on the TCL 50P7K |
|---|---|
| exFAT | Refused by the system |
| NTFS | Mounts, but apps are not allowed to write |
| FAT32 | Works, limited to 4 GB per file |

Other TVs may differ. Uninstalling the app also deletes what it downloaded.

## Install

There is no ready-made APK yet. Build it with JDK 21 and the Android SDK:

```bash
cd android
bash ./gradlew :app:testTemporadaDebugUnitTest :app:assembleTemporadaDebug
```

1. Install the APK on the TV and start the server.
2. On your phone, on the same Wi-Fi, open `TV_IP:7110/settings` and type the PIN shown in the app on the TV. Add your manifests, and turn on **Torrents** if you don't use debrid.
3. In Stremio on the TV, add `http://127.0.0.1:7110/manifest.json`.
4. Open an episode and pick `⬇️ Temporada N`.

Only download what you have the right to.

## Credits

- **[heroiamarelo1/Local-Cache](https://github.com/heroiamarelo1/Local-Cache)**: the original app, which this fork is based on (v0.5.8).
- **[morad3741/Local-Cache](https://github.com/morad3741/Local-Cache)**: torrent memory limits, rechecking of partial files and the FAT32 size check.
- **[D4n1984/Local-Cache](https://github.com/D4n1984/Local-Cache)**: pointed out that the settings pages were open to the whole network.
- **[Igor-bubble/Local-Cache](https://github.com/Igor-bubble/Local-Cache)**: starting on boot and waiting for the USB drive.

All of them are under the [MIT License](LICENSE), and so is this fork. The original copyright notice is kept.

---

# Original README

What follows is the original project's README, unchanged. It describes the official app, which uses port 7100.

# Local Cache 🍿💾

![Local Cache banner](docs/local-cache-banner.png)

**Watch now. Save it locally. Watch without buffering.**

Local Cache is a tiny Android TV app that runs a Stremio add-on *on your TV*.  
You pick a stream like usual (Torrentio / Comet) — **debrid or torrent, both work**. Debrid is faster. **You can start watching while it downloads** — no waiting for the whole file. While you chill, it copies the movie to a USB stick (recommended) or internal storage and plays from it.

### ✨ The big win

**No more buffering mid-movie.**  
Once the file is local, your TV isn’t fighting your internet anymore. Smooth playback. That’s the whole point.

**Latest APK:** [v0.5.8](https://github.com/heroiamarelo1/Local-Cache/releases/tag/v0.5.8)

---

## Debrid and torrents

Both work. Paste your Torrentio / Comet manifests in `/settings`, check the debrid services you use, and turn on **Torrents** if you want magnets. Debrid (AllDebrid, TorBox, Real-Debrid, …) starts sooner; torrents are fine, just slower.

---

## What you get 🧰

- 📺 Stremio add-on living on the TV (`http://127.0.0.1:7100/manifest.json`) and the APK that runs the local server
- ▶️ **Play while downloading** — don’t wait for 100%
- 💾 **USB recommended**, or **internal storage** fallback (quality compromises — TV storage is limited)
- 🧠 Smart picks — prefers cached debrid links, 1080p or 4K+sound mode; on internal storage, prefers a stream that **fits free space**
- 🧲 **Debrid and torrent downloads** — both work; debrid is faster
- 🔗 Multiple Torrentio / Comet URLs (Torrentio = one debrid per link → add two for AD + TorBox)
- 📱 Setup from your phone on the same Wi‑Fi — `/settings` for manifests, debrid filters, storage, resume/cancel downloads
- 📊 Live download / playback status in the app and on `/settings`

---

## What you need 📦

- Android TV / Google TV
- [Stremio](https://www.stremio.com/) (or something compatible)
- A USB drive formatted **exFAT** (recommended) — or enough free internal space (app suggests ~80% of free space; needs ≥2 GB free for internal mode)
- Torrentio / Comet manifests (debrid and/or torrents — turn torrents on in `/settings`)

---

## How it works? 🚀

1. 📦 **Sideload the app** on your Android TV / Google TV ([Releases](https://github.com/heroiamarelo1/Local-Cache/releases))
2. ▶️ **Start the server** in Local Cache — pick USB, or use internal storage if you must
3. 📱 **Configure on your phone** — same Wi‑Fi, open `TV_IP:7100/settings` (it’s written in the app), paste Torrentio / Comet manifests, check your debrid services, turn on **Torrents** if you want magnets
4. 🎬 **Add the add-on in Stremio** → `http://127.0.0.1:7100/manifest.json`
5. 🍿 **Pick a stream** — watch while it saves locally

---

## Build it yourself 🛠️

```bash
cd android
./gradlew :app:assembleDebug
```

Release APK: `./gradlew :app:assembleStandardRelease` — package `app.localcache.release` (port **7100**).

- **Stremio on the TV:** install `http://127.0.0.1:7100/manifest.json`
- **WuPlay (local add-on):** use the TV’s LAN IP, e.g. `http://192.168.x.x:7100/manifest.json` (same Wi‑Fi; no separate WuPlay APK)

---

## Config cheat sheet ⚙️

Easiest path: phone → `/settings`.  
Or read `android/app/src/main/assets/local-cache-config.README.txt`.

| Field | What it’s for |
|--------|----------------|
| `torrentioManifestUrls` | Your Torrentio manifest(s) |
| `cometManifestUrls` | Optional public / ElfHosted Comet |
| `localCometManifestUrls` | Optional Comet on your LAN |
| `streamQuality` | `1080p` or `4k_sound` |
| `resultMode` | `fastest` (default; debrid hit or fall back to fast), `fast`, or `complete` |
| `debridServices` | Only the debrids you actually use |

---

## License

[MIT](LICENSE) — do whatever you want with it. 🆓

## Disclaimer

Not affiliated with Stremio, Torrentio, Comet, or any debrid. Use your own keys, follow their rules.
