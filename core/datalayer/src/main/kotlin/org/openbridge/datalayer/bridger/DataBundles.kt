// SPDX-License-Identifier: Apache-2.0
package org.openbridge.datalayer.bridger

import okio.ByteString
import org.openbridge.transport.proto.DataBundle
import org.openbridge.transport.proto.DataBundle.Field
import org.openbridge.transport.proto.DataBundle.Field.TypedValue
import org.openbridge.transport.proto.DataBundle.Field.TypedValue.Type
import org.openbridge.transport.proto.DataBundle.Field.TypedValue.Value

/**
 * Collects the fields of one [DataBundle] in insertion order, the payload format of a data item that
 * holds a DataMap. Each `put` adds a field; a null value adds nothing, so optional keys stay absent, as
 * the stock phone leaves them.
 */
public class DataBundleWriter {
    private val fields = ArrayList<Field>()

    public fun putString(key: String, value: String?): DataBundleWriter = add(key, Type.STRING, value?.let { Value(valueString = it) })

    public fun putLong(key: String, value: Long?): DataBundleWriter = add(key, Type.LONG, value?.let { Value(valueLong = it) })

    public fun putInt(key: String, value: Int?): DataBundleWriter = add(key, Type.INT, value?.let { Value(valueInt = it) })

    public fun putFloat(key: String, value: Float?): DataBundleWriter = add(key, Type.FLOAT, value?.let { Value(valueFloat = it) })

    public fun putDouble(key: String, value: Double?): DataBundleWriter =
        add(key, Type.DOUBLE, value?.let { Value(valueDouble = it) })

    public fun putBoolean(key: String, value: Boolean?): DataBundleWriter = add(key, Type.BOOLEAN, value?.let { Value(valueBoolean = it) })

    public fun putByteArray(key: String, value: ByteString?): DataBundleWriter =
        add(key, Type.BYTE_ARRAY, value?.let { Value(valueByteArray = it) })

    public fun putStringArray(key: String, value: List<String>?): DataBundleWriter =
        add(key, Type.STRING_ARRAY, value?.let { Value(valueStringArray = it) })

    public fun putLongArray(key: String, value: List<Long>?): DataBundleWriter =
        add(key, Type.LONG_ARRAY, value?.let { Value(valueLongArray = it) })

    /** A reference to the asset at [index] in the item's `assets` list. */
    public fun putAssetRef(key: String, index: Int?): DataBundleWriter =
        add(key, Type.ASSET_INDEX, index?.let { Value(valueAssetIndex = it.toLong()) })

    public fun putDataBundle(key: String, value: DataBundle?): DataBundleWriter =
        add(key, Type.DATA_BUNDLE, value?.let { Value(valueDataBundle = it.field_) })

    /** An `ArrayList<DataMap>`. An empty list is a field with no elements, which is what the stock phone sends. */
    public fun putDataBundleArrayList(key: String, value: List<DataBundle>?): DataBundleWriter =
        add(key, Type.ARRAY_LIST, value?.let { list -> Value(valueArrayList = list.map { it.toTypedValue() }) })

    private fun add(key: String, type: Type, value: Value?): DataBundleWriter {
        if (value != null) fields += Field(name = key, typedValue = TypedValue(type = type, value_ = value))
        return this
    }

    public fun build(): DataBundle = DataBundle(field_ = fields)

    /** The bundle as the element of an `ArrayList<DataMap>`: a typed value that holds the fields. */
    private fun DataBundle.toTypedValue(): TypedValue = TypedValue(type = Type.DATA_BUNDLE, value_ = Value(valueDataBundle = field_))
}

/** Reads the fields of a [DataBundle]. Absent keys give the default or null, as on the watch. */
public object DataBundles {
    /** The field named [key], or null when the bundle has no such field. */
    public fun field(bundle: DataBundle, key: String): Field? = bundle.field_.firstOrNull { it.name == key }

    public fun string(bundle: DataBundle, key: String): String? = field(bundle, key)?.typedValue?.value_?.valueString

    public fun long(bundle: DataBundle, key: String, default: Long = 0L): Long =
        field(bundle, key)?.typedValue?.value_?.valueLong ?: default

    public fun int(bundle: DataBundle, key: String, default: Int = 0): Int =
        field(bundle, key)?.typedValue?.value_?.valueInt ?: default

    public fun boolean(bundle: DataBundle, key: String, default: Boolean = false): Boolean =
        field(bundle, key)?.typedValue?.value_?.valueBoolean ?: default

    public fun stringArray(bundle: DataBundle, key: String): List<String>? = field(bundle, key)?.typedValue?.value_?.valueStringArray

    public fun longArray(bundle: DataBundle, key: String): List<Long>? = field(bundle, key)?.typedValue?.value_?.valueLongArray

    /** The `ArrayList<DataMap>` named [key], or null when the key is absent (an empty list is not null). */
    public fun dataBundleArrayList(bundle: DataBundle, key: String): List<DataBundle>? =
        field(bundle, key)?.typedValue?.value_?.valueArrayList?.map { DataBundle(field_ = it.value_?.valueDataBundle ?: emptyList()) }

    public fun dataBundle(bundle: DataBundle, key: String): DataBundle? =
        field(bundle, key)?.typedValue?.value_?.valueDataBundle?.let { DataBundle(field_ = it) }

    /** The index of the asset a key refers to, or null when the key is absent or is no asset reference. */
    public fun assetRef(bundle: DataBundle, key: String): Int? =
        field(bundle, key)?.typedValue?.takeIf { it.type == Type.ASSET_INDEX }?.value_?.valueAssetIndex?.toInt()

    /** The `key -> DataMap` pairs of a DataMap whose values are all DataMaps. */
    public fun entriesOf(bundle: DataBundle): List<Pair<String, DataBundle>> = bundle.field_.mapNotNull { f ->
        val inner = f.typedValue?.value_?.valueDataBundle?.let { DataBundle(field_ = it) } ?: return@mapNotNull null
        f.name?.let { it to inner }
    }

    /** The field names of [bundle], in wire order. */
    public fun keys(bundle: DataBundle): List<String> = bundle.field_.mapNotNull { it.name }
}
