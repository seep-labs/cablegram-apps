# Cablegram TV (Samsung Tizen and LG webOS)

One plain TypeScript + Vite web app, packaged twice: a Tizen `.wgt` for Samsung TVs and a webOS `.ipk` for LG TVs.
It follows the same contracts as the Android TV app (`../../contracts`): pairing PIN, profile picker and PIN,
library, resume position and progress.

## Status

The screens follow the Android TV app (`../android-tv`) one to one: same layout, copy, colours, artwork and remote
behaviour. Sizes are the Android dp values doubled (a 1080p TV is 960 dp wide). `src/library.ts` and `src/hud.ts` port
`LibraryScreen.kt` and `PlaybackHud.kt`, so shelves, show grouping, placeholder colours and the player's D-pad state
machine match and are unit-tested.

Works: pairing with PIN boxes and QR code, several accounts on one TV ("Add profile" pairs another), "Who's watching?",
profile PIN keypad (remote number keys too), profile lock (waits for a phone to allow), TV session actions, unpair with a
confirmation (revokes on the server), the library (menu rail, filters, genre cycle, clock, ambient backdrop, hero,
Continue watching / Recently added / My List / genre shelves, shows with an episode row, Hold OK for My List, Back
behaviour with "Press Back again to exit"), Settings, the connected-TV welcome, the player HUD (seek flash, transport,
timeline skimming with preview, Audio & Subtitles with Cablegram subtitles, Player Settings) and the Android error screens.

Plays: copies on the phone (through the relay, with the tv-media engine below) and copies in the household's own cloud
(`/api/playback/resolve`, plain `<video>`).

## Playback engine (`../../libs/tv-media`)

Phone copies do not use `<video src>`. `src/engine-adapter.ts` hands the relay URL to the tv-media library, which reads
the file with HTTP range requests (one request at a time, so one TV holds one relay stream), demuxes MP4 or MKV in
TypeScript, repackages the samples as fragmented MP4 and feeds the TV's own decoders through Media Source Extensions.
What that adds on a TV: **subtitles and audio tracks from inside the file** (listed in Audio & Subtitles, "· in file"),
MKV seeking that does not stall, and a single relay stream per TV. If the engine meets a format it cannot handle
(`unsupported_container`, `unsupported_codec`, a decode error) the player falls back to the plain `<video src>`.

The relay must let the browser read `Content-Range`. Both the control plane (`apps/control-plane/src/http/cors.ts`) and the
relay service send `access-control-expose-headers: content-range, accept-ranges, content-length` (and answer the preflight)
for the origins listed in `WEB_APP_ORIGINS`, so the TV's origin has to be in that list. Without it the engine cannot learn
the file size (MP4 and indexed MKV still play; seeking in an MKV without an index needs it).

### Telegram titles (`VITE_TG_DIRECT=1`)

Telegram titles play over MTProto from the TV itself: a GramJS client (lazy chunk, only in builds with the flag) reads
the video's bytes and the same engine plays them. The application's `api_id`/`api_hash` are fetched at run time from the
control plane (`GET /api/telegram/client-config`, allowed per TV) and are never in this repository. The account session
is a GramJS `StringSession`, created by signing in on the TV with the sign-in approved on the phone (two-step password
typed on the phone) and kept per account. For development `TG_API_ID=… TG_API_HASH=… node scripts/tg-session.mjs` signs an
account in and prints one; treat it like a password. Without a session the TV says "Telegram isn't set up on this TV yet".
A download that goes quiet is asked for again after 10 seconds on a new connection (`TelegramSource`, `askAgain`), and a film that
still loses its stream is reopened once at the same place before the viewer sees an error.
Sessions are kept encrypted
(`src/secret-store.ts`): AES-GCM in `localStorage`, with a key in IndexedDB that the browser does not let anyone export.
That protects a copy of the storage, not a rooted TV or code running in the page; `csp.ts` writes the
Content-Security-Policy that keeps foreign code out into `dist/_headers`, which Cloudflare serves. The local `.wgt`/`.ipk`
builds do not get it. Builds without the flag contain no Telegram code. Verified so far: the GramJS bundle loads and completes the MTProto
handshake in desktop Chrome, loads in the Tizen simulator and fails politely without a session; downloading a real
file needs a signed-in account and has not been run.

