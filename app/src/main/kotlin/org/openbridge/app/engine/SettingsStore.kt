package org.openbridge.app.engine

import android.annotation.SuppressLint
import android.content.SharedPreferences
import androidx.core.content.edit
import org.openbridge.datalayer.session.KeyValueStore

/**
 * The app settings as typed key-value pairs. The owners in this package read and write their settings
 * through it, so their logic can run on the plain JVM with an in-memory store.
 */
interface SettingsStore {
    fun getString(key: String): String?

    fun putString(key: String, value: String?)

    fun getBoolean(key: String, default: Boolean): Boolean

    fun putBoolean(key: String, value: Boolean)

    fun getLong(key: String, default: Long): Long

    fun putLong(key: String, value: Long)
}

/**
 * One SharedPreferences file. With [synchronous] set, a value is on disk when a put returns. Sequence
 * ids need that: an id handed out for a record must not be handed out again after a crash.
 */
class PrefsSettingsStore(
    private val prefs: SharedPreferences,
    private val synchronous: Boolean = false,
) : SettingsStore {
    override fun getString(key: String): String? = prefs.getString(key, null)

    override fun getBoolean(key: String, default: Boolean): Boolean = prefs.getBoolean(key, default)

    override fun getLong(key: String, default: Long): Long = prefs.getLong(key, default)

    @SuppressLint("ApplySharedPref") // the commit is the point, see the class comment
    private fun edit(write: (SharedPreferences.Editor.() -> Unit)) {
        prefs.edit(commit = synchronous) { write() }
    }

    override fun putString(key: String, value: String?) = edit { if (value == null) remove(key) else putString(key, value) }

    override fun putBoolean(key: String, value: Boolean) = edit { putBoolean(key, value) }

    override fun putLong(key: String, value: Long) = edit { putLong(key, value) }
}

/** The two-key string store of core/datalayer, backed by a SharedPreferences file. */
class PrefsKeyValueStore(prefs: SharedPreferences, synchronous: Boolean = false) : KeyValueStore {
    private val store = PrefsSettingsStore(prefs, synchronous)

    override fun getString(key: String): String? = store.getString(key)

    override fun putString(key: String, value: String?) = store.putString(key, value)
}
