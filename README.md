# PcQuickShare for LineageOS for PCs

Quick Share (formerly Nearby Share) for the microG edition, where Google Play services is not there to
provide it. It sends and receives files, links and text with Android phones and the other Quick Share
devices (Windows and ChromeOS Quick Share, NearDrop, rquickshare) over the local network.

The Google apps edition has Google's own Quick Share inside Google Play services, so the google-apps
add-on hides this app, and the app starts nothing when Google's Quick Share answers on the system.

## What it does

| Piece | How |
| --- | --- |
| Visibility | **Off by default.** In the app window or the Quick Settings tile: No one, or Everyone nearby for 10 minutes (as a phone offers). Contacts and Your devices need the Google account's certificates, so they are not offered. Stored in `Settings.Secure pc_quickshare_visible_until` (epoch ms, 0 = off). |
| Receiving | While visible: a TCP server on a free port and its mDNS service. A device that connects shows a notification with what it sends, its PIN, Accept and Decline (declined with "timed out" after 60 s). Files go to `Download/Quick Share` of the person's user through the MediaStore; links get an Open button; text goes to the clipboard. Progress with Cancel, then a "received" notification. |
| Sending | "Quick Share" in every app's share menu, and "Send files" in the app window. The window lists the visible devices (mDNS) while a Bluetooth LE advertisement wakes nearby phones; pick one, compare the PIN, wait for the other person to accept, see the progress. Closing the window does not stop the transfer. |
| Service | A foreground service (`connectedDevice`) runs only while this computer is visible or a transfer is open. |

## The protocol

Quick Share is Google's Nearby Connections with Nearby Share on top. On the local network:

1. **Discovery.** The receiver publishes the mDNS service `_FC9F5ED42C8A._tcp` (the start of
   SHA256("NearbySharing")). Name: URL-safe base64 of `0x23`, a 4-character endpoint id, `FC 9F 5E`,
   `00 00`. TXT `n`: the endpoint info (device type, 16 random bytes, the name). Phones only publish it
   while they see a BLE advertisement with service data `FC 12 8E 01 42 ...` for UUID `FE2C`, which
   the sender makes.
2. **Connection.** Length-prefixed frames over TCP. CONNECTION_REQUEST, then the UKEY2 handshake
   (ClientInit, ServerInit, ClientFinished; P256_SHA512, next protocol AES_256_CBC-HMAC_SHA256), then
   both send CONNECTION_RESPONSE. Both sides show a 4-digit PIN derived from the UKEY2
   authentication string.
3. **Encrypted channel.** Every following frame is an OfflineFrame inside a D2D message inside a
   SecureMessage (AES-256-CBC + HMAC-SHA256 with sequence numbers). Payloads go in chunks: BYTES
   payloads carry the Nearby Share frames and texts, FILE payloads carry files. Keep-alives every 10 s.
4. **Nearby Share.** Paired key encryption and result (random bytes and UNABLE: there is no Google
   account), the introduction (files and texts with their payload ids), the receiver's answer,
   the payloads, disconnection.

Safety rules of the receiver: nothing listens while it is not visible; nothing is written before the
person accepts; payload ids that the accepted introduction did not announce end the connection;
file names keep only their last segment, without control characters or leading dots, and sizes are
enforced (partial files are deleted); requests to move to another Wi-Fi network (bandwidth upgrade)
are ignored; frames over 5 MiB are refused; at most 4 incoming connections.

## Architecture

```
src/org/lineageos/pcquickshare/
  QuickShare.kt   the app class and the process-wide state (endpoint, open transfers)
  core/           visibility and availability (HSUM and edition guards), this endpoint, Downloads
                  (MediaStore sinks), notifications
  protocol/       endpoint info and mDNS name, length-prefixed frames, UKEY2 and PIN, frame builders,
                  the encrypted channel with the payload layer
  transport/      LAN advertiser (TCP server + mDNS), LAN browser (mDNS + service info callbacks),
                  BLE wake advertisement
  transfer/       incoming and outgoing sessions (stage -> handler maps), states and attachments
  service/        the foreground service and the notification buttons
  ui/             app window, share target, Quick Settings tile, theme
```

- **UKEY2 and the encrypted channel** come from AOSP: `external/rust/beto-rust` (Google's Rust
  UKEY2) through its Java wrapper `ukey2_jni`. Its native half, `libukey2_jni.so`, is the one
  system_server already ships in `/system/lib64`; this platform app loads it from there.
- **The frames** are Google's protobufs from [google/nearby](https://github.com/google/nearby),
  built as the lite Java library `nearby-quickshare-protos-lite` by `external/nearby` (our fork,
  branch `pc`, which only adds its `Android.bp`).
- Platform signed, in `system_ext`, not privileged. `etc/default-permissions-pcquickshare.xml` grants
  notifications, local network access and the Bluetooth advertisement at first boot;
  `etc/preinstalled-packages-pcquickshare.xml` keeps the app off the headless system user.

## Not yet

Bluetooth and Wi-Fi Direct/hotspot transfers (bandwidth upgrade), the hidden mode that becomes
visible when a nearby phone starts sharing, QR code sending, received Wi-Fi networks and apps.

## Checking

No Android build here: `tools/typecheck.sh` generates the protos with the tree's `aprotoc` and
compiles the sources with the tree's Kotlin compiler against the jars of a previous build. Run it only
when building is allowed.

## Credits

- [NearDrop](https://github.com/grishka/NearDrop) by grishka (Unlicense): its protocol
  documentation (`PROTOCOL.md`) is the description this app follows.
- [rquickshare](https://github.com/Martichou/rquickshare) by Martichou (GPL-3.0): read for its
  behaviour (the BLE wake advertisement, the OS type a computer reports). No code from it is used.
- [google/nearby](https://github.com/google/nearby) (Apache-2.0): the Nearby Connections and Nearby
  Share protobufs.
- AOSP [beto-rust](https://android.googlesource.com/platform/external/rust/beto-rust) (Apache-2.0):
  UKEY2 and the D2D channel.
- SafeBreach's QuickShell research (Or Yair, Shmuel Cohen, 2024): the receiver's safety rules.
- Built on [LineageOS](https://lineageos.org/) and the [Android Open Source Project](https://source.android.com/).

Quick Share is a trademark of its owners; this app is not made by or affiliated with Google or Samsung.

License: Apache-2.0 (`LICENSE`).
