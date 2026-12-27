# TestCast

**Open-source Android TV receiver focused on local-network Cast playback and YouTube DIAL.**

TestCast is an independent Android TV implementation with a Media3 playback engine. Its only network receiver roles are Cast protocol compatibility and the YouTube-specific DIAL discovery/launch path.

## Current implementation (0.9.0 prerelease)

| Component | Current implementation |
|---|---|
| Cast TCP/TLS | TLS listener on TCP/8009 with TLS 1.3 and TLS 1.2 compatibility |
| Cast V2 messages | Protobuf envelope codec and four-byte framing |
| Device authentication | Local RSA/X.509 fallback or pinned Cast JSON bundle import with verified date-windowed credentials |
| Cast discovery | Android NSD base registration plus the four reference subtype PTR advertisements and wildcard replies to any valid _googlecast._tcp subtype browse; full Cast TXT identity |
| Cast session routing | Bootstrap receiver ID and per-app transport ID routing |
| Cast control | Heartbeat, connection, receiver status, launch/stop and media namespace; valid unknown app IDs use the generic `CrKey` fallback |
| Playback | Hybrid Media3 + browser backend: Media3 for direct media, WebView for HTML/JavaScript players, MSE and blob-backed page playback; unified Cast state reports PAUSED accurately |
| YouTube DIAL | SSDP discovery and HTTP lifecycle on TCP/8008; forwards the complete DIAL payload and `additionalDataUrl` into an embedded YouTube TV WebView |
| Runtime | Independent Cast / YouTube DIAL switches, foreground service, overlay-permission request and rediscovery after network-interface changes |
| Port recovery | On bind conflicts, optional root-assisted release of TCP/8008, TCP/8009 or UDP/1900 owners limited to third-party app processes |
| UI | Material 3 Android TV dashboard, editable SVG branding masters and scalable native VectorDrawable Leanback banner / launcher icon |

No other network protocol families or general media-browser roles are part of the project.

## 0.9.0 prerelease (build 91)

- Make Media3 commands asynchronous at the Cast boundary and expose cached playback state so STOP/CLOSE and playback callbacks cannot deadlock the session router while waiting for the UI/player looper.
- Route Cast app messages addressed to either `sessionId` or `transportId`; advertise the same app route for compatibility with senders that use the session UUID as the destination.
- Send the platform receiver's launch handshake in the expected order: running receiver status, `LAUNCH_STATUS`, then request-correlated receiver status.
- Fall back to the WebView backend once when direct HTTP(S) media playback fails; cap stalled media reads so a broken stream does not hold the Cast session indefinitely.
- Correct the VK Cast app ID `07A4434E`: it is no longer misclassified as YouTube/DIAL and is handled by the generic Cast receiver fallback.
- Advertise the Connect SDK custom namespace used by clients such as Web Video Caster; diagnostics record only message types and JSON key names.
- Forward a bounded allowlist of sender-provided HTTP headers from Cast media custom data to Media3 and WebView. Parse Web Video Caster's documented string-pair header arrays and its `android.media.intent.extra.HTTP_HEADERS` bundle key as well as object maps; Cookie and Authorization remain host-scoped and header values are never written to logs.
- Derive the default Cast-style HTTP and WebView User-Agent from the installed Android System WebView Chromium version instead of a stale hard-coded Chrome/131 token. A sender-provided User-Agent takes precedence for that session. The diagnostic log records the detected Chromium version.
- Support full-page browser playback when a Cast LOAD explicitly carries a page URL (for example `customData.pageUrl`) or a valid Referer. If direct media fails, the browser backend opens that page rather than trying to decode the same broken CDN URL. Sender cookies are installed in the WebView cookie jar for the original media host so page-loaded media elements can reuse them.
- Full-page playback is a receiver-side WebView capability, not Chrome tab mirroring. When a sender transmits only a CDN media URL and no source-page URL or Referer, the original website cannot be reconstructed from the media URL alone.
- Replace the Leanback banner with a visually distinct `drawable-nodpi/tv_banner_091.xml` and reference the new resource ID from both application and activity metadata, avoiding the duplicated legacy artwork and helping Android TV refresh its cached launcher banner.
- Set Android version to 0.9.0 (`versionCode` 91). The Release variant keeps the main package ID `io.github.cheldanya.testcast`; Debug remains isolated as `io.github.cheldanya.testcast.preview`.
- Add optional permanent release signing through GitHub Actions secrets. The private keystore must be backed up offline and must never be committed to the repository.

## 0.7.8

