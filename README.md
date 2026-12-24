<div align="center">

[English](README.md) · [Русский](README.ru.md)

<h1>COMSAT</h1>

<p><strong>Air traffic above. Atmosphere below.</strong><br>
An Android audio panel that mixes live ATC with ambient radio — two streams,
two faders, one cockpit-inspired interface.</p>

<p><a href="https://github.com/tigrohvost/comsat/actions/workflows/android-ci.yml"><img alt="Android CI" src="https://github.com/tigrohvost/comsat/actions/workflows/android-ci.yml/badge.svg?branch=main"></a> <img alt="Android 8+" src="https://img.shields.io/badge/Android-8.0%2B-3DDC84?style=flat-square&amp;logo=android&amp;logoColor=white"> <img alt="Kotlin" src="https://img.shields.io/badge/Kotlin-2.4-7F52FF?style=flat-square&amp;logo=kotlin&amp;logoColor=white"> <img alt="Compose" src="https://img.shields.io/badge/Jetpack-Compose-4285F4?style=flat-square&amp;logo=jetpackcompose&amp;logoColor=white"></p>

<p><a href="https://github.com/tigrohvost/comsat/releases/latest/download/COMSAT.apk"><strong>Download the latest signed APK</strong></a></p>

<img src="comsat_mockup.png" width="520" alt="COMSAT cockpit-inspired dual-stream interface">

<sub>Interface concept. The app UI is implemented natively with Jetpack Compose.</sub>

</div>

## ATC captions in 1.8.1

Choose **SETTINGS / SLEEP → ATC captions → ENABLE**. While ATC is playing,
the same option appears beside the music playback button on the regular panel.
The first download is about **137 MB**. If interrupted, select **RETRY CAPTIONS**
in Settings. Verified files stay on the device for the next session.

English transmissions appear at the bottom of the translucent four-line display
in **COMM 2**. The text lines up with the right edge of the weather readout above.
Older lines move up. Tap the display for up to 50 recent messages.
On compact panels one or two lines overlay the lower part of the spectrum when
space permits. Music can be off. Speech recognition uses the separate **COMM 1**
audio feed before volume adjustment. It needs no microphone and sends no audio
to a transcription service. Recognition pauses when you leave the player.
History is held in memory and cleared on a stream change or when captions are disabled.

Captions are for casual listening. Expect errors in callsigns, numbers and
speaker boundaries. Do not use the text for flight operations.

