package labs.rtensor.music.data

import android.content.Context
import org.json.JSONArray

class LibraryStore(context: Context) {
    private val prefs = context.getSharedPreferences("music_library", Context.MODE_PRIVATE)

    /**
     * Saved account whose listening history and last play this instance reads and writes. An
     * empty scope is the signed-out profile. Saved songs and settings stay shared on purpose.
     */
    var accountScope: String = ""

    init {
        // Retired modes must not return after an upgrade or a later playback restart.
        if (prefs.contains("spatial_audio") || prefs.contains("joc_objects"))
            prefs.edit().remove("spatial_audio").remove("joc_objects").apply()
    }

    private fun storedKey(key: String): String {
        val scope = AccountScope.key(accountScope)
        return if (scope.isBlank() || key !in ACCOUNT_SCOPED) key else "$key@$scope"
    }

    fun tracks(key: String): List<Track> = runCatching {
        val array = JSONArray(prefs.getString(storedKey(key), "[]"))
        (0 until array.length()).mapNotNull { i -> runCatching { Track.fromJson(array.getJSONObject(i)) }.getOrNull() }
    }.getOrDefault(emptyList()).filterNot(::isRemoved).distinctBy { it.libraryKey() }

    fun writeTracks(key: String, tracks: List<Track>) {
        val array = JSONArray()
        val unique = tracks.filterNot(::isRemoved).distinctBy { it.libraryKey() }
        (if (key == "saved") unique else unique.take(100)).forEach { array.put(it.json()) }
        prefs.edit().putString(storedKey(key), array.toString()).apply()
    }

    /**
     * Older builds kept one listening history for the whole device. Move that history into the
     * profile that is signed in when account scoping first applies, so it is never shown to a
     * second account. Legacy keys are left alone when the profile already has its own history.
     */
    fun migrateHistory(scope: String) {
        val safe = AccountScope.key(scope)
        if (safe.isBlank() || safe != AccountScope.key(accountScope)) return
        // Run once for the whole install: a later signed-out or second profile must never adopt
        // whatever the unscoped keys happen to hold by then.
        if (prefs.getBoolean(HISTORY_MIGRATED, false)) return
        val editor = prefs.edit()
        for (name in listOf("history", "last_queue", "last_track")) {
            val target = "$name@$safe"
            if (prefs.contains(target)) continue
            val value = prefs.getString(name, null) ?: continue
            editor.putString(target, value).remove(name)
        }
        val position = "last_position_ms@$safe"
        if (!prefs.contains(position) && prefs.contains("last_position_ms")) {
            editor.putLong(position, prefs.getLong("last_position_ms", 0L)).remove("last_position_ms")
        }
        editor.putBoolean(HISTORY_MIGRATED, true).commit()
    }

    /** Unregister the import, never delete the user's original document. Keep a
     * tombstone so an old media session cannot restore it after an app restart. */
    fun removeLocal(track: Track) {
        require(track.source == Source.LOCAL)
        prefs.edit().putStringSet("removed_local_uris", removedLocalUris + track.url)
            .putLong("local_removal_revision", localRemovalRevision + 1).apply()
    }
    fun restoreLocal(track: Track, importRevision: Long = localRemovalRevision): Boolean {
        if (importRevision != localRemovalRevision && isRemoved(track)) return false
        prefs.edit().putStringSet("removed_local_uris", removedLocalUris - track.url).apply()
        return true
    }
    val localRemovalRevision: Long get() = prefs.getLong("local_removal_revision", 0)
    val removedLocalUris: Set<String> get() = prefs.getStringSet("removed_local_uris", emptySet()).orEmpty().toSet()
    fun isRemoved(track: Track) = track.source == Source.LOCAL && track.url in removedLocalUris
    /** Older builds left unhearted imports in Home/history. Their registration
     * lived in Saved, so migrate those orphan references to explicit removals. */
    fun reconcileImports(otherReferences: List<Track>) {
        val registered = tracks("saved").filter { it.source == Source.LOCAL }.map { it.libraryKey() }.toSet()
        val orphans = (tracks("history") + otherReferences).filter { it.source == Source.LOCAL && it.libraryKey() !in registered }
        if (orphans.isNotEmpty()) prefs.edit().putStringSet("removed_local_uris", removedLocalUris + orphans.map { it.url }).apply()
    }

