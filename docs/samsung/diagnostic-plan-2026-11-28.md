# Galaxy Watch6 diagnostic plan

Date: 2026-11-28

This plan replaces repeated button trials with one observed state transition at a
time. It applies to the stock Galaxy Watch6 Classic and the GrapheneOS Pixel.
The watch remains stock. No reset, raw transfer byte, or firmware change is part
of the plan.

## 1. What the stock system does

### Normal operation after setup

1. The watch and phone share a BR/EDR bond.
2. The watch advertises Samsung manufacturer data with a provisioned
   auto-connection mode, normally mode 2, 3, or 4.
3. The watch's SDP record contains the data-layer UUID
   `5e8945b0-9525-11e3-a5e2-0800200c9a66`. Setup-mode UUIDs are absent.
4. Galaxy Wearable skips pairing for a bonded watch and launches the Watch6
   plugin.
5. The plugin asks Google Play Services to enable a Wear
   `ConnectionConfiguration`. Google Play Services owns the RFCOMM connection.
6. The phone and watch exchange Wear `Connect` and `SyncStart` messages. The
   data layer then carries synchronization, RPC, channels, notifications, and
   media state.
7. The proxy uses a separate phone-side RFCOMM service. It is not the data-layer
   handshake.

Galaxy Wearable does not implement the steady-state data-layer socket. The
plugin calls the GMS Wearable API, and GMS performs the connection.

### Moving an existing watch to a new phone

The stock flow has two separate transports and two separate stages.

1. A non-Samsung phone sees a provisioned, unbonded watch advertising mode 3 or
   4.
2. Galaxy Wearable opens the watch's GATT transfer service
   `eed6d5cc-c3b2-4d7b-8c6b-7acbf7965bb6`.
3. It enables notifications on
   `2fb6a5aa-1219-4129-bc97-dd4df70613cd`, requests MTU 512, and sends one
   plaintext type-12 TLV message:

   ```json
   {"msgId":"msg_popup_request","sender":"phone","data":{"category":2}}
   ```

4. On a non-Samsung phone, that message only asks the watch to classify its
   state and show a prompt. The phone cannot complete the transfer through this
   GATT exchange.
5. The user starts **Settings → General → Transfer watch** on the watch.
6. The watch advertises phone-switching mode 5.
7. The new phone performs ordinary BR/EDR bonding. The GATT transfer session is
   not the bond.
8. The stock plugin starts a reduced phone-switching setup through GMS. GMS
   creates the migrating data-layer configuration, matches the Google account,
   starts the data-layer handshake, and completes migration.
9. The watch returns to its normal provisioned state.

The matching Google account is one requirement inside the stock GMS
phone-switching setup. It does not replace the GMS connection configuration.

## 2. What OpenBridge currently does

### Discovery

OpenBridge scans Samsung manufacturer data with company IDs `0x0075` and
`0x7500`. It parses the watch mode and derives the BR/EDR address when the
advertisement contains the address key. The selected target is persisted as
`AC:80:FB:B4:52:19`.

The label was previously calculated from each latest advertisement. Mode changes
therefore made the button alternate between:

- **Ask for transfer** for mode 3 or 4, which starts the GATT popup request.
- **Pair watch** for mode 5, which calls `createBond(TRANSPORT_BREDR)`.

The current build keeps **Pair watch** after mode 5 has been observed during a
scan session. This is only a UI stabilization. It does not change the watch
state.

### GATT transfer request

The app implements the non-Samsung type-12 request, MTU 512, service discovery,
CCCD notification setup, and JSON response parsing. It must only run while the
watch advertises mode 3 or 4. It must never send the legacy raw `0x01` reset
byte.

### Bonding

The Pair button calls Android's public bonding API. On Android 17 it requests
`TRANSPORT_BREDR`. It refuses to start if an existing bond remains. The user
must confirm the system passkey dialog if Android shows one.

### Direct data-layer connection

