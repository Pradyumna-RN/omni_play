package labs.rtensor.music.data

import android.content.Context
import org.json.JSONObject

class YouTubeSource(context: Context) {
    val runtime = YouTubeRuntime.get(context)
    /** True when YouTube replaced regular Home with its "watch history is paused" notice. */
    suspend fun historyStatus(): Boolean = runtime.call("historyStatus").optBoolean("historyPaused")

    suspend fun metadata(track: Track) {
        if (track.source == Source.YOUTUBE) runtime.call("metadata", JSONObject().put("videoId", track.id.removePrefix("yt:")))
    }
    /**
     * Record a song in the listener's YouTube history, so their own Home feed learns from what
     * they play here. Signed-out listeners are ignored by the engine.
     */
    suspend fun watchProgress(track: Track): Float? {
        if (track.source != Source.YOUTUBE) return null
        val id = track.id.removePrefix("yt:").takeIf { it.matches(Regex("[A-Za-z0-9_-]{11}")) } ?: return null
        val json = runtime.call("watchProgress", JSONObject().put("videoId", id))
        val percent = json.optDouble("percent", Double.NaN)
        if (percent.isNaN()) return null
        return percent.toFloat()
    }
    /**
     * Record a song in the listener's YouTube history, so their own Home feed learns from what
     * they play here. Signed-out listeners are ignored by the engine.
     */
    suspend fun reportPlay(track: Track): Boolean {
        val videoId = track.id.removePrefix("yt:").takeIf { track.source == Source.YOUTUBE && it.matches(Regex("[A-Za-z0-9_-]{11}")) } ?: return false
        return runtime.call("report-play", JSONObject().put("videoId", videoId).put("durationMs", track.durationMs)).optBoolean("reported")
    }
    suspend fun suggestions(query: String, videos: Boolean = false): List<SearchSuggestion> {
        val data = runtime.call("suggestions", JSONObject().put("query", query).put("videos", videos)).getJSONArray("suggestions")
        return (0 until data.length()).map { i -> data.getJSONObject(i).let { SearchSuggestion(it.getString("text"), it.optJSONObject("track")?.let(Track::fromJson)) } }
    }
    /** Regular YouTube search returns full videos: searches made as "videos" never count as music. */
    suspend fun search(query: String, videos: Boolean = false): List<Track> =
        tracks(runtime.call("search", JSONObject().put("query", query).put("videos", videos)), music = !videos)
    suspend fun collection(entry: FeedEntry): List<Track> = tracks(runtime.call("collection",
        JSONObject().put("id", entry.browseId.ifBlank { entry.id }).put("kind", entry.kind)))
    suspend fun home(more: Boolean = false, filter: String? = null): HomeFeed {
        return feed(runtime.call("home", JSONObject().put("more", more).put("filter", filter)))
    }
    /** Regular YouTube's personalised Home feed; audio of a tapped video plays, no video surface. */
    suspend fun homeVideos(more: Boolean = false, filter: String? = null, standalone: Boolean = false): HomeFeed {
        return feed(runtime.call("home-videos", JSONObject().put("more", more).put("filter", filter).put("standalone", standalone)))
    }
    /** YouTube Music's radio for a song: the same up-next mix its own player continues with. */
    suspend fun radio(track: Track, exclude: Collection<String> = emptyList(), videos: Boolean = false, musicContext: Boolean = false): List<Track> {
        if (track.source != Source.YOUTUBE) return emptyList()
        val videoId = track.id.removePrefix("yt:").takeIf { it.matches(Regex("[A-Za-z0-9_-]{11}")) } ?: return emptyList()
        val skip = exclude.toSet() + track.id
        return tracks(runtime.call("radio", JSONObject().put("videoId", videoId).put("videos", videos).put("musicContext", musicContext)), music = !videos)
            .filter { it.id !in skip }
    }
    suspend fun explore(): HomeFeed = feed(runtime.call("explore"))
    suspend fun browse(entry: FeedEntry, more: Boolean = false): HomeFeed = feed(runtime.call("browse", JSONObject().put("id", entry.browseId).put("params", entry.params).put("more", more)))
    /** The lyrics tab YouTube Music shows for a song; empty when it has none. */
    suspend fun lyrics(track: Track): Lyrics {
        val videoId = track.id.removePrefix("yt:").takeIf { track.source == Source.YOUTUBE && it.matches(Regex("[A-Za-z0-9_-]{11}")) } ?: return Lyrics("", "")
        val data = runtime.call("lyrics", JSONObject().put("videoId", videoId))
        return Lyrics(data.optString("lyrics"), data.optString("source"))
    }
    /** YouTube Music's "Related" page for a song: similar songs, artists and playlists. */
    suspend fun related(track: Track): List<FeedSection> {
        val videoId = track.id.removePrefix("yt:").takeIf { track.source == Source.YOUTUBE && it.matches(Regex("[A-Za-z0-9_-]{11}")) } ?: return emptyList()
        return feed(runtime.call("related", JSONObject().put("videoId", videoId))).sections
    }
    private fun feed(data: JSONObject): HomeFeed {
        val sections = data.getJSONArray("sections")
        return HomeFeed((0 until sections.length()).map { i ->
            val s = sections.getJSONObject(i); val items = s.getJSONArray("items")
            FeedSection(s.getString("title"), (0 until items.length()).map { FeedEntry.parse(items.getJSONObject(it)) })
        }, data.optBoolean("hasMore"), data.optBoolean("signedIn"), data.optBoolean("personalized"),
            data.optJSONArray("filters")?.let { filters -> (0 until filters.length()).map { filters.getString(it) } }.orEmpty(),
            data.optString("selectedFilter").takeUnless { it.isBlank() || it == "null" },
            data.optBoolean("historyPaused"))
    }

