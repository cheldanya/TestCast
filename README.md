# TestCast

**Independent Android TV Cast receiver with YouTube DIAL support.**

TestCast is a clean-room Android TV implementation focused on two functions only: a Google Cast receiver and the YouTube-specific DIAL launch/discovery path. It does not redistribute inspected application source, resources, signing material or native binaries.

## Scope

| Component | Purpose | Status |
|---|---|---|
| Cast receiver | Sender sessions, Cast V2 messaging, authentication, receiver/media namespaces and playback control | Media controller and session-router scaffold exist; network transport, TLS, framing, authentication and discovery remain to be integrated |
| YouTube DIAL | YouTube-specific DIAL discovery, device description and app-launch path | Planned; the supplied native decompilation contains a distinct YouTube DIAL service and DIAL device-description handling |
| Playback | Built-in Android playback, position, seek, volume and track state | Media3 playback abstraction scaffolded |

No other receiver or network-media protocols are in scope. In particular, TestCast is not intended to implement DLNA/DMR, AirPlay, SMB browsing, a general-purpose DIAL app launcher or a media-server browser.

## Goals

- Android TV first: remote-control navigation, landscape playback, foreground operation and recovery after network changes.
- A Cast-focused receiver runtime, with YouTube DIAL kept as a separate, narrowly scoped launch/discovery component.
- A single playback layer based on AndroidX Media3.
- Explicit, testable Cast session handling: request routing, playback status, media tracks, volume, seeking and errors.
- No dependency on closed native media libraries.

## Architecture

- `app/`: Android TV entry point and foreground runtime.
- `playback/`: Media3-backed playback abstraction.
- `cast/`: Cast session routing and media state machine.
- `youtube-dial/`: planned YouTube-specific DIAL discovery and launch path.
- `runtime/`: application lifecycle and shared service coordination.
- `docs/`: recovered behavior inventory and implementation decisions.

The receiver is not considered functional merely because it appears in a sender picker. A working Cast implementation must complete transport, TLS, Cast V2 framing, authentication and media control.

## Build

Requirements: JDK 17+, Android SDK 36, Gradle 9.6.

```bash
gradle test
gradle assembleDebug
```

Open the repository in a current Android Studio installation and let it install the required SDK components.

## License

The new implementation is licensed under MIT. Third-party dependencies retain their respective licenses. No proprietary APK, decompiled source tree, private key or native media library is part of this repository.

## Development status

This source baseline establishes the Android TV project and an independently implemented playback/session core. It is not yet a drop-in Cast receiver. Cast transport, TLS, framing, authentication and discovery are still separate integration tasks; YouTube DIAL is planned and remains a distinct component.
