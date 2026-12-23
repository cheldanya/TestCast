# TestCast

**Open-source Android TV receiver focused on Cast and YouTube DIAL.**

TestCast is an independent Android TV implementation with a Media3 playback engine. Its only network receiver roles are Cast protocol compatibility and the YouTube-specific DIAL discovery/launch path.

## Included in 0.5.2

| Component | Current implementation |
|---|---|
| Cast TCP/TLS | TLS listener on TCP/8009 with TLS 1.3 and TLS 1.2 compatibility |
| Cast V2 messages | Protobuf envelope codec and four-byte framing |
| Device authentication | Local RSA/X.509 fallback plus optional Shanocast patch import with verified date-windowed credentials |
| Cast discovery | Android NSD base registration plus the four reference subtype PTR advertisements and wildcard replies to any valid _googlecast._tcp subtype browse; full Cast TXT identity |
| Cast session routing | Bootstrap receiver ID and per-app transport ID routing |
| Cast control | Heartbeat, connection, receiver status, launch/stop and media namespace; valid unknown app IDs use the generic `CrKey` fallback |
| Playback | Media3 / ExoPlayer with asynchronous state callbacks, software-first decoding with hardware fallback and container sniffing for ambiguous URLs |
| YouTube DIAL | SSDP discovery and HTTP lifecycle on TCP/8008; forwards the complete DIAL payload and `additionalDataUrl` into an embedded YouTube TV WebView |
| Runtime | Independent Cast / YouTube DIAL switches, foreground service, overlay-permission request and rediscovery after network-interface changes |
| Port recovery | On bind conflicts, optional root-assisted release of TCP/8008, TCP/8009 or UDP/1900 owners limited to third-party app processes |\n| UI | Material 3 Android TV dashboard, dedicated 320×180 dp Leanback banner and refreshed adaptive launcher icon |

No other network protocol families or general media-browser roles are part of the project.

## Compatibility status

This is an alpha receiver implementation, not a certified or universally compatible Cast device. It generates and persists its own local receiver certificate. Senders that require a Google-trusted Cast certificate chain may reject it during Device Authentication. DNS-SD visibility and successful TLS setup alone do not prove that YouTube, VK or Chrome casting will work.

The current media path handles Cast media namespace LOAD, PLAY/PAUSE, STOP, SEEK, volume and playback-rate commands. It still needs end-to-end testing against multiple real senders and media URL types. YouTube DIAL opens the YouTube TV web experience inside the receiver WebView and is limited to the YouTube application. It needs a working Android System WebView/Chromium provider and internet access.

## Build

Requirements: JDK 17+, Android SDK 36, Gradle 9.6.

```bash
gradle test
gradle assembleDebug
```

GitHub Actions builds the debug APK and publishes it as the `TestCast-debug-apk` workflow artifact.

## License

The independent implementation is licensed under MIT. Third-party dependencies retain their respective licenses. No proprietary APK, decompiled source tree, original signing material or inspected native binary is redistributed.

## 0.4.0-alpha12

- Updated the Android TV launcher identity and muted brass UI palette.
- Hide the idle video preview panel until playback is requested.
- Use an Android TV WebView identity for YouTube DIAL and reapply video fit after seek/resize events.


## 0.4.0-alpha13

- Added TLS 1.3 compatibility while retaining TLS 1.2.
- Added explicit Cast launch acknowledgements and canonical receiver/app-availability response fields.
- Moved playback-state callbacks off the player looper to prevent Cast-router lock inversion and UI ANRs.
- Restricted Media3 codec selection to software-only decoders and disabled hardware fallback.
- Ignore the known misleading `audio/x-matroska` label on extensionless VLC HTTP endpoints, allowing Media3 to inspect the actual container.
- Replaced the launcher tile with a minimal Cast vector mark over a graphite-blue gradient and changed native UI text to white.

Alpha13 includes Cast V2 transport compatibility, playback pipeline fixes, and the refreshed Android TV launcher identity.


## Optional Shanocast authentication profile

The TV dashboard can optionally import the original `shanocast.patch` file. The importer extracts its DeviceAuth leaf/intermediate certificates, precomputed RSA signatures, and the matching TLS RSA key. The app reconstructs the exact period-specific TLS peer certificate: serial `0x51c9ac9`, a 48-hour validity window, no `keyUsage` extension, and a self-signature using SHA-1/RSA. These fields are essential: the precomputed DeviceAuth signatures are over the DER bytes of this exact certificate. The importer verifies the current signature against the reconstructed certificate before enabling the profile.

Imported material is encrypted with AES-GCM using an Android Keystore key and remains in app-private storage. No certificates, signatures, or private-key bytes are embedded in the APK or committed to this repository. The import is optional; without an active imported profile the receiver keeps its local TLS/DeviceAuth fallback.

The upstream Shanocast table contains fixed 256-byte signatures for two-day windows beginning 2023-08-15. The patch seeds Open Screen's certificate serial counter at `0x51c9ac6`, creates the root certificate before the intermediate, DeviceAuth leaf and TLS peer certificates, and therefore assigns the TLS peer serial `0x51c9ac9`. It also removes the peer certificate's `keyUsage` extension and switches its X.509 signature from SHA-256 to SHA-1. The certificate validity is two days, aligned with the signature window, so the app rotates the listener to the next certificate/signature pair at each two-day boundary. The profile uses RSA PKCS#1 v1.5 and omits the sender nonce from its precomputed response. Therefore it can answer only nonce-less DeviceAuth challenges using the hash algorithm verified during import. A challenge carrying `sender_nonce`, requesting another signature algorithm, or using another hash algorithm is rejected rather than answered with a mismatched signature. The table has a finite date range; outside it the app returns to the local identity.

This import validates data integrity and signature-to-TLS-certificate matching. It does not imply official Google Cast certification or guarantee that every sender accepts the profile.
