package labs.rtensor.music.playback

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.source.CompositeMediaSource
import androidx.media3.exoplayer.source.ForwardingTimeline
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.Allocator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import labs.rtensor.music.data.Master
import labs.rtensor.music.data.ResolvedAudio
import labs.rtensor.music.data.Source
import labs.rtensor.music.data.Track
import labs.rtensor.music.sources.PlaybackSources
import org.json.JSONObject
import java.io.IOException

/** Resolve before constructing the child source/cache: formats must never be
 * switched inside a byte-range request. The controller keeps the YouTube
 * catalogue item while the child player reads the selected recording. */
@UnstableApi
class ProviderMediaSourceFactory(private val fallback: MediaSource.Factory, private val remote: MediaSource.Factory,
    private val sources: PlaybackSources,
    /** A song saved on this device plays from its file, uncached and without any network. */
    private val offline: (Track) -> android.net.Uri? = { null },
    private val local: MediaSource.Factory = fallback,
    /** True when the picture needs the adaptive pair: above 720p only split streams exist. */
    private val hd: (Track) -> Boolean = { false },
    /** Height ceiling for the pair, 0 asks for the best up to 1080. */
    private val maxHd: () -> Int = { 0 },
    private val resolveHd: suspend (Track, Int) -> labs.rtensor.music.data.YouTubeSource.VideoPair =
        { _, _ -> throw IOException("HD video is unavailable in this build.") },
    /** Builds the playable merged source from the resolved video-only and audio-only streams. */
    private val mergeHd: (MediaItem, ResolvedAudio, ResolvedAudio) -> MediaSource =
        { _, _, _ -> throw IOException("HD video is unavailable in this build.") },
    /** Kept last so existing trailing-lambda call sites keep binding to it. */
    private val resolveCatalogue: suspend (Track) -> Track = { throw IOException("Spotify matching is unavailable in this build.") }) : MediaSource.Factory by fallback {
    override fun createMediaSource(mediaItem: MediaItem): MediaSource {
        val track = runCatching { mediaItem.mediaMetadata.extras?.getString("catalogue_track")?.let { Track.fromJson(JSONObject(it)) } }.getOrNull()
        if (track != null && track.source == Source.YOUTUBE) offline(track)?.let { file ->
            return local.createMediaSource(mediaItem.buildUpon().setUri(file).setMimeType(null).setCustomCacheKey(null).build())
        }
        if (track == null || track.source != Source.YOUTUBE ||
            (!sources.enabled && !labs.rtensor.music.spotify.SpotifyTrackMatcher.pending(track) && !hd(track))) return fallback.createMediaSource(mediaItem)
        return ProviderMediaSource(mediaItem, track, fallback, remote, sources, resolveCatalogue, hd, maxHd, resolveHd, mergeHd)
    }
}

