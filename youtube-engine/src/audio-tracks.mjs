/**
 * YouTube serves auto-dubbed translations of a recording as extra audio formats on the same
 * video. The mix YouTube itself considers original is the one marked as the default audio
 * track; every translation is marked `audioIsDefault: false` (with `acont=dubbed` in xtags).
 *
 * The player's quality ranking is by bitrate, and a translation can be encoded a few kbps
 * above the original, so without this filter playback can come out in a translated language.
 * Recordings with a single audio track carry no track metadata at all and are left untouched.
 */
export function preferOriginalAudio(formats) {
  const originals = formats.filter(f => !f.has_audio || !f.audio_track || f.audio_track.audio_is_default !== false);
  // An unrecognised response must still play: fall back to everything rather than nothing.
  return originals.length ? originals : formats;
}
