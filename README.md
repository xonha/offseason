# Offseason

Download whole seasons to your TV's USB drive, from inside Stremio.

Offseason is an app that runs on an Android TV and adds itself to Stremio as a
local add-on. Pick `⬇️ Season N` in an episode's stream list and the TV downloads
the season in the background, one episode at a time, including while it is in
standby. Saved episodes then play from the drive.

It is based on [Local Cache](https://github.com/heroiamarelo1/Local-Cache) by
[heroiamarelo1](https://github.com/heroiamarelo1). See [Credits](#credits).

## What it does

- **Season downloads.** The queue survives restarts, waits when the drive or the
  network goes away, and gives way to whatever you are watching.
- **Follow a series.** `🔔 Follow this series` downloads new episodes as they come
  out.
- **Play while downloading.** An episode can start before it has finished.
- **A panel for your phone.** Downloads, library, sources and settings, behind a
  PIN shown on the TV.
- **Starts with the TV.** This can be turned off.
- **Torrents or debrid.** It uses your own Torrentio or Comet addresses. Torrents
  are off until you turn them on.

Season and followed episodes are never removed by the automatic cleanup.

### Standby

TCL TVs suspend every app after three minutes in standby. Offseason keeps the TV
awake, with the screen off, while something is downloading. Alarms do not wake the
TV either, so it also stays awake from 12 hours before a followed episode comes out
until 6 hours after, or until the episode is saved. The rest of the time standby is
normal.

## Status

Early, and tested on one TV: a TCL 50P7K (Android 12, 32-bit, about 2 GB of RAM).

| | |
|---|---|
| Season from torrents to a USB drive | Works, 2 to 3 MB/s |
| Starting with the TV | Works |
| Downloading in standby | Works, a season finished that way. Not left for a whole night yet |
| New episodes of a followed series | Found when the app starts. Not tested yet with the TV in standby |
| Playing saved episodes in Stremio | Not tested yet |
| Files over 4 GB | Not tested yet |
| External USB hard drive | Not tested yet |
| Seasons from debrid | Not tested yet |

## Choosing the drive format

On the TCL above:

| Drive | Result |
|---|---|
| Set up as device storage by Android | Works, no 4 GB limit. The drive is erased and then only works on that TV |
| FAT32 | Works, up to 4 GB per file |
| exFAT | Refused by the system |
| NTFS | Mounts, but apps cannot write to it |

Other TVs may differ. Uninstalling the app deletes what it downloaded.

## Install

There is no ready-made APK yet. Build it with JDK 21 and the Android SDK:

```bash
cd android
bash ./gradlew :app:testDebugUnitTest :app:assembleDebug
```

1. Install `app/build/outputs/apk/debug/app-debug.apk` on the TV, open it, choose
   the storage and start the server.
   Google Play Protect warns that the app was made for an older Android. That is on
   purpose: an app made for a newer one could not start with this TV. To go on,
   choose **More details**, then **Install anyway**.
2. On a phone on the same network, open the address shown on the TV, type the PIN
   and add your sources.
3. In Stremio on the TV, add `http://127.0.0.1:7110/manifest.json`.
4. Open an episode and pick `⬇️ Season N`.

Only download what you have the right to.

To work on the panel without a TV, run `python3 tools/panel_dev.py`. It serves
sample data, with PIN `123456`.

## Credits

- **[heroiamarelo1/Local-Cache](https://github.com/heroiamarelo1/Local-Cache)**:
  the original app. The local add-on and playing while downloading are his work.
- **[morad3741](https://github.com/morad3741/Local-Cache)**: limits for torrents on
  TVs with little memory, checking partial files again, and the FAT32 file size
  check.
- **[D4n1984](https://github.com/D4n1984/Local-Cache)**: pointed out that the
  settings pages were open to the whole network.
- **[Igor-bubble](https://github.com/Igor-bubble/Local-Cache)**: starting with the TV
  and waiting for the USB drive.

All of them are under the [MIT License](LICENSE), and so is Offseason.

Series names and posters come from Cinemeta. The panel uses
[Plus Jakarta Sans](https://github.com/tokotype/PlusJakartaSans), under the SIL
Open Font License.

Not affiliated with Stremio, Torrentio, Comet or any debrid service.
