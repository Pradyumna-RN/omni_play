// Dev-only: reproduce what the Android WebView bridge does, so we can see which
// streams the engine actually picks for a recording. Nothing here is shipped.
import { readFileSync } from 'node:fs';

const pending = new Map();
function finish(id, json) {
  const resolve = pending.get(id); pending.delete(id);
  if (resolve) resolve(JSON.parse(json));
}

globalThis.MusicNative = {
  loadSession: () => '',
  locale: () => JSON.stringify({ language: 'en', country: 'US', userAgent: 'Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/135.0.0.0 Mobile Safari/537.36', androidVersion: '15' }),
  result: finish,
  event: () => {},
  cancelHttp: () => {},
  proof: (id, args) => finish('proof', JSON.stringify({ error: 'Dev harness: proof not available' })),
  http: (id, url, optionsJson) => {
    const options = JSON.parse(optionsJson);
    (async () => {
      try {
        const response = await fetch(url, { method: options.method, headers: options.headers, body: options.body || undefined });
        const buffer = Buffer.from(await response.arrayBuffer());
        let body = '';
        try { body = buffer.toString('base64'); } catch { body = ''; }
        globalThis.musicHttpResult(id, { status: response.status, headers: Object.fromEntries(response.headers.entries()), body });
      } catch (error) {
        globalThis.musicHttpResult(id, { error: true });
      }
    })();
  },
};

// The engine bundle is an IIFE that expects to find MusicNative already in place.
await import('../app/src/main/assets/engine/engine.js');

const say = (...a) => process.stdout.write(a.join(' ') + '\n');
const id = process.argv[2] || 'dQw4w9WgXcQ';
const maxHeight = Number(process.argv[3] || 1080);
const results = [];
for (const height of [0, 1080, 720]) {
  const done = new Promise((resolve) => pending.set(`test-${height}`, resolve));
  // The engine uses `native.result(id, ...)`; register a hook by calling with a known id.
  const p = globalThis.musicCall(`test-${height}`, 'resolvePair', { videoId: id, maxHeight: height });
  const response = await done;
  results.push({ maxHeight: height, response });
  say('\n=== maxHeight', height, '===');
  if (response.error) { say('ERROR', response.error.code, '-', response.error.message, '\n', response.error.diagnostic); continue; }
  say('path:', response.playbackPath);
  say('video:', response.video?.formatId, response.video?.mimeType, 'h=' + (response.video?.height ?? '?'), 'bitrate=' + ((response.video?.bitrate ?? 0) / 1e6).toFixed(2) + 'M', 'len=' + response.video?.contentLength, 'format:', response.video?.mimeType);
  say('audio:', response.audio?.formatId, response.audio?.mimeType, 'bitrate=' + ((response.audio?.bitrate ?? 0) / 1e3) + 'kbps', 'len=' + response.audio?.contentLength);
  say('video url host:', new URL(response.video.url).host);
}
process.exit(0);
