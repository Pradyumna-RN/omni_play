package labs.rtensor.music.spotify

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import labs.rtensor.music.data.*
import org.json.JSONArray
import org.json.JSONObject
import java.util.TimeZone

internal class SpotifyRecommendations(context: Context,
    private val api: SpotifyCatalogueAccess = SpotifyCatalogueClient(context), private val now: () -> Long = System::currentTimeMillis) {
    private val prefs = context.getSharedPreferences("spotify_profile", Context.MODE_PRIVATE)
    private val accountStore = ProviderAccountStore(context, "spotify_accounts")
    private var initial = accountStore.read()
    private val mutable = MutableStateFlow(run {
        // A fresh process starts on the default account, not the one last switched to.
        val start = initial.defaulted()?.let { account ->
            if (initial.selectedId == account.id) initial
            else initial.copy(selectedId = account.id).also { accountStore.write(it) }
        } ?: initial
        initial = start
        AccountState(
            connected = prefs.getBoolean("connected", false) && start.selected() != null,
            name = start.defaulted()?.label?.ifBlank { start.defaulted()?.name.orEmpty() }.orEmpty()
                .ifBlank { prefs.getString("name", "").orEmpty() },
            accounts = start.summaries(), activeId = start.defaulted()?.id.orEmpty(), defaultId = start.defaultId)
    })
    val state = mutable.asStateFlow()
    private data class Cached(val at: Long, val data: JSONObject)
    private val cache = LinkedHashMap<String, Cached>()
    private val locks = Array(12) { Mutex() }
    @Volatile private var revision = 0L
    private var authGeneration = 0L
    @Volatile private var appliedId = ""
    private var migrated = false
    fun connecting() { authGeneration++; mutable.update { it.copy(connecting = true, error = null) } }
    /** Sign-in ended without a connection: say so, with the sign-in page's reason when it had one. */
    fun cancel(problem: String? = null) {
        authGeneration++
        mutable.update { it.copy(connecting = false, error = cancelledMessage(problem)) }
    }
    private fun publish(set: StoredAccounts, connected: Boolean, connecting: Boolean = false,
        name: String = "", error: String? = null) {
        val active = set.selected()
        mutable.value = AccountState(connected = connected, connecting = connecting,
            name = name.ifBlank { active?.label?.ifBlank { active.name }.orEmpty() }, error = error, revision = revision,
            accounts = set.summaries(), activeId = active?.id.orEmpty(), defaultId = set.defaultId)
    }
    private suspend fun freshCookie(): String = runCatching { api.request("session").optString("cookie") }.getOrDefault("")
    private suspend fun migrateLegacyAccount(set: StoredAccounts): StoredAccounts {
        if (migrated || set.accounts.isNotEmpty() || !prefs.getBoolean("connected", false)) return set
        migrated = true
        val cookie = freshCookie()
        if (!cookie.contains("sp_dc=")) return set
        val name = runCatching { api.request("profile").getString("name").take(120) }.getOrNull() ?: return set
        val (updated, account) = accountStore.upsert(name, cookie)
        appliedId = account.id
        return updated
    }
    /** Applies the default account after a process restart or a cancelled add-account attempt. */
    suspend fun restoreSelected() {
        val set = accountStore.read()
        val target = set.defaulted() ?: set.selected()
        if (target != null) runCatching { api.request("switch", JSONObject().put("cookie", target.session)) }
    }
    private suspend fun ensureSelected() {
        var set = accountStore.read()
        if (set.accounts.isEmpty()) set = migrateLegacyAccount(set)
        val target = set.defaulted() ?: set.selected() ?: return
        if (appliedId == target.id) return
        if (!target.session.contains("sp_dc=")) return
        val switched = runCatching { api.request("switch", JSONObject().put("cookie", target.session)) }.isSuccess
        appliedId = target.id
        publish(set, connected = switched)
    }
    suspend fun verify(cookieOverride: String? = null): Boolean {
        val ticket = ++authGeneration
        mutable.update { it.copy(connecting = true, error = null) }
        return try {
            val name = api.request("profile").getString("name").take(120)
            require(name.isNotBlank())
            if (ticket != authGeneration) return false
            val cookie = cookieOverride?.takeIf { it.contains("sp_dc=") } ?: freshCookie()
            require(cookie.contains("sp_dc=")) { "Spotify did not share a session. Reconnect and try again." }
            val (updated, account) = accountStore.upsert(name, cookie)
            appliedId = account.id
            synchronized(cache) { cache.clear(); revision++ }
            prefs.edit().putBoolean("connected", true).putString("name", name).apply()
            publish(updated, connected = true)
            true
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (ticket != authGeneration) return false
            prefs.edit().putBoolean("connected", false).apply()
            mutable.update { it.copy(connected = false, connecting = false, error = (e as? SpotifyCatalogueException)?.message ?: "Spotify sign-in could not be verified. Reconnect and try again.") }; false
        }
    }
    suspend fun switchAccount(id: String): Boolean {
        authGeneration++
        val set = accountStore.read()
        val target = set.account(id) ?: return false
        mutable.update { it.copy(connecting = true, error = null) }
        return try {
            api.request("switch", JSONObject().put("cookie", target.session))
            val name = api.request("profile").getString("name").take(120)
            val selectedSet = accountStore.setSelected(id).copy(
                accounts = accountStore.read().accounts.map { if (it.id == id) it.copy(name = name) else it })
            accountStore.write(selectedSet)
            appliedId = id
            synchronized(cache) { cache.clear(); revision++ }
            prefs.edit().putBoolean("connected", true).putString("name", name).apply()
            publish(selectedSet, connected = true)
            true
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            mutable.update { it.copy(connecting = false, error = (e as? SpotifyCatalogueException)?.message ?: "Spotify could not switch to that account. Retry.") }
            false
        }
    }
    suspend fun renameAccount(id: String, label: String) {
        val updated = accountStore.rename(id, label)
        publish(updated, mutable.value.connected, connecting = mutable.value.connecting, name = mutable.value.name, error = mutable.value.error)
    }
    suspend fun setDefaultAccount(id: String) {
        val updated = accountStore.setDefault(id)
        publish(updated, mutable.value.connected, connecting = mutable.value.connecting, name = mutable.value.name, error = mutable.value.error)
    }
    suspend fun removeAccount(id: String) {
        authGeneration++
        val set = accountStore.read()
        val wasActive = set.selected()?.id == id
        val updated = accountStore.remove(id)
        synchronized(cache) { cache.clear(); revision++ }
        if (!wasActive) { publish(updated, mutable.value.connected, name = mutable.value.name); return }
        val next = updated.selected()
        if (next == null) {
            prefs.edit().clear().apply()
            runCatching { api.request("disconnect") }
            appliedId = ""
            publish(updated, connected = false)
            return
        }
        publish(updated, connected = false, connecting = true)
        if (!switchAccount(next.id)) publish(updated, connected = false, error = mutable.value.error
            ?: "Spotify could not switch to that account. Retry.")
    }
    suspend fun disconnect() {
        val active = accountStore.read().selected()
        if (active != null) { removeAccount(active.id); return }
        authGeneration++
        synchronized(cache) { cache.clear(); revision++ }
        prefs.edit().clear().apply()
        mutable.value = AccountState(revision = revision)
        try { api.request("disconnect") }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { mutable.update { it.copy(error = SIGN_OUT_UNFINISHED) } }
        finally { api.close() }
    }
    private suspend fun fetch(operation: String, args: JSONObject = JSONObject()): JSONObject {
        ensureSelected()
        if (!mutable.value.connected) throw SpotifyCatalogueException("AUTH_REQUIRED")
        val epoch = revision
        val key = "$epoch:$operation:$args"
        return locks[(key.hashCode() and Int.MAX_VALUE) % locks.size].withLock {
            synchronized(cache) { cache[key]?.takeIf { now() - it.at in 0..CACHE_MS }?.data }?.let { return@withLock it }
            val result = try { api.request(operation, args) }
            catch (e: SpotifyCatalogueException) {
                if (e.code == "AUTH_REQUIRED" && epoch == revision) {
                    prefs.edit().putBoolean("connected", false).apply()
                    mutable.update { it.copy(connected = false, error = e.message) }
                    synchronized(cache) { cache.clear() }
                }
                throw e
            }
            ensureActiveEpoch(epoch)
            synchronized(cache) {
                cache[key] = Cached(now(), result)
                while (cache.size > 32) cache.remove(cache.keys.first())
            }
            result
        }
    }
    private fun ensureActiveEpoch(epoch: Long) { if (epoch != revision) throw CancellationException("Spotify account changed") }
    suspend fun home(): HomeFeed {
        val sections = fetch("home", JSONObject().put("timeZone", TimeZone.getDefault().id)).getJSONArray("sections")
        val picks = sections(sections)
        // The account's own liked songs, playlists and albums lead; they are optional, so Home still loads without them.
        val own = try { sections(fetch("library").getJSONArray("sections")) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { emptyList() }
        return HomeFeed(own + picks, false, signedIn = true, personalized = true)
    }
    private fun sections(array: JSONArray) = (0 until array.length()).mapNotNull { i ->
        val section = array.getJSONObject(i)
        val entries = items(section.getJSONArray("items")).map { it.entry() }
        entries.takeIf { it.isNotEmpty() }?.let { FeedSection(section.optString("title", "Spotify picks"), it) }
    }
    suspend fun collection(entry: FeedEntry, offset: Int = 0): JSONObject =
        fetch("collection", JSONObject().put("uri", SpotifyItem.from(entry).uri).put("offset", offset))
    fun tracks(page: JSONObject): List<Track> = items(page.getJSONArray("items")).filter { it.kind == "track" }.map { it.track() }
    suspend fun radio(seed: Track, exclude: Collection<String>): List<Track> {
        if (seed.source == Source.LOCAL) return emptyList()
        val id = seed.spotifyId.takeIf(SpotifyItem.ID::matches) ?: run {
            val results = items(fetch("search", JSONObject().put("query", "${seed.title} ${seed.artist}".take(400))).getJSONArray("items"))
            results.firstOrNull { SpotifyRecordingMatch.matches(it, seed) }?.id ?: throw SpotifyCatalogueException("NO_RADIO")
        }
        val ignored = exclude.toSet()
        return items(fetch("radio", JSONObject().put("id", id)).getJSONArray("items"))
            .filter { it.kind == "track" && it.id != id }.map { it.track() }.filter { it.id !in ignored }
    }
    suspend fun importPlaylists(offset: Int = 0): JSONObject = fetch("playlists", JSONObject().put("offset", offset))
    suspend fun importPage(uri: String, offset: Int = 0): JSONObject = fetch("collection", JSONObject().put("uri", uri).put("offset", offset).put("preserveOccurrences", true))
    internal fun importTracks(page: JSONObject): List<Track> {
        val data = page.getJSONArray("items")
        return (0 until data.length()).mapNotNull { runCatching { SpotifyItem.parse(data.getJSONObject(it)) }.getOrNull()?.takeIf { it.kind == "track" }?.track() }
    }
    fun close() { api.close() }
    companion object {
        private const val CACHE_MS = 10 * 60 * 1000L
        internal const val SIGN_OUT_UNFINISHED = "Music couldn't remove Spotify's saved sign-in from this phone. Connect Spotify, then disconnect it again."
        internal fun cancelledMessage(problem: String?): String {
            val reason = problem?.trim()?.take(240)?.trimEnd('.')?.takeIf { it.isNotBlank() }
            return if (reason == null) "Spotify sign-in was cancelled before it finished. Tap Spotify to try again."
                else "Spotify sign-in didn't finish: $reason. Tap Spotify to try again."
        }
        private fun items(array: JSONArray) = (0 until array.length()).take(80).mapNotNull { i ->
            runCatching { SpotifyItem.parse(array.getJSONObject(i)) }.getOrNull()
        }.distinctBy { it.uri }
    }
}
