package org.openbridge.app.engine

import org.openbridge.datalayer.health.HealthCapability
import org.openbridge.datalayer.health.HealthEnvelope

/** What the health sync did since the process started, for the Watch screen. */
data class HealthStatus(
    /** The watch as its Samsung Health named it in its capability, or null when it has not sent it. */
    val watch: String? = null,
    /** The sync messages the watch sent. */
    val messages: Int = 0,
    /** The kind and the type of the last message, for example `REQUEST sleep`. */
    val lastMessage: String? = null,
    /** When the last message arrived, in ms. 0 when none did. */
    val lastAtMillis: Long = 0L,
) {
    /** The state after [envelope] arrived at [now]. */
    fun received(envelope: HealthEnvelope, now: Long = System.currentTimeMillis()): HealthStatus =
        copy(
            messages = messages + 1,
            lastMessage = listOfNotNull(envelope.message, envelope.type).joinToString(" ").ifEmpty { null },
            lastAtMillis = now,
        )

    /** The state after the watch sent its capability: its model number and name, or only one of them. */
    fun described(capability: HealthCapability): HealthStatus =
        copy(watch = listOfNotNull(capability.modelNumber, capability.modelName).distinct().joinToString(" "))
}
