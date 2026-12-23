# TestCast

**Open-source Android TV receiver focused on Cast and YouTube DIAL.**

TestCast is an independent Android TV implementation with a Media3 playback engine. Its only network receiver roles are Cast protocol compatibility and the YouTube-specific DIAL discovery/launch path.

## Included in 0.4.0-alpha13

| Component | Current implementation |
|---|---|
| Cast TCP/TLS | TLS listener on TCP/8009 with TLS 1.3 and TLS 1.2 compatibility |
| Cast V2 messages | Protobuf envelope codec and four-byte framing |
| Device authentication | Receiver-local RSA/X.509 identity and protobuf challenge response |
| Cast discovery | Android NSD base registration plus the four reference subtype PTR advertisements and wildcard replies to any valid _googlecast._tcp subtype browse; full Cast TXT identity |
| Cast session routing | Bootstrap receiver ID and per-app transport ID routing |
| Cast control | Heartbeat, connection, receiver status, launch/stop and media namespace; valid unknown app IDs use the generic `CrKey` fallback |
| Playback | Media3 / ExoPlayer with asynchronous state callbacks, software-only decoding and container sniffing for ambiguous URLs |
| YouTube DIAL | SSDP discovery and HTTP lifecycle on TCP/8008; forwards the complete DIAL payload and `additionalDataUrl` into an embedded YouTube TV WebView |
| Runtime | Independent Cast / YouTube DIAL switches, foreground service, overlay-permission request and rediscovery after network-interface changes |
| Port recovery | On bind conflicts, optional root-assisted release of TCP/8008, TCP/8009 or UDP/1900 owners limited to third-party app processes |\n| UI | Material 3 Android TV dashboard |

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


## Cast DeviceAuth credential import

The TV dashboard can import a PKCS#12 (`.p12` / `.pfx`) DeviceAuth bundle. The app checks that the RSA private key matches the leaf certificate, checks certificate validity dates, and verifies the signatures and issuer order in the supplied chain. The imported credential is stored in app-private storage and is used only for Cast DeviceAuth; the receiver TLS certificate remains a separate local identity. These structural checks do not establish Google Cast trust: the certificate chain must still terminate at a Cast-trusted issuer.
