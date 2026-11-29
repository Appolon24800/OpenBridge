package org.openbridge.app.engine

/** An in-memory [SettingsStore] for the JVM tests. */
class MemorySettingsStore(initial: Map<String, String> = emptyMap()) : SettingsStore {
    private val map = LinkedHashMap<String, String>(initial)

    /** Every key ever written, with its last value. Null means removed. */
    val written = LinkedHashMap<String, String?>()

    override fun getString(key: String): String? = map[key]

    override fun putString(key: String, value: String?) {
        written[key] = value
        if (value == null) map.remove(key) else map[key] = value
    }

    override fun getBoolean(key: String, default: Boolean): Boolean = map[key]?.toBooleanStrictOrNull() ?: default

    override fun putBoolean(key: String, value: Boolean) = putString(key, value.toString())

    override fun getLong(key: String, default: Long): Long = map[key]?.toLongOrNull() ?: default

    override fun putLong(key: String, value: Long) = putString(key, value.toString())
}
