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
- mirroring keeps decoding (sound muted);
- a video cast pauses;
- music keeps playing.

Open RavCast again and the same stream is there, no reconnect: the newest picture shows at once, also when the
sender's screen is standing still.
How: the decoder writes into a texture of RavCast's own (`GlScreen`, a GL thread), never directly into the
screen, so it never has to switch surfaces; the GL thread draws each picture onto the screen while there is one.
Senders only send a key frame at the start and when the resolution changes, so a decoder that has to start over
(the TV took it for another app, or it failed) could show nothing until then. `MirrorVideo` therefore keeps
everything since the last key frame (up to 96 MB) and replays it into a new decoder before going on live.
Beyond 96 MB (minutes of moving video on the sender) a restarted decoder waits for the next key frame:
change the sender's window size or stop and start mirroring.

A new cast while another app is on screen: RavCast tries to open itself. Android only allows that when
"Weergeven vóór andere apps" (display over other apps) is on for RavCast; otherwise just open RavCast.
While it's off, RavCast's start screen has a button that opens that setting (or the app's settings page
on TVs without that screen; `adb shell appops set nl.tv.ravcast SYSTEM_ALERT_WINDOW allow` always works).

## Casting to a TV in standby
A cast that comes in while the TV is in standby switches it on, like the power key: `CastService` takes a short
wake lock that wakes the screen, and `MainActivity` turns the screen on when the cast opens it. "TV aanzetten"
in the settings turns this off (for example to play music without the picture coming on).
The sender can only reach RavCast while the TV keeps its network on in standby (Philips: the quick-start
setting and, on Wi-Fi, "Inschakelen met Wi-Fi (WoWLAN)"; names differ per model). If RavCast is gone from the
AirPlay list while the TV is off, that is the setting to look for.

## The TV stays on during a cast
RavCast keeps the screen on while it is open (no screensaver). But the TV also switches itself off after
hours without a press on the remote (Google TV's energy saver, the TV's switch-off timer), and a cast has no
presses. So while something is casting and RavCast is on screen, it sends itself a key that means nothing
every 4 minutes; Android counts that as activity, like a press on the remote. Not while a video cast is
paused. This works up to Android 12 (newer Android doesn't let an app send itself keys); if the TV still
switches off, set the switch-off timer / energy saver in the TV's settings to off.

## Screen and settings
Home screen in RavLauncher's style: drifting bokeh, header with clock and round buttons (update, settings),
and "Klaar om te casten" with the receiver's status. Settings (cog, or the Menu key) slide in from the right
like RavTube's: the name in AirPlay (changed live, also while casting), "Automatisch openen" (display over
other apps), "TV aanzetten" (wake from standby on a new cast) and updates.

## Remote
- During a video cast: OK / Play/Pause pause and play, ◀ ▶ −10 / +10 s
- Menu: settings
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
