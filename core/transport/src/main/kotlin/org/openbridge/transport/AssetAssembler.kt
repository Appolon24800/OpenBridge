/*
 * SPDX-FileCopyrightText: 2013-2019, microG Project Team
 * SPDX-FileCopyrightText: 2026, OpenBridge contributors
 * SPDX-License-Identifier: Apache-2.0
 *
 * Logic of microG GmsCore WearableImpl.handleFilePiece. Modified by OpenBridge contributors, 2026:
 * assembles in memory (bounded) instead of temp files; storage belongs to the data-layer module.
 */

package org.openbridge.transport

import okio.Buffer
import org.openbridge.transport.proto.FilePiece
import java.util.LinkedHashMap

/** Reassembles inbound `FilePiece`s per `fileName`. Reader thread only. */
internal class AssetAssembler(
    private val maxAssetSize: Int,
    private val budget: AssemblyBudget = AssemblyBudget(64 * 1024 * 1024, 64) { },
) {
    sealed class Result {
        object Pending : Result()
        class Complete(val digest: String, val data: ByteArray) : Result()
        class Failed(val message: String) : Result()
    }

    private val files = LinkedHashMap<String, Buffer>()

    fun accept(piece: FilePiece): Result {
        val fileName = piece.fileName ?: return Result.Failed("FilePiece without fileName")
        val buffer = files.getOrPut(fileName) { Buffer() }
        val bytes = piece.piece
        if (bytes != null) {
            if (buffer.size + bytes.size > maxAssetSize || !budget.add(assetId(fileName), bytes.size, { files.remove(fileName) })) {
                files.remove(fileName)
                budget.remove(assetId(fileName))
                return Result.Failed("Asset $fileName exceeds $maxAssetSize bytes")
            }
            buffer.write(bytes)
        }
        if (piece.finalPiece != true) return Result.Pending
        files.remove(fileName)
        budget.remove(assetId(fileName))
        val expected = piece.digest ?: return Result.Failed("Final FilePiece of $fileName has no digest")
        val data = buffer.readByteArray()
        val actual = Digests.calculateDigest(data)
        if (actual != expected) return Result.Failed("Asset $fileName has digest $actual, expected $expected")
        return Result.Complete(actual, data)
    }

    val pendingFiles: Int get() = files.size

    private fun assetId(fileName: String): String = "asset:$fileName"
}
