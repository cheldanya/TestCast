# Recovered behavior inventory

This document records the protocol behavior relevant to TestCast. It is a clean-room specification note, not a copy of the inspected implementation.

## Project boundary

TestCast implements only:

1. A Google Cast receiver.
2. The YouTube-specific DIAL discovery and app-launch integration used alongside that receiver.

The YouTube DIAL component is not a general-purpose DIAL framework. DLNA/DMR, DLNA browsing, AirPlay, SMB and other DIAL applications are outside the project scope and are not planned.

## Runtime lifecycle

- A long-lived Android service owns receiver processes and playback-facing state.
- Multicast and Wi-Fi locks are held while the relevant discovery/receiver components need them.
- Network-state changes are handled separately from the launcher activity.
- Device-name changes must restart the affected advertisement components so the advertised identity remains consistent.
- Cast transport/session lifecycle and YouTube DIAL lifecycle are separate components coordinated by the runtime.

## Cast behavior

The inspected native component contains Cast V2 message types for `CastMessage`, `AuthChallenge`, `AuthResponse` and `DeviceAuthMessage`.

The inspected namespace identifiers include the Cast connection, heartbeat, system, receiver, receiver-discovery, setup and media namespaces. It also contains `urn:x-cast:com.google.youtube.mdx`. The latter is a Cast channel namespace, not the YouTube DIAL service.

The media payload layer includes these request families:

- `GET_STATUS`
- `LOAD`
- `PLAY` / `PAUSE`
- `STOP`
- `SEEK`
- `SET_VOLUME`
- `SET_PLAYBACK_RATE`
- `EDIT_TRACKS_INFO`

The state model distinguishes `IDLE`, `BUFFERING`, `PLAYING` and `PAUSED`. A media session has an incrementing session ID, a remembered position and an idle reason. Load failure, cancellation, completion and buffering timeout are distinct outcomes. Status updates are sent to the requesting sender and can be broadcast to other connected senders.

TestCast's current `CastMediaController` independently implements the first seven request families that the current player can honestly support. Track editing is intentionally rejected until the Media3 track-selection mapper can expose stable Cast track IDs.

## YouTube DIAL behavior

The inspected binary shows a separate YouTube DIAL registration path:

- The registered DIAL application ID is `YouTube`.
- The registration includes the `.youtube.com` domain suffix as an application-origin restriction.
- A DIAL device description is served at `/ssdp/device-desc.xml` with the DIAL device type `urn:dial-multiscreen-org:device:dial:1`.
- The description advertises an `Application-URL` rooted at `/apps/`.
- The YouTube registration constructs an `additionalDataUrl` pointing to the local `/apps/{appId}/dial_data?` endpoint.

These findings establish the YouTube-specific discovery/launch integration target. They do not, by themselves, establish the complete request/response behavior for every YouTube DIAL app-state transition. That behavior must be recovered and tested before the adapter is considered complete.

The DIAL app registration and `urn:x-cast:com.google.youtube.mdx` are separate: one is an HTTP/SSDP launch mechanism, the other is a Cast V2 namespace.

## Playback behavior

- TestCast uses AndroidX Media3 as its first supported playback engine.
- Playback state, current position, duration, seeking, playback rate, volume/mute and load errors are exposed through the Cast media controller.
- The player implementation remains independent of Cast transport so the media state machine can be tested without claiming that the network receiver is complete.

Proprietary native media libraries from the supplied package are not included.

## Reconstruction boundary

The native shared library is ARMv7-only and is used here as an analysis source, not as a runtime dependency. The TestCast implementation must not package it or copy its decompiled source. Protocol behavior is being independently reconstructed from observable structures and tested message flows.

The exact Cast TLS/certificate requirements, complete Device Auth compatibility and remaining YouTube DIAL app-state semantics are not considered solved merely because the corresponding code paths were identified.
