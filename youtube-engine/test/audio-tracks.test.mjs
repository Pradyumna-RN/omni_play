import test from 'node:test';
import assert from 'node:assert/strict';
import { preferOriginalAudio } from '../src/audio-tracks.mjs';

const format = (itag, bitrate, track, extra = {}) => ({
  itag, bitrate, has_audio: true, has_video: extra.has_video ?? false,
  ...(track ? { audio_track: track } : {}), ...extra,
});
const original = id => ({ id, display_name: 'English (US) original', audio_is_default: true });
const dub = (id, name) => ({ id, display_name: name, audio_is_default: false });

test('a translated dub never replaces the original mix, even when it encodes at a higher bitrate', () => {
  const formats = [
    format(140, 131_867, dub('pl.3', 'Polish')),
    format(140, 131_814, original('en-US.4')),
    format(140, 131_797, dub('hi.3', 'Hindi')),
  ];
  const picked = preferOriginalAudio(formats);
  assert.deepEqual(picked.map(f => f.audio_track.id), ['en-US.4']);
});

test('every quality variant of the original track survives the filter', () => {
  const formats = [
    format(249, 50_000, original('en-US.4')),
    format(250, 70_000, original('en-US.4')),
    format(251, 136_000, original('en-US.4')),
    format(251, 137_000, dub('hi.3', 'Hindi')),
  ];
  assert.deepEqual(preferOriginalAudio(formats).map(f => f.itag), [249, 250, 251]);
});

test('a single-track recording without track metadata is returned untouched', () => {
  const formats = [format(140, 130_000), format(251, 136_000)];
  assert.deepEqual(preferOriginalAudio(formats), formats);
});

test('an answer whose tracks are all marked non-default still plays something', () => {
  const formats = [format(140, 130_000, dub('ar.3', 'Arabic')), format(140, 129_000, dub('de.3', 'German'))];
  assert.deepEqual(preferOriginalAudio(formats), formats);
});

test('video-only formats are never removed by the audio-track filter', () => {
  const formats = [
    format(137, 4_000_000, null, { has_audio: false, has_video: true }),
    format(140, 130_000, original('en-US.4')),
    format(140, 131_000, dub('hi.3', 'Hindi')),
  ];
  assert.deepEqual(preferOriginalAudio(formats).map(f => f.itag), [137, 140]);
});
