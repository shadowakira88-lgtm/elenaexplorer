# Elena Explorer

File manager for two Android phones. Install it on both phones, pair them once, then browse the other phone's
storage and copy, cut, paste, rename, delete and transfer files between the two - on the same Wi-Fi or over the
internet.

## How it works

- Every phone runs a small HTTPS file server (foreground service) and is also a client.
- Pairing: phone A shows a QR / code, phone B scans it. The code carries the address list, a secret key and the
  certificate fingerprint. Traffic is TLS with the certificate pinned, and every request needs the secret key.
- Same Wi-Fi: found by the IP in the code, or by mDNS if the router gave a new IP.
- From outside: the app asks the router to forward its port using UPnP. If the router does not support it, forward
  the TCP port manually (the Home screen shows the exact values). A DDNS hostname can be added in Settings.
- Internet access does not work behind CGNAT (the provider shares one public IP); the app warns when it detects this.

## Build

GitHub Actions builds a signed APK on every push to `main` and publishes it as a release:

https://github.com/shadowakira88-lgtm/elenaexplorer/releases/latest/download/ElenaExplorer.apk


## Remote downloads (Shadow Browser asks, Shadow Explorer downloads)

Shadow Browser can hand a direct download to a paired phone. Shadow Explorer on that phone fetches the file itself
(HTTP, resumes from a hidden `.shadow-<id>.part` file next to the target after a pause, a lost connection or a restart),
and Shadow Browser only shows progress and has Pause / Resume / Cancel. The first phone downloads nothing.

API (same TLS + `X-Token` as the rest, all under `/api/`; `info` reports `"ver": 2` and `"dl": 1` when supported):

- `dl-add` (PUT, JSON body): `{url, dir, name?, title?, hint?, headers{}}` -> `{ok, id}`. `dir` is a folder inside this phone's storage.
  `headers` are sent to the site (Cookie, Referer, User-Agent). `hint` is an extension for files that say nothing about their type.
  Optional query `from=<name of the asking phone>` is shown in the list.
- `dl-list` -> `{jobs:[{id,st,done,total,speed,err,note,path,name,title,from,...}]}`. `st` is queued, running, waiting, paused, done or failed.
- `dl-pause?id`, `dl-resume?id`, `dl-cancel?id` (also deletes the `.part` file), `dl-clear` (forgets finished ones).
- Jobs are kept in `remote_dl.json` in the app's files, continue after the app restarts, and keep the sharing service alive while active.
- Home screen shows the list ("Downloads for paired phones") with the same Pause / Resume / Cancel buttons.

Limits: direct HTTP files, YouTube-style pages (below) and torrents (below) only. Links tied to the first phone's connection can answer 403
on the other phone; the error text says so. Sharing must be ON on the downloading phone.

The Windows build (`windows/ShadowExplorer/RemoteDl.cs`, wired in `PcServer.cs`) speaks the same `dl-*` API, so a paired PC can be the downloader too.
Jobs are saved in `%APPDATA%\ShadowExplorer\remote_dl.json`. Folders use the phone-style path (`/C:/Users/me/Downloads`). The Downloads button in the main window lists them with Pause / Resume / Cancel.

### Video pages (yt-dlp)

Since API `ver` 3 (`info` reports `"yt": 1`) Shadow Explorer on Android also bundles yt-dlp + ffmpeg (`RemoteYt.kt`).
`dl-add` accepts `kind: "yt"` with `url` (the page), `fmt` (`best`, `audio` or `h:<height>`), `subs`, `alang` and `headers`
(`Referer`, `User-Agent`, `Cookie-Page` = page the cookies belong to, `Cookie` = the browser's cookie header for it).
The video is built in a hidden `.shadow-<id>.work` folder inside `dir` (yt-dlp continues unfinished parts after Pause/Resume), then moved into `dir`.
The Windows build also runs yt-dlp (`windows/ShadowExplorer/RemoteYt.cs`): on first use it fetches yt-dlp.exe and ffmpeg into `%APPDATA%\ShadowExplorer\tools`.

### Torrents (libtorrent)

`dl-add` accepts `kind: "torrent"` with `url` = a magnet link (not an http(s) link), plus optional `fileIdx` (which file inside the
torrent to save; omitted/-1 picks the biggest video file automatically). Handled by `RemoteTorrentDl.kt`, the same libtorrent4j
engine Shadow Kodi uses for its own torrent streams, but as a plain background download (no sequential/streaming pieces) straight
into `dir`. Shadow Kodi's "Download at paired device" option builds the magnet link itself (with trackers) and calls this `dl-add`.
`subIdx` (array of file indexes in the torrent) also saves those subtitle files next to the video (named `<video>.<lang>.<ext>`). Pause/Resume/Cancel work like any other job; nothing is kept seeding here once a download finishes or is cancelled.
