# RavCast

AirPlay receiver for the TV (Philips 65OLED706, Google TV), in the RavLauncher / RavTube / RavReddit style.
Shows up as **RavCast** in AirPlay on iPhone, iPad and Mac:
- **Scherm synchroniseren / screen mirroring** (H.264, hardware decoder, with sound: AAC-ELD)
- **Music / audio only** (ALAC, decoded in Java; AAC-LC)
- **Video casts** from apps that hand over an HLS stream (e.g. YouTube): played by ExoPlayer

Build:
```sh
export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
./gradlew assembleRelease          # app/build/outputs/apk/release/app-release.apk
./gradlew :airplay:testDebugUnitTest
```

## The cast keeps running when you leave RavCast
The receiver lives in a foreground service (`CastService`), started by the app and at boot, not in the screen.
`Cast` holds everything that plays; `MainActivity` only borrows the picture while it is visible.
Open another app (RavTube) during a cast and the sender stays connected:
- mirroring keeps decoding into a parked surface without showing anything (so the decoder's reference
  frames stay intact) and its sound is muted;
- a video cast pauses;
- music keeps playing.

Open RavCast again and it attaches its screen to the running decoder: the same stream, no reconnect.
A mirrored screen that isn't changing (a still laptop desktop) shows from its next change, e.g. a mouse move:
the sender only sends new pictures when something changes.
If the TV takes the hardware decoder away meanwhile, RavCast opens a new one from the stream's last codec
config; the picture may then need the sender's next key frame.

A new cast while another app is on screen: RavCast tries to open itself. Android only allows that when
"Weergeven vóór andere apps" (display over other apps) is on for RavCast; otherwise just open RavCast.
While it's off, RavCast's start screen has a button that opens that setting (or the app's settings page
on TVs without that screen; `adb shell appops set nl.tv.ravcast SYSTEM_ALERT_WINDOW allow` always works).

## Remote
- During a video cast: OK / Play/Pause pause and play, ◀ ▶ −10 / +10 s
- Back / Home leave RavCast (the cast continues in the background)
- Yellow: install the waiting update (or check for one)

## Inside
`airplay/` is the AirPlay protocol and server of [java-airplay](https://github.com/serezhka/java-airplay)
(MIT, `airplay/LICENSE-java-airplay`): FairPlay, pairing, RTSP, mirror stream decryption, HLS playlist relay.
Changes for Android: NIO only (no epoll), no JmDNS (the service advertises `_airplay._tcp` and `_raop._tcp`
via NsdManager with `TxtRecords`), Java APIs newer than API 26 replaced, and a new RTP audio reorder buffer
(16-bit sequence wrap, lost packets skipped instead of stalling).
ALAC decoder: Peter McQuillan's Java port (BSD, `airplay/LICENSE-alac`) plus `AlacDecoder`, configured from
the AirPlay stream parameters; `AlacDecoderTest` checks it sample-exact against afconvert-made ALAC.

## Updates
Like RavTube: every push to `main` builds a signed APK (`.github/workflows/release.yml`) and publishes it with
`ravcast.json` as a release of this repo; the app checks `releases/latest/download/ravcast.json` and the
yellow key installs it. Secrets `SIGNING_KEY`, `KEY_STORE_PASSWORD`, `ALIAS`, `KEY_PASSWORD`: RavCast's own key in `~/.android/ravcast`
(`cp ~/.android/ravcast/keystore.properties .`; not in git).
