/*
 * SPDX-FileCopyrightText: 2026, OpenBridge contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.openbridge.transport

/**
 * The `generation` and the request ids of the RPCs this node sends.
 *
 * Google Play services keeps a reordering queue per source node and priority (GMS 26.45 on the watch:
 * `deoo.l` hands a message with a positive generation to `dgsp`, keyed by `dfqz.c`). Within one
 * generation, the first request id it sees sets the id it expects next. A lower id is dropped as past.
 * A higher id is held until the missing ids arrive or 20 s pass. A different generation empties the
 * queue. So the ids of one generation must run 1, 2, 3... without a gap, over every connection and
 * path, and they may start over only under a new generation. A generation of zero or less skips the
 * queue.
 *
 * Stock nodes keep it this way (`dfqz.h`): the generation is a counter they add one to whenever their
 * process starts, and the ids count from 1 in memory for the life of that process. Without a sequence
 * [WearableConnection] does what microG does, [TransportConfig.rpcGeneration] and a counter that starts
 * at 1 on each connection. A stock peer takes that once, then drops every id as past.
 */
public interface RpcSequence {
    /** `Request.generation` of every RPC of this sequence. */
    public val generation: Int

    /** The next `Request.requestId`: one above the last one handed out, from 1. */
    public fun nextRequestId(): Int
}
