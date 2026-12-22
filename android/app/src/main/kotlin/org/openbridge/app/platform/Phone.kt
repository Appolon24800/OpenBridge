package org.openbridge.app.platform

import android.Manifest
import android.animation.ValueAnimator
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import java.time.DateTimeException
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/** What this phone is, and what it lets the app do. */
internal object Phone {
    fun describe(context: Context): String {
        val locale = Locale.getDefault()
        return jsonObject(
            "model" to Build.MODEL,
            "brand" to Build.BRAND,
            "release" to Build.VERSION.RELEASE,
            "sdk" to Build.VERSION.SDK_INT,
            "buildId" to Build.ID,
            "ownPackage" to context.packageName,
            "language" to locale.language,
            "country" to locale.country,
            "script" to locale.script,
            "variant" to locale.variant,
            "unicodeExtension" to locale.getExtension(Locale.UNICODE_LOCALE_EXTENSION),
            "version" to context.packageManager.getPackageInfo(context.packageName, 0).versionName,
        ).toString()
    }

    fun permissions(context: Context): String = jsonObject(
        "nearby" to mayConnect(context),
        "scan" to mayScan(context),
        "postNotifications" to mayNotify(context),
        "notificationAccess" to NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName),
        "bluetoothOn" to Bluetooth.isOn(),
    ).toString()

    /** The wallpaper's color, dark mode, and whether the user turned animations off. */
    fun look(context: Context): String {
        val night = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        val seed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getColor(android.R.color.system_accent1_500) and 0xFFFFFF
        } else {
            null
        }
        return jsonObject(
            "seed" to seed,
            "dark" to (night == Configuration.UI_MODE_NIGHT_YES),
            "animations" to ValueAnimator.areAnimatorsEnabled(),
        ).toString()
    }

    fun timeZone(): String {
        val zone = TimeZone.getDefault()
        val now = System.currentTimeMillis()
        return jsonObject(
            "id" to zone.id,
            "rawOffset" to zone.rawOffset,
            "offsetNow" to zone.getOffset(now),
            "offsetInTenDays" to zone.getOffset(now + TimeUnit.DAYS.toMillis(10)),
            "nextTransition" to nextTransition(zone, now),
        ).toString()
    }

    /** The next change of the offset, in ms. The stock plugin asks java.time for it too. */
    private fun nextTransition(zone: TimeZone, now: Long): Long? {
        val rules = try {
            ZoneId.of(zone.id, ZoneId.SHORT_IDS).rules
        } catch (_: DateTimeException) {
            return null
        }
        return rules.nextTransition(Instant.ofEpochMilli(now))?.instant?.toEpochMilli()
    }
}

internal fun granted(context: Context, permission: String): Boolean =
    ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

/** `BLUETOOTH_CONNECT` from Android 12. Before, the Bluetooth permission is granted at install. */
internal fun mayConnect(context: Context): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.S || granted(context, Manifest.permission.BLUETOOTH_CONNECT)

/** `BLUETOOTH_SCAN` from Android 12. Before, a scan needs the fine location. */
internal fun mayScan(context: Context): Boolean =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        granted(context, Manifest.permission.BLUETOOTH_SCAN)
    } else {
        granted(context, Manifest.permission.ACCESS_FINE_LOCATION)
    }

internal fun mayNotify(context: Context): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || granted(context, Manifest.permission.POST_NOTIFICATIONS)