- Make playback position/duration snapshots non-blocking for Cast status polling. The session router no longer waits synchronously for ExoPlayer's main looper while holding its routing lock; cached snapshots refresh on the player looper once per second and reset on new media/STOP.
- Refresh the launcher icon with a cleaner TV-screen/play mark and a restrained cyan/gold accent.

## 0.7.7

- Pass the URL-derived effective MIME type through the Cast playback contract, so JSON-wrapped descriptors resolve to the right HLS/DASH/video decoder even when the sender labels the wrapper `application/json`.
- Stop logging HTTP response bodies: HLS playlists can contain time-limited signed segment URLs. Diagnostics now record response status, content type, server and body size only; Referer/Origin logs are reduced to scheme and host.

## 0.7.6

- Set a strict 20-second deadline for Cast/Media3 buffering, browser page loading and browser playback stalls. A stalled attempt now fails and closes instead of leaving the receiver in an indefinite loading state.
- Start the Cast JSON SAF picker in the primary Downloads folder when the Android document provider supports an initial URI.
- Resolve HTTP(S) media URLs nested inside common JSON contentId descriptors; reject nested YouTube page URLs for Cast/DIAL separation and ignore the wrapper's `application/json` MIME when selecting a media decoder.
- Add regression tests for JSON-wrapped media URLs, YouTube URLs nested in descriptors and the 20-second buffering deadline.

## 0.7.5

- CI debug builds use the isolated Android package ID `io.github.cheldanya.testcast.preview` and display as TestCast Preview. This allows preview APKs signed by ephemeral CI debug keys to coexist with the stable installation rather than requiring an uninstall that could erase the imported Cast credential profile.
- The preview receiver advertises the distinct default device name `TestCast Preview`; keep only one TestCast receiver active at a time because both versions listen on the same Cast/DIAL ports.

## 0.7.4

- Marked the Hybrid playback router with Media3's required UnstableApi opt-in; the router references the Media3 implementation adapter but keeps the protocol-facing PlaybackEngine contract backend-neutral.

## 0.7.3

- Restored the original escaped JSON payloads in the multi-sender fan-out regression test while retaining the new PAUSED status test.

## 0.7.2

- Corrected the Media3 state accessor after introducing explicit PAUSED reporting.
- Start the browser load watchdog as soon as the main document begins loading; stop polling cleanly after a fatal page or renderer error.
- Keep WebView resumed when returning to an HTML fullscreen video surface, and correct the Cast status regression test string escaping.

## 0.7.1

- Made the browser backend injectable through the protocol-neutral playback contract so routing and state transitions can be unit-tested without Android WebView.
- Added explicit PAUSED reporting for Media3 and browser media, including initial loads requested with autoplay disabled.
- Re-applies volume, mute and playback-rate settings when HTML pages create or replace media elements; prevents stale WebView callbacks from accessing a detached view.
- Deduplicates repeated browser state callbacks, reports prolonged page-load/playback stalls, and lets the TV Back key leave HTML fullscreen before ending the Cast session.
- Added regression coverage for JavaScript-only HTML routing and Cast PAUSED status.

## 0.7.0

- Added a shared playback router that keeps Media3 as the primary direct-media engine and routes HTML receiver pages to a dedicated WebView backend.
- HTML pages with no statically discoverable stream now fall back to Chromium/WebView, enabling site JavaScript, HTMLMediaElement, MediaSource Extensions (MSE), and blob-backed players when supported by the installed WebView provider.
- Cast PLAY/PAUSE/STOP/SEEK/VOLUME/MUTE/RATE commands are forwarded through the same PlaybackEngine contract to the active backend.
- The WebView backend has no JavaScript-to-native bridge, blocks file/content access and mixed content, rejects TLS errors, denies page permission requests, preserves the app WebView cookie store, supports the configured SOCKS5 proxy when the provider exposes proxy override, and limits top-level navigation to HTTP(S).
- Browser media state is sampled through evaluateJavascript results; cross-origin iframe content remains subject to the browser same-origin policy. WebView/DRM capabilities vary by system provider and are not guaranteed.

## 0.6.10

- Expanded static media extraction to `embed` and `object` elements, including `object[data]` and declared MIME types.
- Added support for common player-container attributes such as `data-video-url`, `data-stream`, and `data-url`, while accepting generic-container candidates only when the URL or MIME identifies media.
- Fixed iframe wrappers that point directly to a media URL so the resolver selects the stream instead of unnecessarily requesting it as an HTML page.
- Added regression tests for embed/object sources, generic-container false positives, and direct-media iframes.

## 0.6.9