The app uses [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) with
[Silero VAD](https://github.com/snakers4/silero-vad) and an optional
[OpenATC ASR 110M v2](https://huggingface.co/srinath-exe/openatc-asr-110m)
model by srinath-exe. The model is distributed under
[CC BY-NC-SA 4.0](https://creativecommons.org/licenses/by-nc-sa/4.0/).
See [credits and license notices](app/src/main/assets/licenses/).

## Two channels, one atmosphere

| `COMM 1 · ATC` | `COMM 2 · AMBIENT` | `PANEL` |
|---|---|---|
| LiveATC airport feeds, availability probes and METAR/ATIS weather | The SomaFM catalog plus Rain Radio's generated ambient tracks | Independent volume, live FFT spectra, themes and persistent selections |

Playback continues in the background through a foreground media service. Lock
screen and headset controls drive both ExoPlayer instances through one
MediaSession; reconnect backoff, audio focus, ducking and unplug protection are
built in.

Version 1.7.0 adds favorites (the stars in both selectors) and named mixes.
Open the theme menu in the panel header and choose **SAVED MIXES** to save the
current sources and volumes, or tap a saved mix to start it. The complete selected
station is saved locally, so it can be restored and played while the SomaFM
directory is unavailable.

**SETTINGS / SLEEP** in the same menu offers a 15/30/60-minute or custom sleep
timer (1–1440 minutes), cancellation, optional music reduction during ATC
(25/50/75%, initially off), and a static background map. The timer runs in the
audio service, fades both channels over its final 30 seconds, then stops them
and removes the media notification. Its countdown also updates when ordinary
notifications are disabled. Manual stop of both channels cancels it;
focus loss and unplugging headphones preserve the deadline. During reconnection,
the error line shows the retry countdown; tap it to retry immediately. A validated
network returning also retries waiting streams. Network wake locks protect active
playback with the screen off. METAR readouts include **OBS HHmmZ**, mark observations
older than three hours **STALE**, and show **OFFLINE** after a failed refresh.
FFT analysis stops when the panel has no visible subscribers, and the map also
stays still when Android animations are disabled.

Version 1.7.2 receives Rain Radio the way its own web player does. While its music
plays, COMSAT tells the station that somebody is listening, so Rain sees her
audience, and plays her voice when she speaks on air: the music is lowered, the
spoken line is shown in place of the track name, and the music returns afterwards.
Track changes ask the station with one stable request per transition, so a lost
answer or a pause does not skip a piece, and a file that has left the station's
pool is replaced by a new selection instead of an endless retry.

Version 1.7.3 keeps the music down for the whole of a transmission. Until now the
speech gate learned its noise floor from everything it heard, speech included:
about four seconds into a long transmission the floor had risen over the voice
and the music came back on top of it, and on a busy frequency it stopped going
down at all. The floor now rises only between transmissions, on a flat level
(an open carrier, hiss) or after two minutes without a break, and never above
the old one, so the music goes down at least whenever it did before. The price:
after a transmission the music returns 1.5 s later plus a one-second fade, as it
always did after short ones; hiss that opens right after a transmission keeps it
down for about five seconds; a noisy carrier that keeps dropping out can hold it
down for about two minutes before it is learned.

Version 1.7.4 keeps one connection to Rain Radio. COMSAT opens a fresh connection
for every request, a rule made for a CDN that a mobile carrier interferes with, and
the station is asked something every few seconds: the next piece, the file, who is
listening, what the host said. On a path that loses new connections (seen on a
phone behind a VPN, where about every second TLS handshake timed out) the station
took almost three minutes to start, stayed silent for minutes between pieces, and
the listener kept dropping off its count. The station now gets its own kept
HTTP/2 connection, probed every 15 seconds, and the two questions that pick a
piece are asked again in parallel while the first try stays silent; they are safe
to repeat, because a selection carries an id under which the station gives the
same answer. On the same phone and path: 5.6 s and 33 s from Play to sound in
two starts instead of 170 s (the slower one lost a whole round of tries first), a
piece change within a second, and 11-12 of 12 presence pings a minute reaching
the station instead of 1-3. Everything else still uses fresh connections.

## Get on air

1. Download [`COMSAT.apk`](https://github.com/tigrohvost/comsat/releases/latest/download/COMSAT.apk).
2. Install it on Android 8.0 or newer. Background controls use a media notification.
3. Pick an airport, pick an ambient station and balance the two faders.
4. To see your mix on the home screen, long-press an empty area, open **Widgets**
   and add **COMSAT · Airport + Radio**. Resize the widget to show more detail;
   tap it to open the app.

Separate **2 × 2** and **2 × 1** widgets offer compact layouts.
**COMSAT · Weather 5 × 1** adds current weather and the next 12 hours (three
readings four hours apart under a smooth temperature chart) beside the 2 × 1
airport and radio rows; narrower, it shows current weather only. When you place it, choose
your current location (approximate, updated when you open COMSAT), the selected
airport or a city; tap the weather to change it later. All widget backgrounds
are translucent. If new widgets are missing after an update, restart your
launcher without clearing its data.

The home-screen widget shows the selected airport, radio station and each
channel's playback state. It follows the app's theme and keeps source names
available offline. Updates follow selection and playback changes; Android also
refreshes it periodically. After an abrupt process kill, the launcher may keep
the last status until that refresh or the next app launch.

> [!TIP]
> Headphones make the mix more immersive — and keep an unexpected tower feed
> from reaching the room. COMSAT pauses automatically when they disconnect.

<details>
<summary><strong>Airport and station selectors</strong></summary>

| Airports | Stations |
|---|---|
| <img src="comsat_airports.png" alt="Airport selector concept" width="390"> | <img src="comsat_stations.png" alt="Station selector concept" width="390"> |

</details>

## Under the panel

`Kotlin` · `Jetpack Compose / Material 3` · `Media3 / ExoPlayer` · `Hilt` ·
`Retrofit / OkHttp` · `DataStore` · `Coil`

The spectrum display taps decoded PCM with `TeeAudioProcessor`, so it needs no
microphone permission. Release builds are minified and resource-shrunk; GitHub
Actions tests, lints, signs and verifies every tagged APK, then publishes it
with a SHA-256 checksum.

<details>
<summary><strong>Build from source</strong></summary>

Requires JDK 21 and Android SDK 37 with Build Tools 37.0.0.

Gradle fetches the pinned sherpa-onnx 2.0.4 Android runtime from GitHub Releases and verifies its SHA-256. The speech models are downloaded separately at runtime.

```bash
./gradlew testDebugUnitTest lintDebug assembleDebug
./gradlew -Pcomsat.testBuildType=release testReleaseUnitTest lintRelease assembleRelease
```

For a signed release, provide the keystore through environment variables:

```bash
export COMSAT_KEYSTORE=/absolute/path/to/comsat-release.keystore
export COMSAT_KEYSTORE_PASSWORD='<store password>'
export COMSAT_KEY_ALIAS=comsat
export COMSAT_KEY_PASSWORD='<key password>'
./gradlew assembleRelease
```

Without signing variables, Gradle intentionally produces an unsigned release
APK. Credentials and keystores are ignored by Git and never belong in the
repository.

</details>

<details>
<summary><strong>Publish a release</strong></summary>

To build and verify a signed APK without publishing a release, run **Actions →
Android Release → Run workflow** on the desired branch. The `COMSAT-…` artifact
contains the signed APK, its SHA-256 checksum and `build-info.json` with the
source commit. The workflow also launches the minified APK on an offline Android
emulator and checks selectors, stopping playback, saved selections, themes, widget
updates, resizing and the weather widget's location picker through a real Android widget host,
the fixed main panel at 320 × 568 dp and in landscape with large text. Screenshots and test
reports are uploaded separately. Each published release also includes
`COMSAT-screenshots.zip` with captures of the tested APK in all four themes
(Dark, Light, Nordic and Orange),
landscape and large text. Repository signing secrets are required for either mode.
UI Automator runs in the separate `smoke` module and process, preserving the
app's normal release optimization and startup path.

Set the repository secrets `COMSAT_KEYSTORE_BASE64` and
`COMSAT_KEYSTORE_PASSWORD`, update `versionName` / `versionCode`, then push a
matching semantic tag:

```bash
git tag -a v1.8.1 -m "COMSAT 1.8.1"
git push origin v1.8.1
```

The release workflow rejects a tag that does not match the app version. A
successful run publishes stable assets named `COMSAT.apk` and
`COMSAT.apk.sha256`, so the download link at the top always follows the latest
release.

For the same smoke test locally, use a disposable emulator with signing
configured and run `bash tools/run_release_smoke.sh`. It disables the emulator's
Wi-Fi and mobile data and refuses physical devices. Set `ANDROID_SERIAL` if
multiple emulators are connected. Regular CI also tests and builds the unsigned release
variant on every pull request and push to `main`.

</details>

## Signal sources

ATC audio comes from [LiveATC](https://www.liveatc.net/); ambient stations come
from listener-supported [SomaFM](https://somafm.com/) and Rain Radio. Widget
weather and city search come from [Open-Meteo](https://open-meteo.com/); when it
is unreachable, weather comes from [MET Norway](https://api.met.no/) (data
licensed under [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/)). Weather
icons are adapted from [Lucide](https://lucide.dev/) (ISC License). COMSAT is
not affiliated with LiveATC, SomaFM, Open-Meteo or MET Norway. Feeds depend on third-party and
volunteer-run infrastructure, so individual stations can disappear or go
offline at any time.

Inspired by [listen to the.cloud](https://listentothe.cloud/), the original
browser-based ATC + ambient mix.
