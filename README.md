# Convoy: road trip walkie-talkie for Android

Friends in different cars join one **room** and get:

| Feature | How it works |
|---|---|
| **Push-to-talk** (walkie-talkie) | Hold the big button, speak, release. Voice is 16 kHz, compressed with IMA ADPCM (~65 kbps), sent in 40 ms frames over a WebSocket and played instantly on every other phone. You hear a beep when you press. |
| **Open mic / group call** | Toggle it on and everyone hears you continuously, like a conference call. Several people can talk at once (one audio stream per speaker, mixed by Android). Uses echo cancellation and noise suppression where the phone supports them. |
| **Live map** | Google Maps. Every car shows as a coloured circle with the person's initial; it turns red while they're talking. "Show all" fits the whole convoy. Tap a friend's bubble to navigate to them. |
| **Place search + shared destination** | "Search places" (Google Places). Pick a place, then **Send to group**: everyone gets a 🧭 button that opens turn-by-turn navigation in Google Maps. Long-press it to clear. |
| **Speed and distance** | Each phone shares its GPS position and speed every 2 seconds. The list shows each friend's **km/h**, **distance from you**, and when they were last seen. Your own speed shows big on the map. |
| **Listen together** | Anyone can "Share a song" (MP3/M4A from the phone). It uploads once, every phone downloads it, and playback is synced using the server clock (drift is corrected every 3 s). Play / pause / seek / stop controls everyone. Music ducks automatically when someone talks. |
| **Quick chat** | Short text messages ("chai stop in 10 km?") with a sound alert. |
| **Background mode** | Runs as a foreground service with a notification, so voice, location and music keep working with the screen off or Maps open. Tap **Leave** in the notification to disconnect. |

```
 Phone A ─┐                         ┌─ Phone B
 Phone C ─┼── wss://  Convoy server ┼─ Phone D
          │   (rooms, voice relay,  │
          │    locations, music,    │
          │    clock sync, chat)    │
```

Phones are on different mobile networks, so they can't reach each other directly. A small relay server sits in the middle. It's ~300 lines of Node.js and runs fine on a free host.

---

## 1. Deploy the server (5 minutes, free)

**Render (recommended)**
1. Push this repo to GitHub.
2. On [render.com](https://render.com) choose **New → Blueprint**, pick the repo. It reads `render.yaml` and creates `convoy-server`.
3. When it's live you get a URL like `https://convoy-server-xxxx.onrender.com`. Open `/health` in a browser; it should show `{"ok":true,...}`.

Free Render services go to sleep when idle. The first connection after a break takes about a minute while it wakes up; the app reconnects on its own. Open the `/health` URL in a browser a few minutes before you set off.

**Anything else that runs Node 18+ or Docker works too** (Railway, Fly.io, a VPS): `cd server && npm install && npm start` (uses `PORT`, default 8080). A `Dockerfile` is included.

**Testing at home on Wi-Fi:** run `npm start` on your laptop and enter `http://<laptop-ip>:8080` in the app.

## 2. Get the APK

**Option A: GitHub Actions (no Android Studio needed)**
Push the repo to GitHub. The workflow in `.github/workflows/build-apk.yml` builds a signed APK on every push (about 4 to 6 minutes). Open the repo's **Releases** page on your phone and download `Convoy.apk`. Share that link with your friends.

**Option B: Android Studio**
Open the `android/` folder, wait for Gradle sync, then **Build → Build APK(s)**. You'll find the APK at `android/app/build/outputs/apk/`.

Every build is signed with the same key (`android/app/convoy.keystore`), so new versions install over old ones without uninstalling first. It's fine for a private trip app. Replace the keystore before you publish anywhere.

## 3. Use it on the trip

1. Install the APK. Android will ask you to allow installs from your browser or file manager.
2. Open Convoy and enter your name and a room code (tap **New room** and share it). The server URL is built in (`SERVER_URL` in `JoinActivity.kt`); change it there and rebuild if you deploy your own server.
3. Allow **Microphone**, **Location** and **Notifications**.
4. Everyone in the same room sees each other on the map. Hold the button to talk.

Tips:
- In the car, connect the phone to the car's Bluetooth or use earphones, especially with open mic, to avoid echo.
- Turn off battery optimisation for Convoy (Settings → Apps → Convoy → Battery → Unrestricted). Some phones (Xiaomi, Oppo, Vivo, Samsung) kill background apps aggressively.
- Data use: push-to-talk only uses data while someone talks (~8 KB/s per speaker). Location is tiny. A 5 MB song is downloaded once per phone.

## Project layout

```
server/            Node.js relay (ws). `npm test` runs an end-to-end test of every message type
android/           Kotlin app. Google Maps key: GitHub secret MAPS_API_KEY (CI) or MAPS_API_KEY=... in android/local.properties
  app/src/main/java/com/jaswanth/convoy/
    JoinActivity.kt    name / room / server + permissions
    MainActivity.kt    map, member list, music, chat, PTT
    ConvoyService.kt   foreground service: connection, GPS + speed, voice, music, clock sync
    ConvoyClient.kt    WebSocket with auto-reconnect (OkHttp)
    AudioEngine.kt     mic capture, per-speaker playback, jitter buffer
    Adpcm.java         voice codec
    MusicSync.kt       upload/download + synced playback
.github/workflows/  APK build + GitHub Release
render.yaml        one-click server deploy
```

## Protocol (for extending it)

WebSocket `/ws`, JSON text messages plus binary voice frames.

| Client → server | Server → client |
|---|---|
| `join {room,id,name}` | `welcome {id,members[],music,serverTime}` |
| `loc {lat,lng,speed,heading,acc}` | `member {m}` · `left {id}` |
| `music {a: load/play/pause/seek/stop, trackId,title,pos}` | `music {s}` (state: trackId, playing, pos, at) |
| `chat {text}` | `chat {from,text}` |
| `ping {c}` | `pong {c,s}` (clock offset = s + rtt/2 − now) |
| binary: ADPCM frame | binary: `[idLen][senderId][ADPCM frame]` |

HTTP: `POST /upload?room=CODE` (raw body, max 40 MB) → `{trackId}`, `GET /track/:id` (supports Range), `GET /health`.

## Ideas for v2
- PTT from a Bluetooth headset button or a volume key
- Route line to the lead car, "regroup" alert when someone falls more than X km behind
- Opus codec via MediaCodec for better quality at lower data use
- SOS button that shares exact location with the group
- Room password, and Spotify/YouTube Music "follow the DJ" links
