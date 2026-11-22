package labs.rtensor.music.data

import org.json.JSONObject
import java.net.URI
import java.security.MessageDigest

data class WebSession(val cookie: String, val visitorData: String, val authUser: Int = 0,
    val dataSyncId: String = "", val clientVersion: String = "", val userAgent: String = "", val delegatedSessionId: String = "",
    val playerScript: String = "", val musicContentBoundGvs: Boolean? = null) {
    fun json() = JSONObject().put("kind", "youtube-web").put("cookie", cookie).put("visitorData", visitorData)
        .put("authUser", authUser).put("dataSyncId", dataSyncId).put("clientVersion", clientVersion).put("userAgent", userAgent).put("delegatedSessionId", delegatedSessionId)
        .put("playerScript", playerScript).put("musicContentBoundGvs", musicContentBoundGvs ?: JSONObject.NULL)

    /**
     * A stable, non-secret identifier for the signed-in channel. The channel's own data-sync id
     * separates the channels under one Google login; a plain session falls back to a hash of its
     * SAPISID, which is unique per Google account. Never used for requests.
     */
    fun identity(): String {
        val source = dataSyncId.ifBlank {
            cookie.split(';').map { it.trim() }
                .firstOrNull { it.startsWith("SAPISID=") || it.startsWith("__Secure-1PAPISID=") || it.startsWith("__Secure-3PAPISID=") }
                ?.substringAfter('=').orEmpty()
        }
        if (source.isBlank()) return ""
        return MessageDigest.getInstance("SHA-256").digest(source.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }
    companion object {
        fun parse(o: JSONObject): WebSession {
            require(o.optString("kind") == "youtube-web") { "Sign in again with YouTube." }
            val cookie = o.getString("cookie")
            require(cookie.length <= 24000 && !cookie.contains('\r') && !cookie.contains('\n'))
            require(cookie.split(';').any { it.trim().startsWith("SAPISID=") && it.substringAfter('=').isNotBlank() }) { "Finish signing in to YouTube first." }
            val visitor = o.getString("visitorData")
            require(visitor.isNotBlank() && visitor.length <= 4096)
            val index = o.optInt("authUser", 0)
            require(index in 0..99)
            val delegated = o.optString("delegatedSessionId")
            require(delegated.isEmpty() || delegated.matches(Regex("[0-9]{1,64}")))
            val script = o.optString("playerScript")
            require(script.length <= 4096)
            if (script.isNotEmpty()) {
                val u = URI("https://www.youtube.com").resolve(script)
                require(u.scheme == "https" && u.host == "www.youtube.com" && u.userInfo == null && u.port in listOf(-1, 443) && u.path.startsWith("/s/player/"))
            }
            val bound = if (o.isNull("musicContentBoundGvs")) null else o.get("musicContentBoundGvs").also { require(it is Boolean) } as Boolean
            return WebSession(cookie, visitor, index, o.optString("dataSyncId").take(256), o.optString("clientVersion").take(80), o.optString("userAgent").take(1024), delegated, script, bound)
        }
        fun canConfirm(url: String) = runCatching {
            val u = URI(url); u.scheme == "https" && u.host == "music.youtube.com" && u.userInfo == null && u.port in listOf(-1, 443)
        }.getOrDefault(false)
        /**
         * Google hands a fresh sign-in to the regional accounts domain to set its cookies
         * (for example accounts.google.co.in/accounts/SetSID) before returning to YouTube.
         * Blocking that hop left the view stuck on the 2-Step Verification page.
         */
        private val regionalGoogle = Regex("""(accounts|www)\.google\.(com|[a-z]{2}|co\.[a-z]{2}|com\.[a-z]{2})""")
        fun isSignInNavigation(url: String) = runCatching {
            val u = URI(url)
            val host = u.host?.lowercase() ?: return@runCatching false
            u.scheme == "https" && u.userInfo == null && u.port in listOf(-1, 443) && (host in setOf(
                "accounts.google.com", "accounts.youtube.com", "music.youtube.com", "www.youtube.com", "youtube.com", "m.youtube.com",
                "consent.youtube.com", "consent.google.com", "myaccount.google.com", "gds.google.com") ||
                (regionalGoogle.matches(host) && (host.startsWith("accounts.") || u.path.orEmpty().startsWith("/accounts/"))))
        }.getOrDefault(false)
    }
}
