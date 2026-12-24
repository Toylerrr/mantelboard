# Mantelboard

An open-source wall dashboard for Android TV, Google TV, Fire TV and Android tablets. It shows your calendars, weather, cameras, Home Assistant, news and your own numbers on a screen you already have. You set it up from a browser on your computer.

![The "Everything" layout](docs/everything.png)

- **Free, with nothing held back.** There are no accounts, subscriptions, ads or analytics.
- **Local.** The app connects straight to your cameras, Home Assistant and calendars. No server of ours is involved, because there isn't one.
- **Native.** Kotlin and Jetpack Compose, about 2.5 MB.

## Screenshots

These use made-up data.

| | |
| --- | --- |
| ![Four cameras beside the clock, weather and coming events](docs/cameras-sand.png) Cameras, Sand theme | ![A month calendar with coming events and weather](docs/calendar-light.png) Calendar, light theme |
| ![Numbers, a gauge, a graph and news](docs/business.png) Numbers for a business | ![Layouts on the settings page](docs/settings-layouts.png) Arranging layouts from a computer |
| ![Adding cameras from an NVR on the settings page](docs/settings-cameras.png) Adding the cameras of an NVR | |

## Install

You need Android 7 or later. That includes Fire TV devices with Fire OS 6 or later. Fire TV sticks that run Vega OS are not Android and cannot run it.

1. Build the APK (see below) or take one from a release.
2. Copy it to the device. On a TV, turn on developer options and use `adb connect <TV address>` and then `adb install app-release.apk`, or use a sideloading app.
3. Open Mantelboard. It shows an address, a QR code and a six-digit code.
4. On a computer on the same network, open the address, such as `http://192.168.1.50:8088`, and type the code.

To see the address and a new code later, press OK on the remote or tap the board. The settings page works while Mantelboard is open on the screen.

## What it shows

| Tile | Notes |
| --- | --- |
| Clock | Normal or flip clock, and extra time zones |
| Month calendar, Coming up | Any ICS link or uploaded `.ics` file, or a Home Assistant calendar. Read only |
| Weather | Open-Meteo, or a Home Assistant weather entity to stay fully local |
| Camera | Reolink, found on your network by itself with every camera of an NVR, RTSP, any still-picture address, or Home Assistant. The whole picture is shown unless you choose to fill the tile |
| Home Assistant | Live states. Lights, switches, fans, scenes and scripts can be switched from the board if you allow it for each one |
| Devices | Whether a printer, router or server is up |
| Number, Graph, Gauge | Typed in, or from Home Assistant, REST, GraphQL or InfluxDB |
| Photos | Albums from your own [Immich](https://immich.app) server, photos you upload to the board, or both |
| News, Message, Quote, Countdown, Logo | |

Any tile can take turns between several kinds of content. A board can have several layouts, and left and right on the remote (or a swipe on a tablet) change between them. There are five starting layouts, landscape and portrait, three themes and two tile styles.

## Camera alerts

When a camera sees something, live video opens with sound, on the whole screen or in an area you choose, then closes by itself. The camera does not need a tile of its own. An alert also wakes the board at night.

There are three ways to trigger one:

- **Reolink push.** Copy the webhook address from the camera's settings in Mantelboard into the camera's own page, under Settings, Surveillance, Push, For developers.
- **Polling.** For Reolink cameras without that option, the board can ask every three seconds.
- **Home Assistant.** Any sensor that turns on, or an automation.

Live video uses the camera's smaller "sub" stream. Most TV sticks can decode only one or two streams at once, so prefer still pictures for tiles.

## Reolink connections

Mantelboard can reach a Reolink camera or NVR in two ways: through its web access and RTSP, or with the protocol that Reolink's own apps use, on port 9000. It tries the first and then the other, separately for each camera, and remembers what worked. You can also fix one way with "Connect with" in the camera's settings. Checking for detections by polling needs the web access.

## Home Assistant

Enter its address and a long-lived access token. Settings also shows YAML to paste into Home Assistant, so that automations and voice commands can control the board:

| Address | Does |
| --- | --- |
| `/hook/<token>/camera/<name or id>` | Opens a camera. Options: `type`, `seconds` |
| `/hook/<token>/message?text=…` | Shows a message. Option: `seconds` |
| `/hook/<token>/screen?state=off` | Goes dark. Also `on`, and `auto` to follow the night hours |
| `/hook/<token>/dismiss` | Closes an alert or message |

Each accepts GET or POST. Every TV has its own address and token, so "show the doorbell on the living room TV" means calling that TV.

## Good to know

- **Starting after a power cut.** From Android 10, an app may open itself only if you allow "Display over other apps" for it in Android's settings.
- **Alerts appear only while Mantelboard is open.** They do not pop up over other apps.
- **Security.** The settings page uses plain http, so use it on a network you trust and do not forward its port to the internet. Passwords and tokens are stored in the app's private storage and are never sent back to the settings page, but the backup file does contain them.
- **Weather.** Open-Meteo is free for non-commercial use. A business should [check its terms](https://open-meteo.com/en/terms) or use a Home Assistant weather entity.

## Build

You need JDK 17 or later and the Android SDK.

```sh
./gradlew :app:assembleDebug        # an APK to try
./gradlew :app:assembleRelease      # small and fast, needs a signing key
./gradlew :app:testDebugUnitTest    # tests, and screenshots in app/build/screens
```

To sign releases, create a key with `keytool` and put `mantelboard.keystore`, `mantelboard.keystorePassword`, `mantelboard.keyAlias` and `mantelboard.keyPassword` in `~/.gradle/gradle.properties`.

To work on the settings page without a TV, see `PageServer.kt`. The code is laid out as follows:

- `data/` talks to calendars, cameras, Home Assistant and the rest.
- `engine/` keeps everything fresh and raises alerts.
- `ui/` draws the board.
- `server/` and `assets/web/` are the settings page.

## Licence

MIT. The Barlow typeface is under the [SIL Open Font License](app/src/main/assets/web/fonts/OFL.txt). Weather data by [Open-Meteo.com](https://open-meteo.com/), CC BY 4.0.

How to speak Reolink's own protocol was learned from [reolink-desktop](https://github.com/Toylerrr/reolink-desktop), [reolink_aio](https://github.com/starkillerOG/reolink_aio), [reolink-native-linux](https://github.com/TodesengelX/reolink-native-linux) and [Neolink](https://github.com/QuantumEntangledAndy/neolink).

Mantelboard is an independent project written from scratch. It is not connected to QRK Board, Reolink or Home Assistant.