    suspend fun resolve(track: Track, forceProof: Boolean = false, background: Boolean = false, rejectedPaths: Collection<String> = emptyList(), requiredFormat: ResolvedAudio? = null): ResolvedAudio {
        if (track.source == Source.LOCAL) return ResolvedAudio(track.url, null, emptyMap())
        val canonical = YouTubeLink.normalize(track.url)?.takeIf { it.contains("/watch?v=") } ?: throw SourceException("LINK", "Choose a valid YouTube recording.")
        val format = requiredFormat?.let { JSONObject().put("formatId", it.formatId).put("mimeType", it.mimeType).put("contentLength", it.contentLength) }
        val json = runtime.call("resolve", JSONObject().put("videoId", canonical.substringAfter("?v=")).put("forceProof", forceProof).put("background", background).put("rejectedPaths", org.json.JSONArray(rejectedPaths)).put("requiredFormat", format))
        return stream(json)
    }

    /** The muxed video stream for the recording, resolved on the same ladder the audio path uses. */
    suspend fun resolveVideo(track: Track, forceProof: Boolean = false, background: Boolean = false, rejectedPaths: Collection<String> = emptyList(),
        requiredFormat: ResolvedAudio? = null, maxHeight: Int = 0): ResolvedAudio {
        if (track.source == Source.LOCAL) return resolve(track, forceProof, background, rejectedPaths, requiredFormat)
        val canonical = YouTubeLink.normalize(track.url)?.takeIf { it.contains("/watch?v=") }
            ?: throw SourceException("LINK", "Choose a valid YouTube recording.")
        val format = requiredFormat?.let { JSONObject().put("formatId", it.formatId).put("mimeType", it.mimeType).put("contentLength", it.contentLength) }
        val json = runtime.call("resolveVideo", JSONObject().put("videoId", canonical.substringAfter("?v=")).put("forceProof", forceProof).put("background", background).put("rejectedPaths", org.json.JSONArray(rejectedPaths)).put("requiredFormat", format).put("maxHeight", maxHeight))
        return stream(json)
    }

    /** One HD picture: a video-only adaptive stream and the audio-only stream it is merged with. */
    data class VideoPair(val video: ResolvedAudio, val audio: ResolvedAudio, val playbackPath: String)

    suspend fun resolveVideoPair(track: Track, forceProof: Boolean = false, rejectedPaths: Collection<String> = emptyList(),
        maxHeight: Int = 0): VideoPair {
        val canonical = YouTubeLink.normalize(track.url)?.takeIf { it.contains("/watch?v=") }
            ?: throw SourceException("LINK", "Choose a valid YouTube recording.")
        val json = runtime.call("resolvePair", JSONObject().put("videoId", canonical.substringAfter("?v=")).put("forceProof", forceProof)
            .put("rejectedPaths", org.json.JSONArray(rejectedPaths)).put("maxHeight", maxHeight))
        return VideoPair(stream(json.getJSONObject("video")), stream(json.getJSONObject("audio")), json.optString("playbackPath"))
    }

    private fun stream(json: JSONObject): ResolvedAudio {
        val headers = json.optJSONObject("headers") ?: JSONObject()
        return ResolvedAudio(
            json.getString("url"),
            json.optString("mimeType").takeIf { it.isNotBlank() && it != "null" },
            headers.keys().asSequence().associateWith { headers.getString(it) },
            json.optLong("contentLength", 0),
            json.optString("playbackPath"),
            json.optInt("formatId"),
        )
    }

    suspend fun confirmPlayback(videoId: String, path: String) {
        runtime.call("confirm-playback", JSONObject().put("videoId", videoId).put("playbackPath", path))
    }

    /** Maps engine tracks; regular-YouTube results are tagged so Smart Downloads leaves them out. */
    private fun tracks(data: JSONObject, music: Boolean = true): List<Track> {
        val items = data.getJSONArray("tracks")
        return (0 until items.length()).map { i ->
            Track.fromJson(items.getJSONObject(i)).copy(isMusic = music)
        }
    }

}

class SourceException(val code: String, message: String, val diagnostic: String = "") : Exception(message)

/** A song's lyrics as YouTube Music shows them, with the credit line it gives. */
data class Lyrics(val text: String, val source: String) {
    val available: Boolean get() = text.isNotBlank()
}