The Connect button currently opens secure RFCOMM to
`5e8945b0-9525-11e3-a5e2-0800200c9a66`, then runs the OpenBridge Wear handshake.
The app asks for the watch account names when its local handshake configuration
has the migration flag set. It then expects the account-control messages and
`SyncStart`.

OpenBridge does not yet reproduce the complete stock GMS
phone-switching configuration or the stock plugin's surrounding connection
control messages.

### Features

The notification and media bridges currently use the project's loopback message
format. The real Watch6 notification and media payloads still require a stock
capture. Tethering has a separate proxy implementation, but it must wait until
the basic stock connection is stable.

## 3. Current evidence

| Area | Evidence | Status |
|---|---|---|
| Stock S21 transfer | The watch logged migration handshake, account matching, and migration success with the matching account | Verified |
| Stock data layer | The stock phone used the watch data-layer UUID and reached an active connection | Verified |
| Stock proxy | The watch requested the legacy Flow service and exchanged proxy traffic | Verified |
| Pixel discovery | OpenBridge has the watch target saved and has observed changing Samsung advertisement modes | Verified |
| Pixel GATT transfer | No intentional Pair/Ask transfer test is recorded in the current session | Unverified |
| Pixel bond | No new successful transfer bond is recorded for the current test | Unverified |
| Pixel direct RFCOMM | Attempts around 02:07 and 02:08 opened RFCOMM and the watch closed the socket shortly afterward | Verified |
| Account check | OpenBridge has not received the watch account list in a verified current transfer run | Unverified |
| Bluetooth availability | Pixel Bluetooth was turned off by `BluetoothAutoOff` at 02:09 | Verified |

The direct RFCOMM result is not an account-mismatch result. The socket closed
before the account-control exchange was observed.

## 4. What must be measured next

The next run must answer these questions in order:

1. Which Samsung advertisement modes does this watch emit while it is connected
   to the S21, while it is ready to transfer, and after the Pixel bonds?
2. Does the non-Samsung GATT popup request produce a type-2 JSON response?
3. Does the watch enter mode 5 after the user starts Transfer watch?
4. Does Android complete a BR/EDR bond with the Pixel?
5. After bonding, does SDP still contain the data-layer UUID?
6. Does the watch accept an RFCOMM socket from the Pixel?
7. Does it accept OpenBridge's first `Connect` message?
8. If it accepts `Connect`, does it send `SyncStart`?
9. If it sends `SyncStart`, which real data-layer paths carry notifications,
   media, volume, and proxy setup?

No feature work should continue until question 6 and question 7 have answers.

## 5. Test sequence

### Phase 0: prepare without touching the watch

1. Keep the S21 available as the rollback phone.
2. Turn the S21 Bluetooth off before the Pixel test.
3. On the Pixel, turn Bluetooth on and disable or extend the system Bluetooth
   auto-off setting. The current device history shows the system turning
   Bluetooth off after roughly two minutes.
4. Do not press Connect, Pair watch, or Ask for transfer yet.
5. Enable full Bluetooth HCI snoop logging and start an unfiltered logcat
   capture. Use a new capture directory.
6. Record the watch firmware, current watch screen, S21 bond state, and Pixel
   bond state.

### Phase 1: discovery only

1. Start the OpenBridge scan.
2. Select the watch once.
3. Leave the scan running for two minutes without pressing an action button.
4. Record every observed advertisement mode, LE address, derived BR address,
   RSSI, and timestamp.
5. Stop the scan.

This phase tests the scanner and the mode interpretation. It must not change
the watch or its bond.

### Phase 2: non-Samsung GATT classification

Run this only while the watch advertises mode 3 or 4.

1. Start a fresh capture.
2. Start the GATT action once.
3. Wait up to 60 seconds.
4. Record the service discovery, CCCD write, exact outbound type-12 frame, any
   inbound type-2 JSON response, and the watch screen.
5. Do not start a second GATT action.

