package org.openbridge.app.platform

import org.json.JSONArray
import org.json.JSONObject

/** An object of these members. One whose value is null is left out, which Rust reads as "unknown". */
internal fun jsonObject(vararg members: Pair<String, Any?>): JSONObject = JSONObject().apply {
    for ((name, value) in members) if (value != null) put(name, value)
}

/** An array of these values. A null among them stays, as JSON's null. */
internal fun jsonArray(values: Iterable<Any?>): JSONArray = JSONArray().apply {
    for (value in values) put(value ?: JSONObject.NULL)
}

internal fun JSONArray.strings(): List<String> = List(length(), ::getString)

internal fun JSONArray.objects(): List<JSONObject> = List(length(), ::getJSONObject)
