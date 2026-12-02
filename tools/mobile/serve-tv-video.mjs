// Direct development session. Chrome runs the game in a private offscreen tab.
import { randomUUID, timingSafeEqual } from 'node:crypto';
import { createRequire } from 'node:module';
import { once } from 'node:events';
import { mkdtemp, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { chromium } from 'playwright';
import { WebSocket, WebSocketServer } from 'ws';

const { build, preview } = await import(createRequire(import.meta.url).resolve('vite'));
const height = Number(process.env.TV_VIDEO_HEIGHT ?? '720');
if (height !== 720 && height !== 1080) throw new Error('TV_VIDEO_HEIGHT must be 720 or 1080');
const width = height === 1080 ? 1920 : 1280;
const fps = Number(process.env.TV_VIDEO_FPS ?? '60');
if (fps !== 30 && fps !== 60) throw new Error('TV_VIDEO_FPS must be 30 or 60');
const quality = process.env.TV_VIDEO_QUALITY ?? 'medium';
// The development link to the TV (ADB over an SSH tunnel) saturates near 6 Mbit/s: at that rate the
// stream queued, frames were skipped and controller replies took up to half a second. 3 Mbit/s kept
// 720p60 steady on the real TV.
const bitrate = Number(process.env.TV_VIDEO_BITRATE ?? (fps === 60 ? 3_000_000 : 2_000_000) * (height === 1080 ? 1.5 : 1));
if (!Number.isInteger(bitrate) || bitrate < 500_000 || bitrate > 20_000_000) throw new Error('TV_VIDEO_BITRATE must be 500000 through 20000000');
// A key frame is several times a normal frame's size; on a slow link each one arrives late.
const keyInterval = Number(process.env.TV_VIDEO_KEY_SECONDS ?? '4');
if (!(keyInterval >= 0.5 && keyInterval <= 10)) throw new Error('TV_VIDEO_KEY_SECONDS must be 0.5 through 10');
// H.264 levels: 3.1 (720p30), 3.2 (720p60), 4.0 (1080p30), 4.2 (1080p60).
const level = height === 1080 ? (fps === 60 ? '2a' : '28') : (fps === 60 ? '20' : '1f');
const testPattern = process.env.TV_VIDEO_TEST_PATTERN === '1';
const patternPage = `<!doctype html><title>AI World</title><style>html,body{margin:0;overflow:hidden;background:#000}</style>
<canvas></canvas><script>
const canvas = document.querySelector('canvas'), context = canvas.getContext('2d');
canvas.width = innerWidth; canvas.height = innerHeight;
const noise = context.createImageData(256, 256);
for (let i = 0; i < noise.data.length; i++) noise.data[i] = (i % 4 === 3) ? 255 : Math.random() * 255;
function draw(now) {
  const w = canvas.width, h = canvas.height, shift = now / 4 % w;
  const sky = context.createLinearGradient(0, 0, w, h);
  sky.addColorStop(0, 'hsl(' + (now / 40 % 360) + ',60%,45%)'); sky.addColorStop(1, '#123');
  context.fillStyle = sky; context.fillRect(0, 0, w, h);
  for (let x = -256; x < w; x += 256) context.putImageData(noise, Math.round(x + shift % 256), h - 256);
  for (let i = 0; i < 24; i++) {
    context.fillStyle = 'hsl(' + i * 15 + ',80%,55%)';
    context.fillRect((i * 97 + now / (3 + i % 5)) % w, (i * 53 + Math.sin(now / 500 + i) * 120 + h / 3) % (h - 300), 64, 64);
  }
  context.fillStyle = '#fff'; context.font = '48px sans-serif'; context.fillText(Math.round(now), 40, 80);
  // Hold the main thread for about as long as the game's own script does each frame.
  const until = performance.now() + 8;
  while (performance.now() < until);
  requestAnimationFrame(draw);
}
requestAnimationFrame(draw);
</script>`;
const token = process.env.TV_GAME_TOKEN;
if (!token) throw new Error('TV_GAME_TOKEN is required');
const producerPath = `/capture/${randomUUID()}`;
// Counts viewers. A capture belongs to one, so what a viewer that left had started cannot serve or end the next.
let session = 0;
const pagePort = Number(process.env.TV_PAGE_PORT ?? '8795');
const port = Number(process.env.TV_VIDEO_PORT ?? '8794');
const outDir = await mkdtemp(join(tmpdir(), 'ai-world-video-page-'));
const pageConfig = { base: '/', logLevel: 'error', build: { outDir, emptyOutDir: true, sourcemap: false } };
await build(pageConfig);
const app = await preview({ ...pageConfig, preview: { host: '127.0.0.1', port: pagePort, strictPort: true } });

let browser;
let viewer = null;
let timed = false;
let stats = false;
const wire = [];
let frameWindow = 0;
let sentFrames = 0;
let acknowledgedFrames = 0;
let producer = null;
let page;
const held = new Set();
let inputQueue = Promise.resolve();
let pendingMotion;
const moves = ['w', 's', 'a', 'd', 'q', 'e', 'c', 'Shift'];
const actions = new Map([['interact', 'Enter'], ['attack', 'x'], ['pack', 'i'], ['map', 'm'], ['options', 'o']]);
const authorization = Buffer.from(`Bearer ${token}`);
const listener = new WebSocketServer({ host: '127.0.0.1', port, maxPayload: 2 * 1024 * 1024,
  verifyClient: ({ req }) => {
    if (req.url === `${producerPath}/${session}`) return viewer !== null && producer === null;
    if (req.url !== '/video' || viewer !== null) return false;
    const sent = Buffer.from(req.headers.authorization ?? '');
    return sent.length === authorization.length && timingSafeEqual(sent, authorization);
  },
});

function setInput(socket, update, inputId) {
  const { move, look, held: buttons, actions: taps } = update ?? {};
  if (!Array.isArray(move) || !Array.isArray(look) || !Array.isArray(taps) || taps.length > 8) return;
  const [x, z] = move;
  const turn = look[0];
  const next = [z > .26, z < -.26, x < -.26, x > .26, turn < -.5, turn > .5, buttons?.guard === true, buttons?.run === true];
  const command = { next, taps, inputId, received: performance.now() };
  // If Chrome is busy, apply the latest held state once it responds. Button presses stay in order.
  if (!taps.length && pendingMotion?.socket === socket) {
    pendingMotion.command = command;
    return;
  }
  const slot = { socket, command };
  pendingMotion = taps.length ? undefined : slot;
  inputQueue = inputQueue.then(async () => {
    if (pendingMotion === slot) pendingMotion = undefined;
    if (viewer !== socket || !page) return;
    const { next, taps, inputId, received } = slot.command;
    for (const [i, key] of moves.entries()) {
      if (next[i] && !held.has(key)) { held.add(key); await page.keyboard.down(key); }
      else if (!next[i] && held.delete(key)) await page.keyboard.up(key);
    }
    for (const tap of taps) {
      const key = actions.get(tap);
      if (key) await page.keyboard.press(key);
    }
    if (frameWindow && Number.isSafeInteger(inputId) && socket.readyState === WebSocket.OPEN) {
      socket.send(JSON.stringify({ inputApplied: inputId, hostMs: Math.round(performance.now() - received) }));
    }
  }).catch(() => socket.close(1011));
}

// Runs in a page worker so the game's own frame work cannot delay reading, encoding or sending frames.
// It receives the captured tab's frame stream and the stream settings.
async function streamFrames({ data: { readable, options } }) {
  const { endpoint, fps, bitrate, level, frameWindow, stats, width, height, keyInterval } = options;
  const reader = readable.getReader();
  const socket = new WebSocket(endpoint);
  try {
    await new Promise((resolve, reject) => { socket.onopen = resolve; socket.onerror = () => reject(Error('Video socket failed')); });
  } catch (error) {
    reader.cancel();
    postMessage({ error: error.message });
    return;
  }
  // A closed socket ends the session even while no frame arrives (a frozen page draws none).
  socket.onclose = () => reader.cancel().catch(() => {});
  const config = { codec: 'avc1.4200' + level, width, height, framerate: fps, bitrate,
    avc: { format: 'annexb' }, latencyMode: 'realtime' };
  const hardware = { ...config, hardwareAcceleration: 'prefer-hardware' };
  let supported = false;
  try {
    ({ supported } = await VideoEncoder.isConfigSupported(hardware));
  } catch {
    // The software configuration is tried below.
  }
  let sent = 0, acknowledged = 0;
  const skipped = { encoder: 0, socket: 0, window: 0 };
  let keyWanted = false;
  socket.onmessage = ({ data }) => { if (data === 'key') keyWanted = true; else acknowledged = Number(data); };
  // Optional per-frame timings: when the tab handed the frame over, when encoding started and ended.
  const pending = new Map(), timings = [];
  let encoder;
  try {
    encoder = new VideoEncoder({
      output(chunk) {
        if (socket.readyState !== WebSocket.OPEN) return;
        const bytes = new Uint8Array(8 + chunk.byteLength);
        new DataView(bytes.buffer).setBigUint64(0, BigInt(chunk.timestamp));
        chunk.copyTo(bytes.subarray(8));
        socket.send(bytes);
        sent++;
        if (!stats) return;
        const begun = pending.get(chunk.timestamp);
        pending.delete(chunk.timestamp);
        if (begun) {
          const now = performance.now();
          timings.push([chunk.timestamp, +(begun.encode - begun.read).toFixed(2), +(now - begun.encode).toFixed(2),
            begun.capture === undefined ? null : +(now - begun.capture).toFixed(2), chunk.byteLength, chunk.type === 'key' ? 1 : 0,
            +begun.read.toFixed(2), +now.toFixed(2)]);
        }
        if (timings.length >= 30) socket.send(JSON.stringify({ frames: timings.splice(0), skipped }));
      },
      error(error) { console.error(error.message); socket.close(); },
    });
    encoder.configure(supported ? hardware : config);
  } catch (error) {
    // Report the failure, or startCapture would wait for a start message that never comes.
    reader.cancel().catch(() => {});
    if (encoder && encoder.state !== 'closed') encoder.close();
    socket.close();
    postMessage({ error: `Video encoder could not start: ${error.message}` });
    return;
  }
  postMessage({ started: true, hardware: supported });
  let lastKey = -Infinity;
  try {
    while (socket.readyState === WebSocket.OPEN) {
      const { value, done } = await reader.read();
      if (done) break;
      const read = performance.now();
      const queued = encoder.encodeQueueSize;
      const skip = queued >= 3 ? 'encoder' : socket.bufferedAmount >= 524288 ? 'socket'
        : frameWindow && sent - acknowledged + queued >= frameWindow ? 'window' : undefined;
      if (!skip) {
        const since = value.timestamp - lastKey;
        // Requested key frames come at most four times a second, so a confused TV cannot flood the link.
        const keyFrame = since >= keyInterval * 1_000_000 || (keyWanted && since >= 250_000);
        if (keyFrame) { lastKey = value.timestamp; keyWanted = false; }
        if (stats) pending.set(value.timestamp, { read, encode: performance.now(), capture: value.metadata?.().captureTime });
        encoder.encode(value, { keyFrame });
      } else skipped[skip]++;
      value.close();
    }
  } catch {
    // The capture ended or the socket closed; either way this session is over.
  } finally {
    reader.cancel().catch(() => {});
    if (encoder.state !== 'closed') encoder.close();
    socket.close();
    postMessage({ error: 'Video capture stopped' });
  }
}

// One game page lives as long as the service, so a viewer that leaves and comes back (the TV
// flipping renderers, or reconnecting) resumes the same game in a moment instead of waiting for a
// new browser and world. Nobody watching freezes the page, which stops its drawing.
let game;
let cdp;
function openGame() {
  if (game) return game;
  const launch = launchGame().catch((error) => {
    // A newer launch may have replaced this one after its browser exited.
    if (game === launch) game = undefined;
    throw error;
  });
  game = launch;
  return game;
}

// A failed pause only costs drawing nobody sees. A failed resume would stream a frozen page, so it fails the start.
async function pauseGame(paused) {
  if (!cdp && paused) return;
  try {
    if (!cdp) throw new Error('the game page is closed');
    await cdp.send('Page.setWebLifecycleState', { state: paused ? 'frozen' : 'active' });
  } catch (error) {
    if (!paused) throw new Error(`Could not resume the offscreen game: ${error.message}`);
    console.error(`Could not pause the offscreen game: ${error.message}`);
  }
}

async function launchGame() {
  const launched = await chromium.launch({
    headless: true,
    ignoreDefaultArgs: ['--disable-dev-shm-usage'],
    ...(process.env.PLAYWRIGHT_CHROMIUM_EXECUTABLE
      ? { executablePath: process.env.PLAYWRIGHT_CHROMIUM_EXECUTABLE } : { channel: 'chromium' }),
    // Measurement hosts without the render device can draw with SwiftShader instead.
    args: [...(process.env.TV_VIDEO_SOFTWARE_GL === '1'
      ? ['--use-gl=angle', '--use-angle=swiftshader', '--enable-unsafe-swiftshader']
      : ['--use-gl=angle', '--use-angle=vulkan',
        '--enable-features=Vulkan,AcceleratedVideoEncoder,AcceleratedVideoEncodeLinux,DefaultANGLEVulkan,VulkanFromANGLE',
        '--disable-vulkan-surface', '--disable-software-rasterizer']),
      // The routed pattern page has no server address, so Chrome would treat the loopback socket as a local-network request.
      ...(testPattern ? ['--disable-features=LocalNetworkAccessChecks'] : []), '--enable-gpu', '--disable-gpu-sandbox', '--ozone-platform=headless',
      '--allow-http-screen-capture', '--enable-usermedia-screen-capturing',
      '--auto-select-tab-capture-source-by-title=AI World'],
  });
  browser = launched;
  // Only this browser's exit clears the game; a browser from a failed earlier attempt must not.
  launched.on('disconnected', () => {
    if (browser !== launched) return;
    browser = game = page = cdp = undefined;
  });
  try {
    await loadGame(launched);
  } catch (error) {
    // A failed attempt frees its Chromium, or every retry would leave one holding the GPU.
    await launched.close().catch(() => {});
    throw error;
  }
  console.log('The offscreen game is drawing');
}

async function loadGame(launched) {
  page = await launched.newPage({ viewport: { width, height }, deviceScaleFactor: 1 });
  // Keep shadows at a smaller map size so moving the camera has room to meet the stream cadence.
  await page.addInitScript((level) => localStorage.setItem('ai.world/quality', level), quality);
  page.on('console', (m) => console.log('[page]', m.type(), m.text().slice(0, 300)));
  page.on('pageerror', (error) => console.error(`Offscreen game: ${error.message}`));
  if (testPattern) {
    // A moving 2D pattern measures capture, encoding and sending at full rate without the game's GPU load.
    await page.route(`http://127.0.0.1:${pagePort}/pattern`, (route) => route.fulfill({ contentType: 'text/html', body: patternPage }));
    await page.goto(`http://127.0.0.1:${pagePort}/pattern`);
  } else {
    await page.goto(`http://127.0.0.1:${pagePort}/?world=road&seed=3`, {
      waitUntil: 'domcontentloaded', timeout: 65_000,
    });
    await page.waitForFunction(() => document.querySelector('#gameContainer canvas') && document.querySelector('#loading').style.display === 'none',
      null, { timeout: 65_000 });
  }
  // Grade only the game's canvas: filtering the whole page adds a full-frame compositing pass that
  // cost about a fifth of the 1080p frame rate on the Ryzen.
  await page.addStyleTag({ content: '#gameContainer canvas { filter: saturate(1.18) contrast(1.06); }' });
  cdp = await page.context().newCDPSession(page);
}

async function startCapture(id) {
  await openGame();
  // The viewer left while the game was loading.
  if (id !== session || viewer === null) return;
  await pauseGame(false);
  const endpoint = `ws://127.0.0.1:${port}${producerPath}/${id}`;
  const reply = await cdp.send('Runtime.evaluate', {
    awaitPromise: true, userGesture: true, returnByValue: true,
    expression: `(async (options) => {
      const {fps} = options;
      const capture = await navigator.mediaDevices.getDisplayMedia({preferCurrentTab:true, audio:false,
        video:{displaySurface:'browser',width:innerWidth,height:innerHeight,frameRate:{ideal:fps,max:fps}}});
      const track = capture.getVideoTracks()[0];
      if (track.getSettings().displaySurface !== 'browser') {
        track.stop();
        throw Error('Only the game tab can be captured');
      }
      const readable = new MediaStreamTrackProcessor({track}).readable;
      const source = URL.createObjectURL(new Blob(['onmessage = ' + ${JSON.stringify(streamFrames.toString())}],
        {type: 'text/javascript'}));
      const worker = new Worker(source);
      URL.revokeObjectURL(source);
      const started = new Promise((resolve, reject) => {
        worker.onmessage = ({data}) => {
          if (data.started) resolve(data);
          else { track.stop(); worker.terminate(); reject(Error(data.error ?? 'Video capture stopped')); }
        };
        worker.onerror = (event) => { track.stop(); reject(Error(event.message)); };
      });
      worker.postMessage({readable, options: {...options, width: innerWidth, height: innerHeight}}, [readable]);
      const {hardware} = await started;
      return {hardware, capture: track.getSettings()};
    })(${JSON.stringify({ endpoint, fps, bitrate, level, frameWindow, stats, keyInterval })})`,
  });
  if (reply.exceptionDetails || !reply.result.value) {
    throw new Error(`Offscreen tab capture did not start: ${reply.exceptionDetails?.exception?.description ?? 'no result'}`);
  }
  const { hardware, capture } = reply.result.value;
  console.log(`Capture ${capture.width}x${capture.height} at up to ${capture.frameRate} fps, hardware encoder ${hardware ? 'available' : 'unavailable'}`);
}

listener.on('connection', (socket, request) => {
  if (request.url.startsWith(producerPath)) {
    producer = socket;
    viewer.send(JSON.stringify({ width, height, fps, timestamps: timed, frameWindow }));
    socket.on('message', (bytes, binary) => {
      if (producer !== socket || viewer?.readyState !== WebSocket.OPEN) return;
      if (!binary) {
        if (stats) viewer.send(`{"videoStats":${bytes.toString()},"wire":${JSON.stringify(wire.splice(0))}}`);
        return;
      }
      // Chrome stamps captured frames with the system's monotonic clock in microseconds, as Node's hrtime does.
      if (stats) wire.push(Number(process.hrtime.bigint() / 1000n - bytes.readBigUInt64BE(0)) / 1000);
      if (viewer.bufferedAmount > 1_048_576) { viewer.close(1011, 'Video fell behind'); return; }
      sentFrames++;
      viewer.send(timed ? bytes : bytes.subarray(8), { binary: true });
    });
    socket.on('close', () => {
      if (producer !== socket) return;
      producer = null;
      viewer?.close(1011, 'Video capture stopped');
    });
  } else {
    viewer = socket;
    const id = ++session;
    const protocol = request.headers['x-ai-world-video-timestamps'];
    timed = protocol === '1' || protocol === '2';
    stats = request.headers['x-ai-world-video-stats'] === '1';
    wire.length = 0;
    // The TCP socket can accept seconds of video while the TV is stalled. Count frames
    // accepted by its decoder so the producer can skip new captures before encoding them.
    frameWindow = protocol === '2' ? Math.ceil(fps / 6) : 0;
    sentFrames = acknowledgedFrames = 0;
    socket.on('message', (bytes, binary) => {
      if (binary || bytes.length > 4096) return;
      try {
        const { input, inputId, videoAck, keyFrame } = JSON.parse(bytes.toString());
        if (input) setInput(socket, input, inputId);
        // A TV decoder that lost its place asks for a fresh key frame rather than waiting for one.
        if (keyFrame === true && producer?.readyState === WebSocket.OPEN) producer.send('key');
        if (frameWindow && Number.isSafeInteger(videoAck) && videoAck > acknowledgedFrames && videoAck <= sentFrames &&
            producer?.readyState === WebSocket.OPEN) {
          acknowledgedFrames = videoAck;
          producer.send(String(videoAck));
        }
      } catch { socket.close(1008); }
    });
    socket.on('close', () => {
      pendingMotion = undefined;
      inputQueue = inputQueue.then(async () => {
        if (page) for (const key of held) await page.keyboard.up(key);
        held.clear();
        if (viewer === null) await pauseGame(true);
      }).catch(() => {});
      viewer = null;
      producer?.close();
      producer = null;
    });
    void startCapture(id).catch((error) => {
      console.error(`TV video startup failed: ${error.message}`);
      socket.close(1011, 'Video could not start');
    });
  }
  socket.on('error', () => socket.terminate());
});
await once(listener, 'listening');
console.log('TV H.264 host is listening on loopback');
// Load the world now, so the first viewer does not wait for it.
void openGame().then(() => viewer === null && pauseGame(true))
  .catch((error) => console.error(`The offscreen game could not start yet: ${error.message}`));

async function close() {
  for (const socket of listener.clients) socket.terminate();
  listener.close();
  await browser?.close();
  await app.close();
  await rm(outDir, { recursive: true, force: true });
}
process.once('SIGTERM', () => void close());
process.once('SIGINT', () => void close());
