// Play through the video socket and verify received frames without reserving the TV.
import { execFileSync } from 'node:child_process';
import { once } from 'node:events';
import { createWriteStream } from 'node:fs';
import { mkdtemp, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { WebSocket } from 'ws';

const token = process.env.TV_GAME_TOKEN;
if (!token) throw new Error('TV_GAME_TOKEN is required');
const seconds = Number(process.argv[2] ?? '20');
if (!Number.isInteger(seconds) || seconds < 5 || seconds > 60) throw new Error('Measure 5 through 60 seconds');
const port = Number(process.env.TV_VIDEO_PORT ?? '8794');
const folder = await mkdtemp(join(tmpdir(), 'ai-world-offscreen-'));
const video = join(folder, 'capture.h264');
const png = join(folder, 'decoded.png');
const stream = createWriteStream(video, { mode: 0o600 });
const written = once(stream, 'finish');
const connection = new WebSocket(`ws://127.0.0.1:${port}/video`, {
  headers: { Authorization: `Bearer ${token}`, 'X-AI-World-Video-Timestamps': '2', 'X-AI-World-Video-Stats': '1' },
});
const firstFrame = Promise.withResolvers();
let began;
let latest;
let frames = 0;
let dimensions;
let previousPts;
const captureIntervals = [], deliveryIntervals = [];
const inputRoundTrips = [], hostInputTimes = [];
const pendingInput = new Map();
const hostFrames = [], wireLatency = [];
let hostSkipped = 0;
let inputId = 0;

function cadence(intervals) {
  const sorted = intervals.slice().sort((a, b) => a - b);
  const at = p => Number(sorted[Math.ceil(sorted.length * p) - 1]?.toFixed(2));
  const mean = intervals.reduce((sum, value) => sum + value, 0) / intervals.length;
  const sd = Math.sqrt(intervals.reduce((sum, value) => sum + (value - mean) ** 2, 0) / intervals.length);
  return { p50: at(.5), p95: at(.95), p99: at(.99), max: at(1), sd: Number(sd.toFixed(2)) };
}

// Host timings per encoded frame: [timestamp µs, queue ms, encode ms, capture-to-send ms | null, bytes, key, read ms, sent ms].
function hostSummary() {
  if (!hostFrames.length) return undefined;
  const sends = hostFrames.map(f => f[7]);
  const captured = hostFrames.map(f => f[3]).filter(v => v !== null);
  // Without capture metadata, compare frame timestamps with send times; the fastest frame bounds the clock offset.
  const offsets = hostFrames.map(f => f[7] - f[0] / 1000);
  const fastest = Math.min(...offsets);
  return {
    frames: hostFrames.length, skipped: hostSkipped,
    keyFrames: hostFrames.filter(f => f[5]).length,
    meanBytes: Math.round(hostFrames.reduce((sum, f) => sum + f[4], 0) / hostFrames.length),
    queueMs: cadence(hostFrames.map(f => f[1])),
    encodeMs: cadence(hostFrames.map(f => f[2])),
    keyFrameEncodeMs: cadence(hostFrames.filter(f => f[5]).map(f => f[2])),
    keyFrameBytes: cadence(hostFrames.filter(f => f[5]).map(f => f[4])),
    captureToSendMs: captured.length ? cadence(captured) : undefined,
    captureToSendAboveFastestMs: cadence(offsets.map(v => v - fastest)),
    // From the tab capture to the host writing the encoded frame to the TV's socket.
    captureToWireMs: wireLatency.length ? cadence(wireLatency) : undefined,
    sendIntervalMs: cadence(sends.slice(1).map((v, i) => v - sends[i])),
  };
}

try {
  connection.on('message', (data, binary) => {
    if (!binary) {
      const message = JSON.parse(data.toString());
      if (message.videoStats) {
        hostFrames.push(...message.videoStats.frames);
        wireLatency.push(...message.wire);
        hostSkipped = message.videoStats.skipped;
      } else if (message.inputApplied) {
        const sentAt = pendingInput.get(message.inputApplied);
        if (sentAt !== undefined) {
          pendingInput.delete(message.inputApplied);
          inputRoundTrips.push(performance.now() - sentAt);
          hostInputTimes.push(message.hostMs);
        }
      } else {
        dimensions = message;
      }
      return;
    }
    const now = performance.now();
    if (dimensions.timestamps) {
      const pts = Number(data.readBigUInt64BE(0)) / 1000;
      if (previousPts !== undefined) captureIntervals.push(pts - previousPts);
      previousPts = pts;
    }
    if (latest !== undefined) deliveryIntervals.push(now - latest);
    began ??= now;
    latest = now;
    frames++;
    stream.write(dimensions.timestamps ? data.subarray(8) : data);
    if (dimensions.frameWindow && frames % 2 === 0) connection.send(JSON.stringify({ videoAck: frames }));
    firstFrame.resolve();
  });
  const closed = once(connection, 'close');
  await once(connection, 'open');
  const available = await Promise.race([firstFrame.promise.then(() => true), closed.then(() => false)]);
  if (!available) throw new Error('Host closed before sending video');
  const hold = (move) => {
    pendingInput.set(++inputId, performance.now());
    connection.send(JSON.stringify({ input: { move, look: [0, 0], held: {}, actions: [] }, inputId }));
  };
  let halfway, end;
  try {
    hold([0, 1]);
    halfway = setTimeout(() => { if (connection.readyState === WebSocket.OPEN) hold([1, 0]); }, seconds * 500);
    await Promise.race([new Promise(resolve => { end = setTimeout(resolve, seconds * 1000); }), closed]);
    if (connection.readyState !== WebSocket.OPEN) throw new Error('Host stopped during the movement test');
    hold([0, 0]);
  } finally { clearTimeout(halfway); clearTimeout(end); }
  connection.close();
  await closed;
  stream.end();
  await written;

  const checked = JSON.parse(execFileSync('ffprobe', ['-v', 'error', '-threads', '1', '-count_frames',
    '-select_streams', 'v:0', '-show_entries', 'stream=nb_read_frames', '-of', 'json', video], { encoding: 'utf8' }));
  const count = Number(checked.streams[0]?.nb_read_frames);
  if (count !== frames) throw new Error(`Only ${count} of ${frames} video frames decoded`);
  const span = (latest - began) / 1000;
  const result = {
    ...dimensions, targetFps: dimensions.fps, frames, seconds: span, fps: (frames - 1) / span,
    captureIntervalMs: cadence(captureIntervals), deliveryIntervalMs: cadence(deliveryIntervals), png,
    inputRoundTripMs: inputRoundTrips, hostInputMs: hostInputTimes, host: hostSummary(),
  };
  execFileSync('ffmpeg', ['-hide_banner', '-loglevel', 'error', '-threads', '1', '-i', video,
    '-vf', `select=eq(n\\,${Math.floor(count * .75)})`, '-frames:v', '1', png]);
  await writeFile(join(folder, 'stats.json'), JSON.stringify(result, null, 2));
  console.log(JSON.stringify(result, null, 2));
  if (result.fps < 30) process.exitCode = 1;
} finally {
  connection.terminate();
  stream.destroy();
}
