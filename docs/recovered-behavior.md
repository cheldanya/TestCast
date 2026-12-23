# Recovered behavior inventory

This note records behavior observed in the supplied decompiled application materials. It is a reconstruction guide, not a copy of the inspected implementation.

## TestCast scope

Only two network-facing functions are in scope:

1. **Cast receiver** — Cast V2 sender sessions, authentication, receiver/media namespaces and playback control.
2. **YouTube DIAL** — the YouTube-specific DIAL discovery and app-launch path.

The native decompilation contains unrelated protocol code because the inspected binary serves a broader application. That code is out of scope and must not be used to expand TestCast. There is no plan for DLNA/DMR, AirPlay, SMB browsing, generic DIAL app launching or media-server browsing.

## Runtime lifecycle

The application materials describe a long-lived service responsible for receiver processes and playback-facing state. They also show foreground operation, network-state handling, boot-related preferences and Wi-Fi multicast locking. TestCast should reproduce only the lifecycle behavior needed by its Cast receiver and YouTube DIAL component.

## Native Cast evidence

The decompiled native library contains Cast protocol structures and generated protobuf-related code, including:

- `castchannel::CastMessage`
- `castchannel::AuthChallenge`
- `castchannel::AuthResponse`
- `castchannel::DeviceAuthMessage`

It also contains Cast namespaces for connection, heartbeat, system, receiver, player messages, media and the YouTube MDX namespace `urn:x-cast:com.google.youtube.mdx`.

These findings establish that the native library contains implementation material for Cast messaging and device authentication. They do not, by themselves, establish that every authentication, certificate-validation or sender-compatibility path has been reconstructed.

## YouTube DIAL evidence

The decompiled library contains a distinct YouTube DIAL server path and DIAL device-description handling, including the DIAL device type:

`urn:dial-multiscreen-org:device:dial:1`

The export also contains a device-description resource path and app-specific DIAL data URL construction. This supports a narrowly scoped YouTube DIAL component; it is not a requirement to build a generic DIAL launcher for arbitrary applications.

## Cast media namespace

The decoded media payload layer includes these request families:

- `GET_STATUS`
- `LOAD`
- `PLAY` / `PAUSE`
- `STOP`
- `SEEK`
- `SET_VOLUME`
- `SET_PLAYBACK_RATE`
- `EDIT_TRACKS_INFO`

The state model distinguishes `IDLE`, `BUFFERING`, `PLAYING` and `PAUSED`. A media session has an incrementing session ID, a remembered position and an idle reason. Load failure, cancellation, completion and buffering timeout are distinct outcomes. Status updates are sent to the requesting sender and broadcast to the other connected senders.

TestCast's current `CastMediaController` independently implements the first seven request families that the current player can honestly support. Track editing is intentionally not advertised until the Media3 track-selection mapper is implemented.

## Reconstruction boundary

The Java and native exports are static analysis artifacts, not proof of working runtime compatibility. The native C export is large and contains many unrelated library functions; analysis must stay focused on Cast and YouTube DIAL. TLS behavior, certificate chains, complete authentication validation, Cast V2 framing, discovery records and the exact sender-specific behavior still require targeted tracing and tests.

TestCast does not import the inspected native binary or claim that these transport and authentication tasks are solved.
