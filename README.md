# TestCast

**Independent Android TV media receiver — clean-room implementation.**

TestCast is a new implementation built around the observable receiver behavior and protocol roles documented during analysis of the supplied Android application package. It does not redistribute decompiled source, application resources, signing material, or native binaries from that package.

## Goals

- Android TV first: remote-control navigation, landscape playback, foreground operation and recovery after network changes.
- One receiver runtime with separately managed protocol adapters.
- A single playback layer based on AndroidX Media3, with protocol-neutral playback state.
- Explicit, testable session handling: request routing, playback status, media tracks, volume, seeking and errors.
- No dependency on closed native media libraries.

## Recovered behavior inventory

| Role | Recovered behavior | Implementation status |
|---|---|---|
| Cast receiver | Sender sessions; media namespace commands; playback status and track metadata | Media controller and session router scaffolded; network/TLS transport not yet connected |
| DLNA renderer (DMR) | Receives media commands from a controller | Planned |
| AirPlay video and mirroring | Video/image receiving and display configuration | Planned |
| AirPlay audio | Audio sessions and latency setting | Planned |
| DIAL | Device discovery and app launch | Planned |
| DLNA media browser/client | Browse remote media servers | Planned |
| SMB browser/client | Browse network shares | Planned |
| Playback | Built-in player, track selection, subtitles, seek, volume and playback-engine fallback | Media3 engine scaffolded |

The supplied build also shows persistent receiver settings, device naming, per-protocol enable switches, boot/network lifecycle handling, Wi-Fi multicast locking and a foreground playback service.

## Architecture

- `app/`: Android TV entry point and foreground runtime.
- `playback/`: Media3-backed playback abstraction.
- `cast/`: Cast media state machine and sender-session routing.
- `runtime/`: lifecycle and protocol coordination.
- `docs/`: recovered behavior inventory and implementation decisions.

The protocol ingress is deliberately not advertised yet. A device that appears in a sender picker but cannot complete TLS, framing, authentication and media control is not considered a working receiver.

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

This initial source baseline establishes the Android TV project and an independently implemented playback/session core. It is not yet a drop-in receiver and does not claim compatibility with every sender. Transport, discovery and protocol-specific integration are tracked separately.
