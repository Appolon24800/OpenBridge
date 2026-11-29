/**
 * OpenBridge feature bridges (placeholder; see ../../../../../../README.md).
 *
 * <p>Intended content (docs/porting/port-inventory.md §4, §7 step 6): notification, media + volume and call
 * bridges. Each bridge is a PlatformSource (Android API capture, e.g. NotificationListenerService events)
 * plus a Codec (the wire format from S0.1/S0.2), and talks to :core:datalayer through a narrow MessageSender.
 */
package org.openbridge.bridges;
