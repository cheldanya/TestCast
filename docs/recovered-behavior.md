# Recovered behavior inventory

This note records observable architecture and behavior from the supplied APK and its decompiled inspection archive. It is a specification note, not a copy of the inspected implementation.

## Runtime lifecycle

- A long-lived service owns receiver processes and playback-facing state.
- The service takes Wi-Fi multicast and Wi-Fi locks while discovery/receiver components need them.
- Network-state changes are handled separately from the launcher activity.
- The app has an auto-run preference and responds to boot/package-update events when enabled.
- Protocols can be enabled and disabled independently; stopping one protocol does not require stopping every other protocol.
- Device-name changes restart the relevant advertising/runtime components so their network identity stays consistent.

## Independent receiver roles

The settings model exposes separate toggles for:

1. Cast receiving.
2. DLNA renderer / DMR.
3. AirPlay video and screen mirroring.
4. AirPlay audio.
5. DIAL launch/discovery.
6. DLNA DMP browsing.
7. SMB share browsing.

This separation is retained in the TestCast architecture. A protocol adapter must own its own lifecycle, advertisement and session state.

## Playback behavior

- The original app has multiple player paths and can select a playback engine independently for Cast, DLNA and AirPlay.
- Its newer playback bridge uses a prepare watchdog and can abandon a player that fails before entering a playing state.
- Seeking, current-position reporting, duration reporting, playback-rate control, volume/mute and track metadata are handled above the player implementation.
- Track metadata has stable IDs, media type, language, display name, content URL and MIME type. Language selection compares normalized language codes and avoids activating more than one audio track.
- HLS master-playlist handling considers alternate audio renditions and variant counts rather than assuming the first playlist is the only one.

TestCast uses Media3 as the first supported playback engine. Proprietary native media libraries from the supplied package are not included.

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

## Known reconstruction boundary

The supplied archive does not contain a complete independent source implementation of every network protocol. Significant receiver functionality is delegated to native code and/or opaque dependencies. Therefore the exact TLS behavior, all discovery TXT fields, authentication flow, framing implementation and several media-specific paths cannot be established from the visible Java layer alone. TestCast does not import that binary or claim those behaviors are solved.
