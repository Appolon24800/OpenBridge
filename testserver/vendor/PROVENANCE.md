# Vendored code

| Path | Upstream | Revision | License |
|---|---|---|---|
| `wearable/src/` | https://github.com/microg/Wearable, module `wearable` | `137a09912aaa6d6fbbe6689ecf588059b89ae7a2` (2020-06-25) | Apache-2.0 (SPDX headers in every hand-written file; generated protos covered by `.reuse/dep5`) |
| `wearable/build.gradle` | same | same | same (kept for provenance; **not used**) |
| `LICENSES/`, `.reuse/dep5` | same, repo root | same | — |

Copied byte for byte from `repos/Wearable` (check with `diff -r ../../repos/Wearable/wearable/src wearable/src`).
**Nothing upstream is modified.**

`wearable/openbridge-vendor.gradle.kts` is the only OpenBridge file in this tree. It builds the same sources
(`src/main/java` + `src/main/protos-java`) as a plain `java-library` against `com.squareup.wire:wire-runtime:1.6.1`,
the Wire version upstream was generated for. Upstream's `build.gradle` needs the removed `compile` configuration and
jcenter, so `settings.gradle.kts` selects our build file instead.

## Known defects in the vendored code (found by the malformed scenario)

1. `WearableConnection.run()` catches only `IOException`. Wire 1.6.1 throws `RuntimeException`s
   (`ArrayIndexOutOfBoundsException`, …) on truncated protos, so a malformed frame kills the reader thread
   without calling `onDisconnected()`.
2. `SocketWearableConnection` never closes its socket when the read loop ends. The link stays half open.
3. `readMessage` dereferences `piece.totalPieces` / `piece.thisPiece` without null checks, so an empty
   (zero-length) MessagePiece throws `NullPointerException`, which then triggers defect 1.

The fake watch works around these defects only in its own reader (`WatchSession.readLoop`). The phone-side
transport port (`core/transport`) must fix them.
