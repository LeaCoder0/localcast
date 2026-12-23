# localcast

Play videos from your laptop or phone on an Android TV over home Wi-Fi. Devices find each other, and the TV remembers where you stopped.

| Folder | What it is |
|---|---|
| `tv/` | Android TV app: browse, play, resume, subtitles |
| `phone/` | Android app that shares videos from the phone |
| `laptop/` | Python server that shares folders from a computer |
| `protocol/` | the shared HTTP protocol, as Kotlin data classes |

Every source speaks the same small HTTP protocol and announces itself over mDNS as `_localcast._tcp`.

**Use it on a network you trust.** Videos are served over plain HTTP to devices on your network.

## Build the apps

```bash
./gradlew :tv:assembleDebug :phone:assembleDebug
./gradlew test
```

## Run the laptop server

Needs [uv](https://docs.astral.sh/uv/) and ffmpeg.

```bash
laptop/localcast.py --help
```

Kotlin, Jetpack Compose, Media3 and Python. MIT licensed.
