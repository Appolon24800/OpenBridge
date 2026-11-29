// SPDX-License-Identifier: Apache-2.0
package org.openbridge.datalayer.companion

import org.openbridge.datalayer.session.SeqIdStore
import org.openbridge.transport.TransportConnection
import org.openbridge.transport.TransportListener
import org.openbridge.transport.proto.SyncStart
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicReference

/**
 * Publishes a [CompanionProfile] on every connection, once the peer's `SyncStart` has arrived.
 *
 * That is the moment a stock phone sends its capability and trusted-peer records (S21 capture of
 * 2026-11-27: watch `SyncStart` at packet 1800, phone `SyncStart` at 1801, records from 1803).
 *
 * Every record takes the next sequence id of the local node from [seqIds]. The first one is above the
 * value this connection advertised for that node in its own `SyncStart`, so a peer that keeps our records
 * never sees an older record replace a newer one, also after a restart or a reconnect.
 *
 * This is a [TransportListener] that forwards every callback to [delegate] and adds the reaction to
 * [onSyncStart]. Callbacks run on the transport's reader thread; publishing only queues frames.
 */
public class CompanionAdvertiser(
    private val profile: CompanionProfile,
    private val seqIds: SeqIdStore,
    private val delegate: TransportListener = object : TransportListener {},
    private val enabled: () -> Boolean = { true },
    /**
     * Records to add to [profile] when it is published: those of a feature that depends on a switch,
     * read at that moment. They are sent after the profile's own capability, and their trust rules join
     * the profile's in one `trusted_packages` record.
     */
    private val extras: () -> CompanionProfile = { CompanionProfile() },
    private val clock: () -> Long = System::currentTimeMillis,
    /** One line per record handed to the connection, for the app log. */
    private val onRecord: (String) -> Unit = {},
) : TransportListener by delegate {
    /** The connection the profile was published on, or null. Guards against a repeated `SyncStart`. */
    private val published = AtomicReference<TransportConnection?>(null)

    override fun onSyncStart(connection: TransportConnection, syncStart: SyncStart) {
        publish(connection)
        delegate.onSyncStart(connection, syncStart)
    }

    override fun onDisconnected(connection: TransportConnection, cause: Throwable?) {
        published.compareAndSet(connection, null)
        delegate.onDisconnected(connection, cause)
    }

    /**
     * Queues the capability records and then the `trusted_packages` record on [connection].
     * Returns the write of each record in that order. Does nothing (and returns an empty list) when
     * [enabled] is off, the connection is closed, or the profile was already published on it.
     */
    public fun publish(connection: TransportConnection): List<CompletableFuture<Unit>> {
        if (!enabled() || !connection.isOpen || !published.compareAndSet(null, connection)) return emptyList()
        val nodeId = connection.localNodeId
        val owner = profile.recordOwner
        val extra = extras()
        val capabilities = profile.capabilities + extra.capabilities
        val trustedPeers = profile.trustedPeers + extra.trustedPeers
        var floor = connection.config.seqIds.currentSeqId(nodeId)
        val writes = capabilities.map { capability ->
            val seqId = seqIds.next(nodeId, floor)
            floor = seqId
            val record = CompanionRecords.capability(nodeId, owner, capability, present = true, seqId, clock())
            onRecord("capability ${capability.name} as ${capability.app.packageName} (seq $seqId)")
            connection.sendDataItem(record)
        }
        if (trustedPeers.isEmpty()) return writes
        val seqId = seqIds.next(nodeId, floor)
        val record = CompanionRecords.trustedPackagesItem(nodeId, owner, trustedPeers, seqId, clock())
        onRecord("trusted_packages: ${trustedPeers.joinToString { rule -> describe(rule) }} (seq $seqId)")
        return writes + connection.sendDataItem(record)
    }

    private fun describe(rule: CompanionProfile.TrustRule): String =
        "${rule.app.packageName} trusts ${rule.peers.joinToString { it.packageName }}"
}
