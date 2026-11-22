package labs.rtensor.music.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** One saved sign-in shown in Settings: [label] is the person's own name for it. */
data class ProviderAccountSummary(val id: String, val label: String, val name: String, val default: Boolean)

data class StoredAccount(val id: String, val label: String, val name: String, val session: String, val identity: String = "") {
    fun summary(defaultId: String) = ProviderAccountSummary(id, label.ifBlank { name }.ifBlank { "Account" }, name, id == defaultId)
}

data class StoredAccounts(val accounts: List<StoredAccount> = emptyList(), val selectedId: String = "", val defaultId: String = "") {
    fun selected(): StoredAccount? = accounts.firstOrNull { it.id == selectedId }
        ?: accounts.firstOrNull { it.id == defaultId }
        ?: accounts.firstOrNull()
    fun defaulted(): StoredAccount? = accounts.firstOrNull { it.id == defaultId } ?: accounts.firstOrNull()
    fun summaries(): List<ProviderAccountSummary> = accounts.map { it.summary(defaultId) }
    fun account(id: String): StoredAccount? = accounts.firstOrNull { it.id == id }
}

/**
 * Several independent provider sign-ins, sealed together in Keystore-encrypted storage. The session
 * string stays opaque here: YouTube stores a WebSession JSON, Spotify an sp_dc/sp_key cookie.
 */
class ProviderAccountStore(context: Context, prefsName: String, private val vault: AccountSession = AccountSession(context, prefsName)) {
    @Synchronized fun read(): StoredAccounts {
        val raw = vault.load() ?: return StoredAccounts()
        return runCatching {
            val root = JSONObject(raw)
            val array = root.optJSONArray("accounts") ?: JSONArray()
            val accounts = (0 until array.length()).mapNotNull { index ->
                val item = array.optJSONObject(index) ?: return@mapNotNull null
                val id = item.optString("id")
                val session = item.optString("session")
                if (id.isBlank() || session.isBlank()) return@mapNotNull null
                StoredAccount(id, item.optString("label").take(80), item.optString("name").take(120), session, item.optString("identity").take(128))
            }
            StoredAccounts(accounts, root.optString("selected"), root.optString("default"))
        }.getOrElse { StoredAccounts() }
    }

    @Synchronized fun write(value: StoredAccounts) {
        if (value.accounts.isEmpty()) { vault.clear(); return }
        val array = JSONArray()
        value.accounts.forEach { account ->
            array.put(JSONObject().put("id", account.id).put("label", account.label)
                .put("name", account.name).put("session", account.session).put("identity", account.identity))
        }
        val defaultId = value.defaultId.takeIf { id -> value.accounts.any { it.id == id } }
            ?: value.accounts.first().id
        val selectedId = value.selectedId.takeIf { id -> value.accounts.any { it.id == id } } ?: defaultId
        vault.save(JSONObject().put("accounts", array).put("selected", selectedId).put("default", defaultId).toString())
    }

    /**
     * Adds a new sign-in, or refreshes the existing entry for the same provider identity. A name
     * alone is not an identity: two Google accounts can share a display name, and replacing one
     * with the other would silently lose the first account's feed and playlists.
     */
    @Synchronized fun upsert(name: String, session: String, identity: String = ""): Pair<StoredAccounts, StoredAccount> {
        val current = read()
        val cleanName = name.trim().take(120).ifBlank { "Account" }
        val cleanIdentity = identity.trim().take(128)
        val existing = when {
            cleanIdentity.isNotBlank() -> current.accounts.firstOrNull { it.identity == cleanIdentity }
                // Accounts saved before identities were recorded: adopt by name once, never a
                // different account that already carries its own identity.
                ?: current.accounts.firstOrNull { it.identity.isBlank() && it.name.equals(cleanName, ignoreCase = true) }
            else -> current.accounts.firstOrNull { it.name.equals(cleanName, ignoreCase = true) }
        }
        val account = existing?.copy(name = cleanName, session = session,
            identity = cleanIdentity.ifBlank { existing.identity })
            ?: StoredAccount(UUID.randomUUID().toString(), "", cleanName, session, cleanIdentity)
        val accounts = if (existing == null) current.accounts + account
            else current.accounts.map { if (it.id == account.id) account else it }
        val updated = current.copy(accounts = accounts, selectedId = account.id,
            defaultId = current.defaultId.takeIf { id -> accounts.any { it.id == id } } ?: account.id)
        write(updated)
        return updated to account
    }

    @Synchronized fun remove(id: String): StoredAccounts {
        val current = read()
        val accounts = current.accounts.filterNot { it.id == id }
        val selected = if (current.selectedId == id)
            (accounts.firstOrNull { it.id == current.defaultId } ?: accounts.firstOrNull())?.id.orEmpty()
        else current.selectedId
        val updated = StoredAccounts(accounts, selected,
            current.defaultId.takeIf { value -> accounts.any { it.id == value } } ?: accounts.firstOrNull()?.id.orEmpty())
        write(updated)
        return updated
    }

    @Synchronized fun rename(id: String, label: String): StoredAccounts {
        val current = read()
        val updated = current.copy(accounts = current.accounts.map {
            if (it.id == id) it.copy(label = label.trim().take(80)) else it
        })
        write(updated)
        return updated
    }

    @Synchronized fun setDefault(id: String): StoredAccounts {
        val current = read()
        if (current.account(id) == null) return current
        val updated = current.copy(defaultId = id)
        write(updated)
        return updated
    }

    @Synchronized fun setSelected(id: String): StoredAccounts {
        val current = read()
        if (current.account(id) == null) return current
        val updated = current.copy(selectedId = id)
        write(updated)
        return updated
    }
}