Not the same as Android TV yet:
- **Telegram-hosted titles** work only in `VITE_TG_DIRECT=1` builds, with the account signed in on the TV (see above);
  the Android TV app's TDLib does not run in a TV web view.
- **Phone over LAN.** A browser cannot pin the phone's self-signed certificate, so the relay carries phone copies.
- **Image subtitles** (PGS, VobSub) inside a file are not shown; text subtitles in the file (SubRip, ASS as plain text,
  WebVTT, 3GPP timed text) and Cablegram subtitles (picked and synced on the phone) are, drawn by the player.
- **Audio the TV cannot decode** (for example DTS, TrueHD): the engine lists only tracks the TV's decoders accept.
- Remote commands from the phone, the opening clip and prepare timeline, audio/subtitle delay (an HTML `<video>`
  cannot shift either), UI languages other than English.

## Server requirement: CORS

The control plane only answers browser origins listed in `WEB_APP_ORIGINS` (`apps/control-plane/src/http/cors.ts`).
A packaged TV app loads from `file://` (Tizen) or a local origin (webOS), so one of these is needed before a real TV works:
allow those origins on the control plane, or host the app on an origin we control and point the TV at it.
For simulators and local testing use the dev proxy instead:

```sh
node scripts/dev-proxy.mjs 8787 &
VITE_API_BASE=http://localhost:8787 npm run build
```

For design work without a phone, `node scripts/mock-api.mjs 8788` serves sample titles (set `MOCK_VIDEO=<file>` to make
them play; Range requests work, so MP4 and MKV go through the engine); build with `VITE_API_BASE=http://localhost:8788`.

## Build, test, package

```sh
npm install
npm test                 # api, library shelves, artwork, player remote and D-pad navigation tests
npm run build            # type-check + legacy-compatible bundle (Chromium 53+) in dist/
npm run e2e              # headless Chrome against the mock API: pairing, engine playback, audio switch, subtitles, fallback, Telegram messages, the Telegram section (fake Telegram)
npm run e2e:remote       # the same setup at 1920x1080 with only arrows, OK and Back: Home, Continue watching, timeline, About, a lost Telegram stream
npm run e2e:old-engine   # the legacy bundle without what webOS 4 (Chromium 53) lacks: every file parses, the app and its Telegram part start
npm run package:webos    # stages build/webos, then: ares-package build/webos -o build   (npm i -g @webos-tools/cli)
                         # appinfo.json declares "requiredACG": [] (LG access control groups, mandatory from webOS TV 27); the app calls no Luna API. Add a group here if one is ever used.
node scripts/package-webos-probe.mjs   # "Cablegram Test" for LG: finds where startup stops on a TV that stays black (platforms/webos-probe)
npm run package:tizen    # stages build/tizen, then: tizen package -t wgt -s <cert profile> -- build/tizen
```

The webOS package builds and validates with `ares-package`. The Tizen package needs a Samsung certificate profile
(Tizen Studio Certificate Manager), which is yours to create.

`scripts/package-tizen-hosted.sh <certificate folder>` packages and signs it (asks for the certificate password at a hidden prompt, writes
`Cablegram_TV_<version>.wgt`, checks both signatures and the licence files). It stays out of CI because the certificate stays on a maintainer's Mac.

`platforms/tizen-hosted` is the Samsung counterpart of `platforms/webos-hosted`: a `.wgt` that only opens
`https://tv.cablegram.app/`, so it needs no `file://` origin on the server. Package it as it is
(`tizen package -t wgt -s <cert profile> -- platforms/tizen-hosted`; the package is named after the app's `<name>`,
`Cablegram.wgt`, which must equal the store title in Seller Office or its pre-test fails). Tizen applies `script-src 'self'; style-src 'self'`
to packaged apps, so the redirect and its styles must stay in their own files: an inline `<script>` never runs and the
TV shows a black screen. The hosted page gets no `tizen` object, so media and colour keys cannot be registered from it;
arrows, OK, Back and digits arrive anyway. Verified 2026-10-26 on Samsung Remote Test Lab: QT80 (2020, Tizen 5.5) and
Q80 (2019, Tizen 5.0). A real TV only accepts a package signed with a Samsung distributor certificate that lists its DUID
(`sdb shell 0 getduid`).

