package org.openbridge.app.platform

import android.content.Intent
import android.content.pm.PackageManager
import org.openbridge.app.Platform

/** The apps on the phone: names, versions and icons. */
internal object Apps {
    private val packages: PackageManager get() = Platform.context.packageManager

    /** The members are absent for an app that is not installed. */
    fun info(packageName: String): String = jsonObject(
        "label" to label(packageName),
        "version" to runCatching { packages.getPackageInfo(packageName, 0).versionName }.getOrNull(),
        "versionCode" to runCatching { packages.getPackageInfo(packageName, 0).longVersionCode }.getOrNull(),
    ).toString()

    fun label(packageName: String): String? = runCatching {
        packages.getApplicationLabel(packages.getApplicationInfo(packageName, 0)).toString()
    }.getOrNull()

    /** The app's icon as a square of [pixels], or null when it cannot be loaded or drawn. */
    fun icon(packageName: String, pixels: Int, format: String): ByteArray? {
        val encode = when (format) {
            "png" -> { bitmap: android.graphics.Bitmap -> bitmap.png() }
            "webp" -> { bitmap: android.graphics.Bitmap -> bitmap.webp() }
            else -> throw IllegalArgumentException("Unknown image format: $format")
        }
        val icon = runCatching { packages.getApplicationIcon(packageName) }.getOrNull() ?: return null
        return icon.drawn(pixels, pixels)?.let(encode)
    }

    /** Every installed app. `launcher` tells the ones the user can open. */
    fun installed(): String {
        val launcher = launcherPackages()
        val apps = packages.getInstalledApplications(0).map { info ->
            jsonObject(
                "package" to info.packageName,
                "label" to runCatching { packages.getApplicationLabel(info).toString() }.getOrDefault(info.packageName),
                "launcher" to (info.packageName in launcher),
            )
        }
        return jsonArray(apps).toString()
    }

    private fun launcherPackages(): Set<String> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return packages.queryIntentActivities(intent, 0).mapNotNullTo(HashSet()) { it.activityInfo?.packageName }
    }
}
