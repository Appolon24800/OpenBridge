package org.openbridge.app.platform

import android.content.Context
import org.json.JSONObject

/** The SharedPreferences files of the Kotlin app, up to 0.3.2. */
private val FILES = listOf("openbridge", "cw_node", "openbridge_seq", "openbridge_bridger")

/** Everything the Kotlin app stored, by file and key, for Rust to import once. */
internal fun legacyPreferences(context: Context): String {
    val files = JSONObject()
    for (name in FILES) files.put(name, valuesOf(context, name))
    return files.toString()
}

private fun valuesOf(context: Context, name: String): JSONObject {
    val values = JSONObject()
    for ((key, value) in context.getSharedPreferences(name, Context.MODE_PRIVATE).all) {
        values.put(key, if (value is Set<*>) jsonArray(value) else value)
    }
    return values
}