## Simulators

Run apps from a shell with `env -u ELECTRON_RUN_AS_NODE` (VS Code's shell sets it and breaks Electron and NW.js apps).
`npm run e2e` needs the fixtures: `npm run fixtures` in `../../libs/tv-media` (needs ffmpeg).

- **Samsung (Tizen simulator, Chromium 55):** build with the mock API (`VITE_API_BASE=http://localhost:8788 VITE_TG_DIRECT=1 npm run build`),
  `npm run package:tizen`, start the mock with `MOCK_VIDEO=../../libs/tv-media/fixtures/mkv-demo.mkv`, then
  `~/tizen-studio/tools/sec-tv-simulator/nwjs.app/Contents/MacOS/nwjs --remote-debugging-port=9333 --disableInspector --platform tizentv --tizentvversion 2.0 --resolution 1920X1080 --file <build/tizen/index.html>`.
  The simulator keeps the first installed copy of the app: copy `build/tizen/.` over
  `…/nwjs.app/Contents/Resources/app.nw/appLauncher/app/CblGramTV1/` to update it. `node scripts/sim-tizen.mjs` then drives
  the app over CDP (engine playback, audio switch, embedded subtitle, seek, GramJS chunk). A simulator that has already
  seen the app lists it under "Recent Apps" instead of opening it: focus the tile and press Enter over CDP
  (`frame.evaluate(() => document.getElementById("first_screen_gridlist_item_0").focus()); page.keyboard.press("Enter")`).
  `THROTTLE=6 node scripts/sim-tizen.mjs` slows the simulator's CPU 6× (CDP `Emulation.setCPUThrottlingRate`).
- **LG (webOS TV 26 simulator, Electron 28 / Chromium 120):** run its binary with `build/webos` after `npm run package:webos`.
  It lists the app in its launcher, but the app's page is not exposed over `--remote-debugging-port`, so it was not driven
  automatically; Chromium 120 behaves like the desktop Chrome that `npm run e2e` uses.

## Licence and notices

The build copies the repository's `LICENSE` and `NOTICE` to `legal/` (`vite.config.ts`; `scripts/package.mjs` and the webOS wrapper step in `.github/workflows/tv-web.yml` add them to the packages). Settings → Licence and notices shows `legal/NOTICE`: Up and Down scroll it, Back closes it. `#legal` opens the same screen in a desktop browser.

## Diagnostics and testing on a real TV

Settings → Diagnostics (and **Check this TV** on the pairing screen, or `#diag` in a desktop browser) checks the TV's
decoders, speed, server access, plays a bundled 1080p test clip through the engine and can measure the MSE buffer size.
The maintainers keep a private guide for testing on someone else's LG TV.

## Slow CPUs

TV chips are several times slower than a laptop core. `node scripts/perf-throttle.mjs [rate…]` (default 1 4 6 10) runs
the engine's demux/remux/append and GramJS's AES-IGE decryption in Chrome with the CPU throttled by each rate, on a
30 s, 20 Mbit/s 1080p file (`npm run fixtures` in `../../libs/tv-media`). Measured 2026-10-19 on an Apple-silicon Mac:

| CPU | AES-IGE (Telegram) | MP4 demux+mux, 20 Mbit/s | MKV |
|---|---|---|---|
| 1× | 59 MB/s | 65× real time | 71× |
| 4× slower | 25 MB/s | 39× | 42× |
| 6× slower | 16 MB/s | 25× | 27× |
| 10× slower | 10 MB/s | 16× | 16× |
| 20× slower | 4.3 MB/s | 4.5× | 5.0× |

A 20 Mbit/s stream is 2.5 MB/s, so decryption would use about a quarter of a core at 10× and all of it at 20×; the
demuxing side keeps a large margin. Throttling slows only JavaScript: a real TV also has slower memory, a smaller heap,
and decodes in hardware, so treat this as a guide and measure on the TV. In the Tizen simulator (Chromium 55) the first
picture of the test file took 1.7 s at 1×, 2.9 s at 6× and 5.4 s at 10×, and every check still passed.
