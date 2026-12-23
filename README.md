# TestCast

**Android TV first: an independent Cast receiver with YouTube DIAL launch support.**

TestCast is a clean-room implementation based on observable protocol behavior and a documented analysis of a supplied Android receiver package. It does not redistribute decompiled source, application resources, signing material or native binaries.

## Project scope

Only two network-facing receiver roles are in scope:

1. **Google Cast receiver** — Cast discovery, Cast V2 transport and authentication, sender sessions, receiver/media namespaces and playback through AndroidX Media3.
2. **YouTube DIAL integration** — the DIAL discovery and app-launch path needed for the YouTube receiver only. This is not a general-purpose DIAL framework and does not promise launch support for arbitrary DIAL applications.

The Cast namespace `urn:x-cast:com.google.youtube.mdx` is part of the Cast channel layer. It is distinct from the separate YouTube DIAL/SSDP launch path.

### Explicitly out of scope

DLNA/DMR, DLNA media browsing, AirPlay video/audio/mirroring, SMB browsing and generic DIAL support for third-party applications are not planned.

## Goals

- Android TV first: remote-control navigation, landscape playback, foreground operation and recovery after network changes.
- One receiver runtime, with Cast and YouTube DIAL components having explicit lifecycle boundaries.
- One AndroidX Media3 playback layer with protocol-neutral playback state.
- Testable Cast session handling: request routing, playback status, volume, seeking, errors and sender lifecycle.
- No dependency on closed native media libraries.

## Recovered behavior inventory

| Component | Observed behavior | TestCast status |
|---|---|---|
| Cast discovery | `_googlecast._tcp` DNS-SD registration and Cast TXT/device identity | Not enabled; discovery waits for a working transport |
| Cast V2 | Connection, heartbeat, system, receiver and media channel roles; Device Auth protobuf messages | Transport/authentication not yet connected |
| Cast media | `GET_STATUS`, `LOAD`, `PLAY`, `PAUSE`, `STOP`, `SEEK`, volume and playback-rate handling | Media controller and session router scaffolded |
| YouTube DIAL | DIAL SSDP device description, YouTube app registration, YouTube-domain restriction and local `dial_data` URL | Behavior mapped; clean-room DIAL adapter not yet implemented |
| Playback | Built-in player, prepare/buffering state, position, duration, volume and playback controls | Media3 engine scaffolded |

The reference library also contains identifiers for the Cast YouTube MDX namespace. That identifier is recorded as Cast-channel evidence; it does not expand the project into additional receiver protocols.

## Architecture

- `app/`: Android TV entry point.
- `playback/`: Media3-backed playback abstraction.
- `cast/`: Cast channel transport, session routing and media state machine.
- `dial/youtube/`: YouTube-only DIAL discovery and launch integration.
- `runtime/`: foreground service and lifecycle coordination.
- `docs/`: recovered behavior inventory and implementation decisions.

The Cast receiver must not publish a DNS-SD record until TLS, Cast V2 framing, authentication and the required namespaces work end to end. A selectable but unusable receiver entry is not considered a completed milestone.

YouTube DIAL remains a separate launch path. Its implementation must stay limited to the YouTube application and must not silently grow into a generic DIAL application platform.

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

This source baseline establishes the Android TV project and an independent playback/session core. Cast media handling exists above the transport layer, but Cast TLS, protobuf framing, Device Auth and discovery are not yet integrated. YouTube DIAL behavior has been partially mapped from the provided binary, but the clean-room SSDP and YouTube app-launch endpoints still need implementation and tests.
