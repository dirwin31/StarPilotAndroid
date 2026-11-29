package com.starpilot.galaxy

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Remote keys for every comma this phone can reach through firestar.link, and which one is in use.
 * Everything (slugs, tokens, names) is kept in one encrypted blob; [load] is always the active comma.
 */
class TunnelStore internal constructor(context: Context,
    private val encrypt: (ByteArray) -> String = SecureStore::encrypt,
    private val decrypt: (String) -> ByteArray = SecureStore::decrypt) {
    data class Entry(val credential: TunnelCredential, val name: String = "", val verified: Boolean = false)
    private class State(val entries: List<Entry>, val active: String?)

    private val prefs = context.getSharedPreferences("tunnel", Context.MODE_PRIVATE)

    fun load(): TunnelCredential? = active()?.credential
    fun all(): List<Entry> = read().entries
    fun active(): Entry? = read().let { state -> state.entries.firstOrNull { it.credential.slug == state.active } ?: state.entries.firstOrNull() }
    fun verified() = active()?.verified == true

    /** Adds the key (or refreshes the one with the same slug) and makes it the comma in use. */
    @Synchronized fun save(credential: TunnelCredential, verified: Boolean = true) {
        val entries = read().entries
        val previous = entries.firstOrNull { it.credential.slug == credential.slug }
        val entry = Entry(credential, previous?.name.orEmpty(), verified)
        val next = if (previous == null) entries + entry else entries.map { if (it === previous) entry else it }
        check(write(next, credential.slug)) { "Couldn't save Galaxy pairing" }
    }
    @Synchronized fun select(slug: String): Boolean {
        val state = read()
        return state.entries.any { it.credential.slug == slug } && write(state.entries, slug)
    }
    @Synchronized fun rename(slug: String, name: String) {
        val state = read()
        val clean = name.trim().take(40)
        if (state.entries.none { it.credential.slug == slug && it.name != clean }) return
        write(state.entries.map { if (it.credential.slug == slug) it.copy(name = clean) else it }, state.active)
    }
    /** Forgets one comma's key; another saved comma, if any, becomes the one in use. */
    @Synchronized fun remove(slug: String) {
        val state = read()
        val next = state.entries.filter { it.credential.slug != slug }
        if (next.isEmpty()) clear() else write(next, state.active?.takeIf { it != slug } ?: next.first().credential.slug)
    }
    fun clear() { prefs.edit().clear().commit() }

    private fun write(entries: List<Entry>, active: String?): Boolean {
        val keys = JSONArray()
        entries.forEach { keys.put(JSONObject().put("slug", it.credential.slug).put("token", it.credential.token).put("name", it.name).put("verified", it.verified)) }
        val blob = JSONObject().put("active", active ?: "").put("keys", keys).toString()
        return prefs.edit().clear().putString("keys", encrypt(blob.toByteArray())).commit()
    }

    @Synchronized private fun read(): State = runCatching {
        val blob = prefs.getString("keys", null) ?: return legacy()
        val json = JSONObject(decrypt(blob).toString(Charsets.UTF_8))
        val keys = json.getJSONArray("keys")
        val entries = (0 until keys.length()).mapNotNull { i ->
            val key = keys.optJSONObject(i) ?: return@mapNotNull null
            runCatching { Entry(TunnelCredential(key.getString("slug"), key.getString("token")), key.optString("name").take(40), key.optBoolean("verified")) }.getOrNull()
        }.distinctBy { it.credential.slug }
        State(entries, json.optString("active").takeIf { TunnelCredential.SLUG.matches(it) })
    }.getOrElse { State(emptyList(), null) }

    /** The single-comma format from before several keys could be saved; moved into the new format on first read. */
    private fun legacy(): State {
        val slug = decrypt(prefs.getString("slug", null) ?: return State(emptyList(), null)).toString(Charsets.UTF_8)
        val token = decrypt(prefs.getString("token", null) ?: return State(emptyList(), null)).toString(Charsets.UTF_8)
        val entry = Entry(TunnelCredential(slug, token), verified = prefs.getLong("verifiedAt", 0) > 0)
        write(listOf(entry), slug)
        return State(listOf(entry), slug)
    }
}
