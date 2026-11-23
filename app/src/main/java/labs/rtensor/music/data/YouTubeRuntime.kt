package labs.rtensor.music.data

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

data class PlaybackProblem(val videoId: String, val message: String, val code: String, val diagnostic: String)

/** Bundled, offline JS client. Remote pages never receive the Android bridge. */
class YouTubeRuntime private constructor(context: Context) {
    private val app = context.applicationContext
    private val accounts = ProviderAccountStore(app, "youtube_accounts")
    private val legacySession = AccountSession(app)
    private var loadedAccounts: StoredAccounts? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutableAccount = MutableStateFlow(initialAccountState())
    val account = mutableAccount.asStateFlow()
    private val sequence = AtomicLong()
    private val pending = ConcurrentHashMap<String, CompletableDeferred<JSONObject>>()
    private val transport = ProviderTransport()
    private val proof = ProofRuntime(app)
    private val accountChange = Mutex()
    private val mutableProblem = MutableStateFlow<PlaybackProblem?>(null)
    val problem = mutableProblem.asStateFlow()
    // Buffered, not conflated: metadata for several recordings can arrive back to back.
    private val mutableMetadata = MutableSharedFlow<YouTubeMetadata?>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val metadata = mutableMetadata.asSharedFlow()
    @Volatile private var activeSession: WebSession? = null
    private var sessionLoaded = false
    private var webView: WebView? = null
    private var ready = CompletableDeferred<Unit>()
    @Volatile private var generation = 0L
    @Volatile private var browserUserAgent = "RTensorLabs-Music/0.3"

    suspend fun call(method: String, args: JSONObject = JSONObject()): JSONObject {
        if (method == "resolve" && !args.optBoolean("background")) mutableProblem.value = null
        withContext(Dispatchers.Main.immediate) { ensureView() }
        try { withTimeout(15_000) { ready.await() } }
        catch (_: TimeoutCancellationException) { throw SourceException("ENGINE_START", "The YouTube engine could not start. Update Android System WebView and reopen Music.") }
        val id = sequence.incrementAndGet().toString()
        val result = CompletableDeferred<JSONObject>(); pending[id] = result
        try {
            withContext(Dispatchers.Main.immediate) { webView?.evaluateJavascript("musicCall(${JSONObject.quote(id)},${JSONObject.quote(method)},$args)", null) }
            val data = withTimeout(when (method) { "resolve" -> 150_000; "verify-session" -> 25_000; else -> 90_000 }) { result.await() }
            data.optJSONObject("error")?.let {
                val error = SourceException(it.optString("code"), it.optString("message"), it.optString("diagnostic"))
                if (method == "resolve" && !args.optBoolean("background")) mutableProblem.value = PlaybackProblem(args.optString("videoId"), error.message.orEmpty(), error.code, error.diagnostic)
                throw error
            }
            if (method == "resolve" && !args.optBoolean("background")) mutableProblem.value = null
            return data
        } catch (_: TimeoutCancellationException) {
            val error = SourceException("TIMEOUT", "YouTube took too long to respond. Check your connection and retry.")
            if (method == "resolve" && !args.optBoolean("background")) mutableProblem.value = PlaybackProblem(args.optString("videoId"), error.message.orEmpty(), error.code, "resolve: TIMEOUT")
            throw error
        }
        catch (cancelled: CancellationException) {
            if (method == "suggestions") withContext(NonCancellable + Dispatchers.Main.immediate) {
                webView?.evaluateJavascript("musicCancelSuggestions(${JSONObject.quote(id)})", null)
            }
            throw cancelled
        }
        finally { pending.remove(id) }
    }
    fun reportPlaybackHttpFailure(videoId: String, status: Int, paths: Collection<String> = emptyList()) {
        if (!videoId.matches(Regex("[A-Za-z0-9_-]{11}")) || status !in 100..599) return
        mutableProblem.value = PlaybackProblem(videoId,
            "YouTube rejected the audio request (HTTP $status). Tap Retry to request a fresh stream.",
            "MEDIA_HTTP_$status", "Media3 audio request: HTTP $status" + paths.filter { it in labs.rtensor.music.playback.PlaybackPaths.ALL }.takeIf { it.isNotEmpty() }?.joinToString(prefix = "; paths: ").orEmpty())
    }

