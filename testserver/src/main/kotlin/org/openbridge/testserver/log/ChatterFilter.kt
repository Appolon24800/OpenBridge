package org.openbridge.testserver.log

import java.io.OutputStream
import java.io.PrintStream

/**
 * The vendored library prints `Waiting for new message...` and `Reading piece of length N` to System.out
 * for every frame (WearableConnection.readMessage, SocketWearableConnection.readMessagePiece). The source is
 * kept unchanged, so this stream drops exactly those lines unless --vendor-chatter is given.
 */
class ChatterFilter(target: OutputStream) : PrintStream(target, true) {
    override fun println(x: String?) {
        if (x != null && (x == "Waiting for new message..." || x.startsWith("Reading piece of length ") || x == "WearableConnection closed")) return
        super.println(x)
    }
}