- Added static discovery for Open Graph video/audio metadata and Twitter player stream URLs, including separately declared MIME types.
- Added HTML5 `audio` source parsing alongside `video` and iframe extraction.
- Added regression tests for metadata order, typed extensionless streams, and source-priority behavior.
- JavaScript-only players, MediaSource Extensions (MSE), blob URLs and DRM are still not handled by the static resolver; a browser-backed playback engine remains a major 1.0.0 milestone.

## 0.6.8

- Expanded static HTML media extraction to handle unquoted URLs, `data-src`, `data-file`, `data-hls`, `data-video`, and `srcset` video candidates.
- Preserve declared source MIME types for extensionless video URLs so Media3 receives a useful format hint instead of relying only on container sniffing.
- Added regression tests for unquoted attributes, `srcset`, and extensionless typed sources; JavaScript-only players, MSE/blob URLs and DRM remain outside the static resolver and require a browser playback backend.

## 0.6.7

- Made Cast STOP/CLOSE and sender socket-close handling owner-aware, including senders whose app-launch ID differs from the media transport sender; stale sockets can no longer close a replacement connection.
- Added editable SVG source masters for the launcher icon and Android TV banner, with native Android VectorDrawable resources used by the launcher.
- Reworked the Android TV banner into a clean 16:9 graphite/navy composition with a cyan Cast/play mark and a restrained TestCast wordmark; removed the superseded brass-accent artwork.
- Kept the adaptive launcher icon aligned with the same screen/play/Cast identity.
- Set the Material theme accent to cool blue at theme creation so permission-dialog actions do not flash the platform's default tint before styling.
- Restored opt-in diagnostic file capture (off by default), HLS playlist support through Media3, and playback-surface closure when the owning Cast sender disconnects or sends STOP/CLOSE.

## Compatibility status

This is an alpha receiver implementation, not a certified or universally compatible Cast device. It generates and persists its own local receiver certificate. Senders that require a Google-trusted Cast certificate chain may reject it during Device Authentication. DNS-SD visibility and successful TLS setup alone do not prove that YouTube, VK or Chrome casting will work.

The current media path handles Cast media namespace LOAD, PLAY/PAUSE, STOP, SEEK, volume and playback-rate commands. It still needs end-to-end testing against multiple real senders and media URL types. Full source-page playback requires the sender to transmit a page URL or Referer; an extracted media URL alone is insufficient to identify its parent page. Cookie transfer is host-scoped and depends on WebView's cookie policy, SameSite rules and the sender actually providing the cookie header. YouTube DIAL opens the YouTube TV web experience inside the receiver WebView and is limited to the YouTube application. It needs a working Android System WebView/Chromium provider and internet access.

## Build

Requirements: JDK 17+, Android SDK 36, Gradle 9.6.

```bash
gradle test
gradle assembleDebug
```

GitHub Actions always builds the isolated debug preview APK (`io.github.cheldanya.testcast.preview`) as `TestCast-debug-apk`. When all four release-signing secrets below are configured, it also builds and uploads the signed Release APK using the main package ID as `TestCast-0.9.0-prerelease-main-package`.

Configure these repository Actions secrets:

- `RELEASE_KEYSTORE_BASE64`
- `RELEASE_STORE_PASSWORD`
- `RELEASE_KEY_ALIAS`
- `RELEASE_KEY_PASSWORD`

Create the base64 value from the private PKCS12 keystore with `base64 -w0 testcast-release.p12`. Do not commit the keystore or credentials. Losing the signing key prevents future in-place updates; replacing it breaks Android signature continuity.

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


## Cast JSON authentication bundle (0.5.5)

The TV dashboard also imports the experimental `bundle-through-2030-12-06.json` manifest distributed by the Cast Audio Receiver Lab. The importer accepts the `cpu`, `ica` and `certs[]` PEM/Base64 schema, checks the pinned release SHA-256, verifies the DeviceAuth certificate chain, validates every TLS private-key/certificate pair and both precomputed RSA signatures for every date window, and selects the TLS certificate valid at the current device time.

The JSON bundle is encrypted with AES-GCM under an Android Keystore key and stored only in app-private storage. It is not downloaded automatically, embedded in the APK, written to logs, committed to this repository, or uploaded to CI. The imported Cast JSON profile is the only supported imported DeviceAuth identity. The selected profile uses the matching TLS certificate/private key and precomputed DeviceAuth signature, ignores `sender_nonce`, and supports RSA PKCS#1 v1.5 with SHA-1 or SHA-256 as requested by the sender.

This is an experimental third-party interoperability credential bundle. Passing local certificate/signature checks does not guarantee Google trust, non-revocation, certification, or acceptance by every Cast sender. Its publisher can withdraw or replace the release; the importer currently pins the published 2026.09.20 artifact by SHA-256.
