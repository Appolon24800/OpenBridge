// SPDX-License-Identifier: Apache-2.0
package org.openbridge.datalayer.health

import org.openbridge.datalayer.health.HealthCapture.Direction
import org.openbridge.datalayer.bridger.DataBundles
import org.openbridge.transport.TransportConnection
import org.openbridge.transport.TransportListener
import org.openbridge.transport.proto.DataBundle
import org.openbridge.transport.proto.Request
import org.openbridge.transport.proto.SetDataItem

/**
 * Receives Samsung Health's sync from the watch and answers its capability request.
 *
 * What the watch does, and so what this class sees first (`h9c.java:876-970`, `rlf.java:78-93`): when a
 * node advertises [SamsungHealth.CAPABILITY], the watch sends a capability JSON with
 * `capability_type` `REQUEST_CAPABILITY` on [SamsungHealth.PATH_CAPABILITY]. From then on it treats
 * the node as its phone once a capability JSON of ours arrives for it.
 *
 * This answers that request with [capability], as Samsung Health on the phone, and hands every sync
 * message of [SamsungHealth.PATH_MESSAGE] to [host]. It acknowledges nothing by itself: what the watch
 * takes for a confirmation is the subject of the first capture (docs/health/samsung-health-sync.md).
 *
 * This is a [TransportListener] that forwards every callback to [delegate] and adds its handling of
 * `onRpcRequest` and `onDataItem`. Callbacks run on the connection's reader thread; sends only queue.
 */
public class SamsungHealthSync(
    /** The phone's capability JSON, the answer to the watch's request. Null leaves the request unanswered. */
    private val capability: () -> HealthCapability? = { null },
    private val delegate: TransportListener = object : TransportListener {},
    /** Off: the watch's request is recorded and not answered. */
    private val enabled: () -> Boolean = { true },
    /** Every exchange in both directions, as it was on the wire. */
    private val capture: (HealthCapture) -> Unit = {},
    private val log: (String) -> Unit = {},
) : TransportListener by delegate {

    /** What the app does with what the watch sends. Called on the connection's reader thread. */
    public interface Host {
        /** A sync message of the watch. [source] is the node that sent it, when the wire names it. */
        public fun onMessage(connection: TransportConnection, source: String?, envelope: HealthEnvelope)

        /** The watch's capability, each time it sends one. [source] is null when the wire names no node. */
        public fun onCapability(connection: TransportConnection, source: String?, capability: HealthCapability) {}
    }

    public var host: Host? = null

    /** The capability the watch last sent, by node. */
    private val watchCapabilities = LinkedHashMap<String, HealthCapability>()

    /** The watch's last capability for [node]. */
    public fun watchCapability(node: String): HealthCapability? = synchronized(watchCapabilities) { watchCapabilities[node] }

    override fun onRpcRequest(connection: TransportConnection, request: Request) {
        val path = request.path
        if (path == null || !SamsungHealth.isPath(path)) {
            delegate.onRpcRequest(connection, request)
            return
        }
        val bytes = request.rawData?.toByteArray() ?: ByteArray(0)
        record(HealthCapture(Direction.IN, "message", request.sourceNodeId, path, bytes))
        receive(connection, request.sourceNodeId, path, bytes.toString(Charsets.UTF_8))
    }

    override fun onDataItem(connection: TransportConnection, item: SetDataItem) {
        val path = SamsungHealth.pathOfUri(item.uri)
        if (path == null) {
            delegate.onDataItem(connection, item)
            return
        }
        val node = item.source ?: SamsungHealth.nodeOfUri(item.uri)
        val bytes = item.data_?.toByteArray() ?: ByteArray(0)
        record(HealthCapture(Direction.IN, "data_item", node, path, bytes))
        if (item.deleted == true) {
            log("Samsung Health removed its item $path")
            return
        }
        val payload = payloadOf(bytes)
        if (payload == null) {
            log("Samsung Health item $path carries no text payload (${bytes.size} bytes)")
            return
        }
        receive(connection, node, path, payload)
    }

    private fun receive(connection: TransportConnection, source: String?, path: String, text: String) {
        when (path) {
            SamsungHealth.PATH_CAPABILITY -> onCapability(connection, source, text)
            SamsungHealth.PATH_MESSAGE -> {
                val envelope = HealthEnvelope.decode(text)
                if (envelope == null) {
                    log("Samsung Health message on $path is not a JSON object (${text.length} chars)")
                    return
                }
                log("Samsung Health message from $source: ${describe(envelope)}")
                host?.onMessage(connection, source, envelope)
            }
            else -> log("Samsung Health message on $path from $source ignored (${text.length} chars)")
        }
    }

    private fun onCapability(connection: TransportConnection, source: String?, text: String) {
        val received = HealthCapability.decode(text)
        if (received == null) {
            log("Samsung Health capability from $source is not a JSON object (${text.length} chars)")
            return
        }
        source?.let { synchronized(watchCapabilities) { watchCapabilities[it] = received } }
        val type = received.capabilityType
        log(
            "Samsung Health capability from $source ($type): ${received.modelNumber} ${received.modelName}, " +
                "health ${received.healthVersion}, protocol ${received.protocolVersion}, " +
                "bluetooth ${received.fields.string("bluetooth_address")}",
        )
        host?.onCapability(connection, source, received)
        if (type != SamsungHealth.REQUEST_CAPABILITY) return
        if (!enabled()) {
            log("Samsung Health capability request from $source left unanswered")
            return
        }
        val answer = capability()?.text() ?: run {
            log("Samsung Health capability request from $source: this phone has no capability to send")
            return
        }
        val bytes = answer.toByteArray(Charsets.UTF_8)
        connection.sendRpc(SamsungHealth.PATH_CAPABILITY, bytes, SamsungHealth.PHONE.packageName, SamsungHealth.PHONE.signatureDigest, source)
        record(HealthCapture(Direction.OUT, "message", connection.localNodeId, SamsungHealth.PATH_CAPABILITY, bytes))
        log("Phone capability sent to $source (${answer.length} chars)")
    }

    /** The text an item carries: `data_payload_key`, or null when it is an asset or nothing readable. */
    private fun payloadOf(bytes: ByteArray): String? {
        val bundle = runCatching { DataBundle.ADAPTER.decode(bytes) }.getOrNull() ?: return null
        if (DataBundles.boolean(bundle, SamsungHealth.KEY_ASSET_SUPPORTED)) return null
        return DataBundles.string(bundle, SamsungHealth.KEY_PAYLOAD)
    }

    private fun record(exchange: HealthCapture) {
        runCatching { capture(exchange) }.onFailure { log("Health capture failed: $it") }
    }

    private fun describe(envelope: HealthEnvelope): String {
        val body = envelope.body
        val summary = if (body.length > BODY_LOG_CHARS) "${body.length} chars" else "'${body.take(BODY_LOG_CHARS)}'"
        return "${envelope.message} type ${envelope.type} sequence ${envelope.sequence} from ${envelope.sender} via ${envelope.sourceNode}, body $summary"
    }

    private companion object {
        const val BODY_LOG_CHARS = 160
    }
}
