package labs.rtensor.music.data

import android.content.Context

/**
 * The profile that owns on-device listening history. Each saved YouTube account gets its own
 * history, last-play and car Home; signing out uses an empty scope so it never inherits the
 * account that was active before.
 *
 * The scope is the saved account id (a UUID), which is stable for as long as that sign-in is kept.
 */
object AccountScope {
    /** The active YouTube account's id, or "" when nobody is signed in. */
    fun current(context: Context): String = runCatching {
        ProviderAccountStore(context.applicationContext, "youtube_accounts").read().selected()?.id.orEmpty()
    }.getOrDefault("")

    /** Safe for a SharedPreferences key suffix and a file name. */
    fun key(scope: String): String = scope.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.take(80)
}