    var theme: String
        get() = prefs.getString("theme", "system") ?: "system"
        set(value) { prefs.edit().putString("theme", value).apply() }
    var accent: AccentChoice
        get() = AccentChoice.parse(prefs.getString("accent", null))
        set(value) { prefs.edit().putString("accent", value.wire).apply() }
    /** Hum is the only look, so the stored value is ignored. */
    var look: LookChoice
        get() = LookChoice.parse(prefs.getString("look", null))
        set(value) { prefs.edit().putString("look", value.wire).apply() }
    var reducedMotion: Boolean
        get() = prefs.getBoolean("reduced_motion", false)
        set(value) { prefs.edit().putBoolean("reduced_motion", value).apply() }
    /** Keep playing YouTube Music radio after the queue ends. */
    var autoplay: Boolean
        get() = prefs.getBoolean("autoplay", true)
        set(value) { prefs.edit().putBoolean("autoplay", value).apply() }
    /** Record listening history on this device. */
    var trackHistory: Boolean
        get() = prefs.getBoolean("track_history", true)
        set(value) { prefs.edit().putBoolean("track_history", value).apply() }
    var processedAudio: Boolean
        get() = prefs.getBoolean("processed_audio", true)
        set(value) { prefs.edit().putBoolean("processed_audio", value).apply() }
    var developerOptions: Boolean
        get() = prefs.getBoolean("developer_options", false)
        set(value) { prefs.edit().putBoolean("developer_options", value).apply() }
    var recommendationEngine: labs.rtensor.music.recommendations.RecommendationEngine
        get() = labs.rtensor.music.recommendations.RecommendationEngine.parse(prefs.getString("recommendation_engine", null))
        set(value) { prefs.edit().putString("recommendation_engine", value.wire).apply() }
    /** Download favourites and recommendations for offline listening, keeping up to max songs on the device. */
    var smartDownloads: Boolean
        get() = prefs.getBoolean("smart_downloads", false)
        set(value) { prefs.edit().putBoolean("smart_downloads", value).apply() }
    /** Most songs Smart Downloads keeps on the device. */
    var smartDownloadsMax: Int
        get() = prefs.getInt("smart_downloads_max", 20)
        set(value) { prefs.edit().putInt("smart_downloads_max", value.coerceIn(1, 200)).apply() }
    /** Prefer video over audio for YouTube-source playback. */
    var videoPlayback: Boolean
        get() = prefs.getBoolean("video_playback", true)
        set(value) { prefs.edit().putBoolean("video_playback", value).apply() }
    /** Picture height ceiling for video playback; 0 asks YouTube for the best available. */
    var videoQuality: Int
        get() = prefs.getInt("video_quality", 0)
        set(value) { prefs.edit().putInt("video_quality", value.coerceAtLeast(0)).apply() }
    /** What was playing when the app last closed, so reopening returns you to that recording. */
    var lastQueue: String
        get() = prefs.getString(storedKey("last_queue"), "") ?: ""
        set(value) { prefs.edit().putString(storedKey("last_queue"), value).apply() }
    var lastTrack: String
        get() = prefs.getString(storedKey("last_track"), "") ?: ""
        set(value) { prefs.edit().putString(storedKey("last_track"), value).apply() }
    var lastPositionMs: Long
        get() = prefs.getLong(storedKey("last_position_ms"), 0L)
        set(value) { prefs.edit().putLong(storedKey("last_position_ms"), value.coerceAtLeast(0)).apply() }

    companion object {
        /** The phone's latest Home recommendations, so the car can show them without the UI. */
        const val HOME_RECOMMENDATIONS = "home_recommendations"
        /** Set once the device-wide history has been handed to the first signed-in account. */
        const val HISTORY_MIGRATED = "history_account_scoped"
        /** Keys whose value belongs to one signed-in profile, not to the device. */
        private val ACCOUNT_SCOPED = setOf("history", "last_queue", "last_track", "last_position_ms", HOME_RECOMMENDATIONS)
    }
}