@UnstableApi
private class ProviderMediaSource(private var item: MediaItem, private val track: Track,
    private val fallback: MediaSource.Factory, private val remote: MediaSource.Factory,
    private val sources: PlaybackSources, private val resolveCatalogue: suspend (Track) -> Track,
    private val hd: (Track) -> Boolean = { false }, private val maxHd: () -> Int = { 0 },
    private val resolveHd: suspend (Track, Int) -> labs.rtensor.music.data.YouTubeSource.VideoPair =
        { _, _ -> throw IOException("HD video is unavailable in this build.") },
    private val mergeHd: (MediaItem, ResolvedAudio, ResolvedAudio) -> MediaSource =
        { _, _, _ -> throw IOException("HD video is unavailable in this build.") }) : CompositeMediaSource<Unit>() {
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var child: MediaSource? = null
    private var job: Job? = null
    private var released = false
    private var generation = 0
    private var failure: IOException? = null
    private var displayItem = item
    override fun getMediaItem(): MediaItem = displayItem

    override fun prepareSourceInternal(mediaTransferListener: TransferListener?) {
        if (released) scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        released = false; failure = null; displayItem = item
        val activeGeneration = ++generation
        super.prepareSourceInternal(mediaTransferListener)
        val handler = Handler(checkNotNull(Looper.myLooper()))
        val key = item.localConfiguration?.customCacheKey ?: item.mediaId
        val local = runCatching { item.mediaMetadata.extras?.getString("local_master")?.let { Master.fromJson(JSONObject(it)) } }.getOrNull()
        val fallbackLabel = item.mediaMetadata.extras?.getString("fallback_route") ?: item.mediaMetadata.extras?.getString("route") ?: "YouTube"
        job = scope.launch {
            try {
                val selected = sources.choose(track, key, local)
                // Provider/local matches do not need a YouTube search. Otherwise resolve just
                // the requested Spotify recording, not the rest of its playlist.
                val matched = if (selected == null && local == null && labs.rtensor.music.spotify.SpotifyTrackMatcher.pending(track)) resolveCatalogue(track) else track
                // Above 720p the picture only exists as two adaptive streams. Resolve the pair
                // here, off the main thread, and fall back to the muxed path if it fails.
                val pair = if (selected == null && local == null && hd(track)) {
                    val hd = runCatching { resolveHd(track, maxHd()) }
                    hd.exceptionOrNull()?.let { error ->
                        android.util.Log.w("HUM_HD", "HD video pair unavailable for ${track.url}; falling back to muxed transport", error)
                    }
                    hd.getOrNull()
                } else null
                handler.post {
                    if (released || generation != activeGeneration) return@post
                    try {
                        // Read the item now: its metadata may have been updated while resolving.
                        val baseItem = if (matched !== track) {
                            val extras = Bundle(item.mediaMetadata.extras ?: Bundle()).apply { putString("catalogue_track", matched.json().toString()) }
                            item.buildUpon().setUri(matched.url).setMediaMetadata(item.mediaMetadata.buildUpon().setExtras(extras).build()).build()
                        } else item
                        sources.selected(key, selected, fallbackLabel)
                        val label = selected?.requestedLabel ?: fallbackLabel
                        val extras = Bundle(baseItem.mediaMetadata.extras ?: Bundle()).apply { putString("route", label) }
                        displayItem = baseItem.buildUpon().setMediaMetadata(baseItem.mediaMetadata.buildUpon().setExtras(extras).build()).build()
                        val physical = if (selected == null) baseItem else baseItem.buildUpon().setUri(selected.url)
                            .setMimeType(selected.transportMime)
                            .setStreamKeys(selected.streamKeys)
                            .setCustomCacheKey(if (selected.transportMime in setOf("application/dash+xml", "application/x-mpegURL")) null else "$key:${selected.cacheKey}")
                            .build()
                        child = when {
                            selected != null -> selected.appleAsset?.let { labs.rtensor.music.apple.AppleMediaSource.create(physical, it) }
                                ?: remote.createMediaSource(physical)
                            pair != null -> mergeHd(baseItem, pair.video, pair.audio)
                            else -> fallback.createMediaSource(physical)
                        }
                        prepareChildSource(Unit, checkNotNull(child))
                    } catch (e: Exception) { failure = IOException("The connected source could not be prepared.", e) }
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (error: Exception) { handler.post { if (!released && generation == activeGeneration) failure = IOException(
                if (error is labs.rtensor.music.data.SourceException) error.message else "The connected sources could not be resolved.", error) } }
        }
    }

    /** A metadata-only edit (an artist found later) must not rebuild the playing source:
     * that restarts the song from zero and resolves its audio again. A changed URI, cache
     * key, local file, source attempt or audio/video revision still recreates the child,
     * as recovery and the picture toggle rely on: an audio-only child has no video track,
     * so keeping it would leave the surface black. */
    override fun canUpdateMediaItem(mediaItem: MediaItem): Boolean {
        val config = mediaItem.localConfiguration ?: return false
        val attempt = { m: MediaItem -> m.mediaMetadata.extras?.getInt("source_attempt") ?: 0 }
        val master = { m: MediaItem -> m.mediaMetadata.extras?.getString("local_master") }
        val revision = { m: MediaItem -> m.mediaMetadata.extras?.getInt("video_rev") ?: 0 }
        return (config == item.localConfiguration || config == displayItem.localConfiguration) &&
            attempt(mediaItem) == attempt(item) && master(mediaItem) == master(item) &&
            revision(mediaItem) == revision(item)
    }

    override fun updateMediaItem(mediaItem: MediaItem) {
        // Keep the physical request; only what the session shows changes.
        if (mediaItem.localConfiguration == item.localConfiguration) item = mediaItem
        displayItem = mediaItem
    }

    override fun onChildSourceInfoRefreshed(id: Unit, mediaSource: MediaSource, timeline: Timeline) {
        refreshSourceInfo(object : ForwardingTimeline(timeline) {
            override fun getWindow(windowIndex: Int, window: Timeline.Window, defaultPositionProjectionUs: Long): Timeline.Window =
                super.getWindow(windowIndex, window, defaultPositionProjectionUs).apply { mediaItem = displayItem }
        })
    }
    override fun maybeThrowSourceInfoRefreshError() { failure?.let { throw it }; super.maybeThrowSourceInfoRefreshError() }
    override fun createPeriod(id: MediaSource.MediaPeriodId, allocator: Allocator, startPositionUs: Long): MediaPeriod =
        checkNotNull(child).createPeriod(id, allocator, startPositionUs)
    override fun releasePeriod(mediaPeriod: MediaPeriod) { checkNotNull(child).releasePeriod(mediaPeriod) }
    override fun releaseSourceInternal() {
        released = true; generation++; job?.cancel(); scope.cancel(); super.releaseSourceInternal(); child = null
    }
}