Expected result: a popup response and an instruction to use Transfer watch on
the watch. A timeout is a GATT or watch-state failure. It is not an account
failure.

### Phase 3: watch-side transfer and bond

1. With the S21 Bluetooth still off, use the watch's
   **Settings → General → Transfer watch** action.
2. Wait until the Pixel scan records mode 5.
3. Start a fresh capture.
4. Press **Pair watch** once.
5. Confirm the Android passkey only when both devices show the same value.
6. Wait for `BOND_BONDED`. Do not press Connect yet.
7. Record the bond address and whether Android reports BR/EDR, LE, or dual
   transport.

If bonding fails, stop. Do not repeatedly call `createBond`. Save the HCI and
logcat capture for the pairing failure.

### Phase 4: SDP readiness

Add a small diagnostic operation before the next connection attempt:

1. Call `fetchUuidsWithSdp()` for the bonded watch.
2. Wait for `ACTION_UUID`.
3. Save the complete UUID list.
4. Verify that `5e8945b0...` is present and the SAK setup UUIDs are absent.

If the data-layer UUID is absent, RFCOMM testing is premature. The watch is
still in setup or phone-switching state, or the bond is not the expected one.

### Phase 5: one data-layer attempt

1. Use one RFCOMM attempt only. Disable reconnect retries for this capture.
2. Use the saved bond address and the data-layer UUID from SDP.
3. Capture the RFCOMM channel, service discovery, socket open and close times,
   and all bytes in both directions.
4. Compare the first OpenBridge `Connect` and `SyncStart` messages with the
   stock migration capture.
5. Do not sweep node IDs or handshake fields in the same run. Change one
   variable per later run.

Interpretation:

- Socket closes before any phone bytes: wrong watch state, bond, service role,
  or a watch-side requirement outside the current model.
- Phone sends `Connect`, watch sends no `Connect`: identity, migration state,
  or connection configuration mismatch.
- Both sides exchange `Connect`, then no `SyncStart`: sync-table or migration
  phase mismatch.
- `SyncStart` completes: gate G1 passes and feature capture can begin.

### Phase 6: real feature capture

Only after a stable data-layer session:

1. Capture a notification receive and dismissal.
2. Capture media play, pause, next, and volume commands.
3. Capture the stock connection control paths.
4. Compare the payloads with the current loopback bridge codec.
5. Replace the loopback codec only after the real message boundaries and fields
   are known.

Tethering comes after this phase. It needs its own stock Flow capture and must
not be inferred from a successful data-layer handshake.

## 6. Implementation work after the measured phases

The next code changes should be diagnostic, not speculative:

1. Add an advertisement trace with timestamps and raw manufacturer data.
2. Add explicit UI states for discovery, GATT classification, phone switching,
   bonding, SDP, RFCOMM, and handshake.
3. Add the SDP readiness probe before Connect.
4. Add a one-attempt capture mode that disables reconnect loops.
5. Log the exact reason for every action being enabled.
6. Keep the GATT action and the Pair action separate. Do not make either one
   silently start the other.
7. Add tests for the advertisement mode state machine and the action
   transition rules.

Do not change node IDs, handshake fields, UUIDs, or message framing until the
one-attempt capture identifies which phase fails.

## 7. Decision gate

The project reaches G1 only if a stock, already-provisioned watch accepts a
non-GMS OpenBridge node through the data-layer handshake and holds the session
long enough to exchange `SyncStart`.

- G1 pass: continue with real notification, media, volume, and proxy captures.
- G1 fails before phone bytes: investigate bond, SDP, service role, and the
  watch's migration state.
- G1 fails after `Connect`: sweep one handshake identity variable at a time.
- G1 requires the stock GMS phone-switching configuration: stop the zero-GMS
  path unless a watch-side-compatible replacement can be demonstrated.

The account address is useful for the stock migration comparison. It is not
evidence that the GMS-free OpenBridge path has passed the account stage.
