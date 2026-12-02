# AI World on Android, Android TV, and iOS

`flutter run` builds the installed game. It opens on a title that starts a new local game,
continues the last one, or lists every game kept on the phone to play, export or delete (`KeptGames`). A game exported
to a file through the share sheet can be imported back from the title's "Import a game", into a slot
of its own, so it survives a reinstall or moves to another phone; the file format is in
[`docs/mobile/game-file.md`](../../docs/mobile/game-file.md). The game itself is the shared TypeScript game, bundled into the app as
`assets/engine/game.js` by `node tools/mobile/build-engine.mjs` from the repository root. It runs
in the phone's own JavaScript engine (QuickJS on Android, JavaScriptCore on iOS), behind the Ledger
II shell (`docs/flutter-ledger-shell.md`), and is drawn by the native GLES and Metal renderers.
Saves and the private world's records are kept in app-private storage, so nothing is fetched and
no other computer is involved. See `docs/mobile/game-engine.md`.

Everything somebody says is a conversation in the shared game (`src/game/interact`): talking,
shops, quests, hiring, gifts, shrines, the jail. The app shows them all on the glass with
`ConversationBand`: the speaker's own portrait, painted by the game and sent once, the words, and
the answers as a list of 44px rows of their own, with − and + on a row that carries a number.
While somebody talks the world's controls are parked, as they are on the page.

## Android TV controls

Install a TV build configured for a game host and open **AI World** from the TV launcher.
The host runs the game and terrain jobs. The TV draws the scene and sends controller input.
Continue and Saved Games keep checkpoints on the TV. Join a World takes a shared-world invite.
OpenGL ES 2.0 TVs use a smaller world render target with simpler lighting and water.

For a direct development install, build the engine bundles with `node tools/mobile/build-engine.mjs`
and run `node tools/mobile/serve-tv.mjs` on the host with `TV_GAME_TOKEN` set privately. The service
binds to loopback and defaults to port 8792. Use `adb reverse tcp:8792 tcp:8792` over the selected
development connection. Build the APK with `--dart-define-from-file` pointing to a private JSON
file containing `TV_GAME_HOST` (`ws://127.0.0.1:8792/game` for the development tunnel) and
`TV_GAME_TOKEN`. Android TV requires a host connection. Phone and tablet builds still run locally.
Set `TV_GAME_WORLD` on the host to the shared world's WebSocket address from the invite.
Matching sessions open their shared-world connection on the Ryzen, alongside the game engine.

For hardware video playtests, run `node tools/mobile/serve-tv-video.mjs` on the Ryzen with its
render device available to Chromium. Set `TV_GAME_TOKEN` privately and set
`PLAYWRIGHT_CHROMIUM_EXECUTABLE` if using a custom browser. The stream listens on loopback port 8794.
Forward that port for development and set `TV_VIDEO_HOST` to `ws://127.0.0.1:8794/video` in the APK's
private build configuration. This build streams a 1280×720 demo world with its HUD. The service loads
that world once, at start, and keeps it: it draws only while a TV watches and is frozen in
between, so a reconnecting TV resumes the same game within a moment. Audio and the app's saved games are outside this playtest path.
Run `node tools/mobile/measure-tv-video.mjs` against the service with the same token to drive the
game offscreen and check the decoded frame rate against 30 FPS. It also reports the host's encode
time, frame interval jitter and latency from tab capture to the socket. Set `TV_VIDEO_HEIGHT=1080`
on the service to stream 1080p instead of 720p. `TV_VIDEO_TEST_PATTERN=1` streams a moving test
pattern instead of the game, and `TV_VIDEO_SOFTWARE_GL=1` draws with SwiftShader when the render
device is unavailable. Both are for measurement only. `TV_VIDEO_BITRATE` (bits per second) and
`TV_VIDEO_KEY_SECONDS` (the key frame interval, default 4) tune the stream for a slower link; a
viewer can also send `{"keyFrame":true}` to ask for a key frame at once.

A build configured with both `TV_GAME_HOST` and `TV_VIDEO_HOST` carries both renderers: the TV
drawing the world itself, and the Ryzen's video of it. Click both thumbsticks together (within 0.4 s of each other) to flip
between them; the app keeps the last choice. `TV_RENDERER=native` or `video` (the default) picks
the first one shown on a fresh install. The two sides play separate games: flipping away from
the TV renderer saves and leaves its game, and the video side picks up its demo world where it
was left.

Pair a Bluetooth controller in Android TV's accessory settings. A phone joystick app can use
the same controls if it pairs as a standard Bluetooth HID gamepad and sends Android gamepad
buttons and joystick axes.

| Control | In the game |
| --- | --- |
| Left stick or D-pad | Walk |
| Right stick left/right | Turn the view |
| A or remote OK | Talk or use |
| X | Attack |
| Hold LB / RB | Guard / run |
| Y / Select | Pack / map |
| Start or remote Menu | Options |
| Remote Back | Go back a screen, save and leave the world, or return to the TV launcher from the title |
| B or remote Back in a book | Go back |

Use the D-pad or left stick to move focus in menus, and A or remote OK to select.

For agent-driven playtests, open AI World on the TV and connect an MCP client to this local
stdio server on the machine with the existing ADB connection:

```sh
uv run --script tools/mobile/tv_mcp.py --serial "$AI_WORLD_TV_SERIAL"
```

Add `--sudo-adb` if the existing trusted ADB server runs as root. With the MCP Python SDK
installed you can also run the script with Python directly. The server can check installation,
capture the game screen, read accessible labels, and send remote buttons, taps and swipes.
All screen reads and inputs require AI World to have focus. Use a swipe across the world view
to drive the game's touch stick and take before-and-after screenshots for a bug report.

## The development scene feed

For renderer work only, the app can follow a game running in a desktop browser instead:

Flutter displays the engine's live `FrameDescription`. Its native GLES and Metal renderers receive camera matrices, lights, meshes, instance geometry, coast samples, shadow flags, cutaway state, fog and material intent through `FlutterFramePipeline`. The app opens a WebSocket to a local scene feed. It no longer creates a separate smoke world.

From the repository root, start the game page and the recording feed:

```sh
pnpm vite --port 5173 --strictPort
pnpm exec tsx server/flutter-scene-feed.ts
```

The feed opens a headless browser with `?record-only`, so the complete game loop submits each frame to the recording pipeline without issuing a WebGL draw. The render-layer adapter expands plain prop parts and placements into the same neutral mesh and instance primitives already present in `FrameDescription`. It sends gzip-compressed JSON over `ws://0.0.0.0:8788`. Set `SCENE_SOURCE`, `SCENE_FEED_PORT` or `CHANNEL` on the feed command to change its source, port or browser.

Run Flutter with a reachable feed address. Without `SCENE_FEED_URL` the app never looks for a feed:

```sh
cd client/flutter
flutter run --dart-define=SCENE_FEED_URL=ws://10.0.2.2:8788
```

`10.0.2.2` reaches the host from the Android emulator. Use `localhost` in the iOS simulator, or the host's LAN address on a physical device. The debug Android manifest allows the local cleartext WebSocket; a release build should use `wss://`.

The feed is currently a development and renderer-contract path. It transfers a whole scene about once a second, so Flutter follows the game running in the headless browser and does not yet send player input back. Dense country frames remain large even with compression. Interactive mobile play needs incremental scene transport and a Flutter input/client session.
