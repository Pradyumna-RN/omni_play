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
import labs.rtensor.music.data.YouTubeSource
import labs.rtensor.music.data.Track
import org.json.JSONObject

/**
 * YouTube item that prefers the adaptive DASH manifest resolved from the engine over the plain
 * audio URL. On any failure the item falls back to the ordinary audio route so playback always
 * works; the video surface simply does not show up.
 */
@UnstableApi
internal class VideoMediaSource(private var item: MediaItem, private val track: Track,
    private val fallback: MediaSource.Factory, private val remote: MediaSource.Factory,
    private val resolve: suspend (Track) -> YouTubeSource.VideoStream) : CompositeMediaSource<Unit>() {
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var child: MediaSource? = null
    private var job: Job? = null
    private var released = false
    private var generation = 0
    private var failure: java.io.IOException? = null

    override fun getMediaItem(): MediaItem = item

    override fun prepareSourceInternal(mediaTransferListener: TransferListener?) {
        if (released) scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        released = false; failure = null
        val activeGeneration = ++generation
        super.prepareSourceInternal(mediaTransferListener)
        val handler = Handler(checkNotNull(Looper.myLooper()))
        job = scope.launch {
            try {
                val video = resolve(track)
                handler.post {
                    if (released || generation != activeGeneration) return@post
                    try {
                        val dash = android.util.Base64.encodeToString(video.manifest.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
                        val ready = item.buildUpon().setUri("data:application/dash+xml;base64,$dash")
                            .setMimeType("application/dash+xml").setCustomCacheKey(null).build()
                        child = remote.createMediaSource(ready)
                        prepareChildSource(Unit, child!!)
                    } catch (e: Exception) { failure = java.io.IOException("The video playback could not be prepared.", e) }
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (error: Exception) {
                handler.post {
                    if (released || generation != activeGeneration) return@post
                    // Fall back to the plain audio source: the rest of playback works over the real audio URL.
                    val ready = item.buildUpon().setUri(track.url).build()
                    runCatching { fallback.createMediaSource(ready) }.onSuccess { fallbackSource ->
                        child = fallbackSource
                        prepareChildSource(Unit, fallbackSource)
                    }.onFailure { failure = java.io.IOException("This recording plays neither video nor audio.", it) }
                }
            }
        }
    }

    override fun canUpdateMediaItem(mediaItem: MediaItem): Boolean {
        val attempt = { m: MediaItem -> m.mediaMetadata.extras?.getInt("source_attempt") ?: 0 }
        return attempt(mediaItem) == attempt(item) && (mediaItem.localConfiguration?.uri == item.localConfiguration?.uri || mediaItem.localConfiguration == item.localConfiguration)
    }

    override fun updateMediaItem(mediaItem: MediaItem) { item = mediaItem }

    override fun onChildSourceInfoRefreshed(id: Unit, mediaSource: MediaSource, timeline: Timeline) {
        refreshSourceInfo(object : ForwardingTimeline(timeline) {
            override fun getWindow(windowIndex: Int, window: Timeline.Window,
                defaultPositionProjectionUs: Long): Timeline.Window =
                super.getWindow(windowIndex, window, defaultPositionProjectionUs).apply { mediaItem = item }
        })
    }

    override fun maybeThrowSourceInfoRefreshError() { failure?.let { throw it }; super.maybeThrowSourceInfoRefreshError() }
    override fun createPeriod(id: MediaSource.MediaPeriodId, allocator: Allocator, startPositionUs: Long): MediaPeriod =
        checkNotNull(child).createPeriod(id, allocator, startPositionUs)
    override fun releasePeriod(mediaPeriod: MediaPeriod) { checkNotNull(child).releasePeriod(mediaPeriod) }
    override fun releaseSourceInternal() {
        released = true; generation++; job?.cancel(); scope.cancel()
        super.releaseSourceInternal(); child = null
    }
}