    fun beginSignIn() { mutableAccount.value = mutableAccount.value.copy(connecting = true, error = null) }
    fun cancelSignIn() { mutableAccount.value = mutableAccount.value.copy(connecting = false) }
    /** The sign-in page closed without a connection: say so, with the page's reason when it had one. */
    fun signInEnded(problem: String?) {
        mutableAccount.value = mutableAccount.value.copy(connecting = false,
            error = labs.rtensor.music.auth.WebSignInProblem.endedMessage("YouTube", problem))
    }
    private fun stateFor(set: StoredAccounts, connected: Boolean = false, connecting: Boolean = false,
        name: String = "", error: String? = null, revision: Long = 0): AccountState {
        val active = set.selected()
        return AccountState(connected = connected, connecting = connecting,
            name = name.ifBlank { active?.name.orEmpty() }, error = error, revision = revision,
            accounts = set.summaries(), activeId = active?.id.orEmpty(), defaultId = set.defaultId)
    }
    private fun initialAccountState(): AccountState {
        val set = accountSet()
        return stateFor(set)
    }
    private fun accountSet(): StoredAccounts {
        loadedAccounts?.let { return it }
        val stored = accounts.read()
        val migrated = if (stored.accounts.isEmpty()) migrateLegacySession(stored) else stored
        // A fresh process starts on the default account. The last switch only lasts this run.
        val value = migrated.defaulted()?.let { account ->
            if (migrated.selectedId == account.id) migrated
            else migrated.copy(selectedId = account.id).also { accounts.write(it) }
        } ?: migrated
        loadedAccounts = value
        return value
    }
    /** One-time move of the single pre-multi-account session into the new account list. */
    private fun migrateLegacySession(current: StoredAccounts): StoredAccounts {
        val raw = legacySession.load() ?: return current
        val parsed = runCatching { WebSession.parse(JSONObject(raw)) }.getOrNull()
        legacySession.clear()
        if (parsed == null) return current
        val id = java.util.UUID.randomUUID().toString()
        val migrated = StoredAccounts(
            accounts = listOf(StoredAccount(id, "YouTube Music", "YouTube Music", parsed.json().toString())),
            selectedId = id, defaultId = id)
        accounts.write(migrated)
        return migrated
    }
    private fun publish(set: StoredAccounts, connected: Boolean, connecting: Boolean = false,
        name: String = "", error: String? = null) {
        loadedAccounts = set
        mutableAccount.value = stateFor(set, connected, connecting, name, error, generation + 1)
    }
    suspend fun acceptWebSession(candidate: WebSession) = accountChange.withLock {
        loadSession()
        val previous = activeSession
        val previousAccount = mutableAccount.value.copy(connecting = false)
        reset()
        try {
            activeSession = candidate; sessionLoaded = true
            mutableAccount.value = mutableAccount.value.copy(connecting = true, error = null)
            val profile = call("verify-session")
            val name = profile.getString("name").take(120)
            val (updated, account) = accounts.upsert(name, candidate.json().toString(), candidate.identity())
            publish(updated, connected = true, name = account.label.ifBlank { account.name })
        } catch (error: Exception) {
            withContext(NonCancellable) {
                reset(); activeSession = previous; sessionLoaded = true
                // Leaving the page while it checks is not a verification failure.
                mutableAccount.value = previousAccount.copy(error = if (error is CancellationException) previousAccount.error
                    else (error as? SourceException)?.message ?: "Could not verify your YouTube account. Retry sign-in.")
            }
            throw error
        }
    }
    /** True when a YouTube session is active or stored, so signing out has something to remove. */
    @Synchronized fun hasSession(): Boolean = if (sessionLoaded) activeSession != null else accountSet().selected() != null
    suspend fun switchAccount(id: String): Boolean = accountChange.withLock {
        val set = accountSet()
        val target = set.account(id) ?: return@withLock false
        val parsed = runCatching { WebSession.parse(JSONObject(target.session)) }.getOrNull()
            ?: run {
                val cleaned = accounts.remove(id); loadedAccounts = cleaned
                publish(cleaned, connected = mutableAccount.value.connected, name = mutableAccount.value.name,
                    error = "This saved YouTube sign-in is no longer valid. Add the account again.")
                return@withLock false
            }
        val previous = activeSession
        val previousAccount = mutableAccount.value
        reset()
        try {
            activeSession = parsed; sessionLoaded = true
            mutableAccount.value = stateFor(set, connecting = true)
            val profile = call("verify-session")
            val name = profile.getString("name").take(120)
            val setNow = accountSet()
            val persisted = setNow.copy(selectedId = id, accounts = setNow.accounts.map {
                if (it.id == id) it.copy(name = name, session = parsed.json().toString()) else it
            })
            accounts.write(persisted)
            publish(persisted, connected = true, name = persisted.account(id)?.label.orEmpty().ifBlank { name })
            true
        } catch (error: Exception) {
            withContext(NonCancellable) {
                reset(); activeSession = previous; sessionLoaded = true
                mutableAccount.value = previousAccount.copy(connecting = false, error = if (error is CancellationException) previousAccount.error
                    else (error as? SourceException)?.message ?: "Could not switch to this YouTube account. Retry.")
            }
            false
        }
    }
    suspend fun disconnect() = accountChange.withLock {
        val set = accountSet()
        val active = set.selected() ?: return@withLock
        removeAccountLocked(active.id)
    }
    suspend fun removeAccount(id: String) = accountChange.withLock { removeAccountLocked(id) }
    private suspend fun removeAccountLocked(id: String) {
        val set = accountSet()
        val wasActive = set.selected()?.id == id
        val updated = accounts.remove(id)
        loadedAccounts = updated
        if (!wasActive) { publish(updated, mutableAccount.value.connected, name = mutableAccount.value.name); return }
        reset(); activeSession = null; sessionLoaded = true
        val next = updated.selected()
        if (next == null) { publish(updated, connected = false); mutableProblem.value = null; return }
        val parsed = runCatching { WebSession.parse(JSONObject(next.session)) }.getOrNull()
        if (parsed == null) {
            val cleaned = accounts.remove(next.id); loadedAccounts = cleaned
            publish(cleaned, connected = false, error = "A saved YouTube sign-in is no longer valid. Add the account again.")
            return
        }
        activeSession = parsed
        try {
            mutableAccount.value = stateFor(updated, connecting = true)
            val profile = call("verify-session")
            publish(updated, connected = true, name = profile.getString("name").take(120))
        } catch (error: Exception) {
            activeSession = null
            publish(updated, connected = false, error = (error as? SourceException)?.message ?: "Could not switch to the next YouTube account.")
        }
    }
    fun renameAccount(id: String, label: String) {
        val updated = accounts.rename(id, label)
        publish(updated, mutableAccount.value.connected, connecting = mutableAccount.value.connecting,
            name = updated.account(id)?.label.orEmpty().ifBlank { mutableAccount.value.name })
    }
    fun setDefaultAccount(id: String) {
        val updated = accounts.setDefault(id)
        publish(updated, mutableAccount.value.connected, connecting = mutableAccount.value.connecting,
            name = mutableAccount.value.name)
    }
    @Synchronized private fun loadSession(): WebSession? {
        if (!sessionLoaded) {
            val selected = accountSet().selected()
            activeSession = selected?.let { runCatching { WebSession.parse(JSONObject(it.session)) }.getOrNull() }
            sessionLoaded = true
        }
        return activeSession
    }
    private suspend fun reset() = withContext(Dispatchers.Main.immediate) {
        generation++
        transport.cancelAll(); proof.reset()
        pending.values.forEach { it.completeExceptionally(SourceException("CANCELLED", "The account connection changed. Retry your request.")) }; pending.clear()
        webView?.removeJavascriptInterface("MusicNative"); webView?.destroy(); webView = null
        ready.completeExceptionally(SourceException("CANCELLED", "The account connection changed. Retry your request."))
        ready = CompletableDeferred()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureView() {
        if (webView != null) return
        try {
            webView = WebView(app).apply {
                settings.javaScriptEnabled = true; settings.domStorageEnabled = false
                browserUserAgent = settings.userAgentString
                settings.allowFileAccess = false; settings.allowContentAccess = false
                settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
                addJavascriptInterface(Bridge(generation), "MusicNative")
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?) = true
                    override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest): WebResourceResponse {
                        val name = when (request.url.toString()) { BASE + "index.html" -> "index.html"; BASE + "engine.js" -> "engine.js"; else -> null }
                        return if (name == null) WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(byteArrayOf()))
                        else WebResourceResponse(if (name.endsWith(".js")) "application/javascript" else "text/html", "UTF-8", app.assets.open("engine/$name"))
                    }
                    override fun onReceivedSslError(view: WebView?, handler: android.webkit.SslErrorHandler, error: android.net.http.SslError?) { handler.cancel() }
                    override fun onRenderProcessGone(view: WebView?, detail: android.webkit.RenderProcessGoneDetail?): Boolean {
                        generation++
                        transport.cancelAll(); proof.reset()
                        pending.values.forEach { it.completeExceptionally(SourceException("ENGINE_STOPPED", "The YouTube engine stopped. Reopen Music and retry.")) }
                        webView?.destroy(); webView = null; ready = CompletableDeferred()
                        return true
                    }
                }
                loadUrl(BASE + "index.html")
            }
        } catch (_: Exception) { throw SourceException("WEBVIEW_MISSING", "Install or update Android System WebView to connect to YouTube.") }
    }
    private inner class Bridge(private val epoch: Long) {
        @JavascriptInterface fun locale(): String = JSONObject().put("language", java.util.Locale.getDefault().language)
            .put("country", java.util.Locale.getDefault().country).put("userAgent", browserUserAgent).put("androidVersion", android.os.Build.VERSION.RELEASE).toString()
        @JavascriptInterface fun loadSession(): String = if (epoch == generation) this@YouTubeRuntime.loadSession()?.json()?.toString().orEmpty() else ""
        @JavascriptInterface fun result(id: String, json: String) {
            if (epoch != generation || json.length > MAX_RESPONSE) return
            runCatching { JSONObject(json) }.onSuccess { pending[id]?.complete(it) }
        }
        @JavascriptInterface fun event(type: String, json: String) {
            if (epoch != generation) return
            val data = runCatching { JSONObject(json) }.getOrNull() ?: return
            when (type) {
                "metadata" -> runCatching { YouTubeMetadata.parse(data) }.onSuccess { mutableMetadata.tryEmit(it) }
                "ready" -> ready.complete(Unit)
                "connected" -> {
                    val set = accountSet()
                    val name = data.optString("name").take(120)
                    // The event names the session that is active right now. During a switch or a new
                    // sign-in the selected account is still the previous one, so matching on identity
                    // keeps that account's channel name from being overwritten with the new one.
                    val identity = activeSession?.identity().orEmpty()
                    val target = set.accounts.firstOrNull {
                        identity.isNotBlank() && runCatching { WebSession.parse(JSONObject(it.session)).identity() }.getOrNull() == identity
                    }
                    if (target != null && name.isNotBlank() && target.name != name) {
                        val updated = set.copy(accounts = set.accounts.map { if (it.id == target.id) it.copy(name = name) else it })
                        loadedAccounts = updated
                        mutableAccount.value = stateFor(updated, connected = true,
                            name = updated.account(target.id)?.label.orEmpty().ifBlank { name }, revision = epoch + 1)
                    } else mutableAccount.value = stateFor(set, connected = true, name = name.ifBlank { mutableAccount.value.name }, revision = epoch + 1)
                }
                "signed-out" -> mutableAccount.value = stateFor(accountSet(), connected = false, name = mutableAccount.value.name)
                "auth-error" -> mutableAccount.value = stateFor(accountSet(), connected = false,
                    name = mutableAccount.value.name, error = data.optString("message", "Reconnect your YouTube account."))

            }
        }
        @JavascriptInterface fun cancelHttp(id: String) { if (epoch == generation) transport.cancel(id) }
        @JavascriptInterface fun http(id: String, url: String, options: String) {
            if (epoch != generation) return
            val credentials = this@YouTubeRuntime.loadSession()
            if (epoch != generation) return
            scope.launch(Dispatchers.IO) {
                if (epoch != generation) return@launch
                val response = transport.execute(id, url, options, browserUserAgent, credentials)
                withContext(Dispatchers.Main.immediate) { if (epoch == generation) webView?.evaluateJavascript("musicHttpResult(${JSONObject.quote(id)},$response)", null) }
            }
        }
        @JavascriptInterface fun proof(id: String, args: String) {
            if (epoch != generation || args.length > 1_048_576) return
            scope.launch {
                if (epoch != generation) return@launch
                val result = try { proof.mint(JSONObject(args)) }
                catch (_: Exception) { JSONObject().put("error", "YouTube runtime verification did not complete.") }
                if (epoch == generation) webView?.evaluateJavascript("musicProofResult(${JSONObject.quote(id)},$result)", null)
            }
        }
    }

    companion object {
        private const val BASE = "https://appassets.androidplatform.net/assets/engine/"
        private const val MAX_RESPONSE = 8 * 1024 * 1024
        @Volatile private var instance: YouTubeRuntime? = null
        fun get(context: Context) = instance ?: synchronized(this) { instance ?: YouTubeRuntime(context).also { instance = it } }
        fun isProviderUrl(value: String): Boolean = ProviderTransport.isYouTubeUrl(value)
    }
}
