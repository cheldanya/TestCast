# Cast control-plane recovery

This note records behaviors directly visible in the supplied decompiled ARMv7 shared-library listing. It is a reconstruction map, not source-code reuse. TestCast must implement the behavior independently.

## Namespace inventory

The binary's Cast namespace table includes:

| Namespace | Observed role | Priority |
|---|---|---|
| `urn:x-cast:com.google.cast.tp.connection` | Sender CONNECT/CLOSE and transport connection lifecycle | Core |
| `urn:x-cast:com.google.cast.tp.heartbeat` | PING/PONG liveness | Core |
| `urn:x-cast:com.google.cast.system` | Sender connected/disconnected events | Core |
| `urn:x-cast:com.google.cast.receiver` | Receiver status, application availability, launch and volume | Core |
| `urn:x-cast:com.google.cast.receiver.discovery` | Device-information response | Compatibility |
| `urn:x-cast:com.google.cast.media` | Media commands and status | Core |
| `urn:x-cast:com.google.cast.setup` | Eureka/setup information | Compatibility |
| `urn:x-cast:com.google.youtube.mdx` | YouTube Cast/MDX channel | YouTube integration |
| `urn:x-cast:com.google.cast.proximity` | Proximity request/response | Deferred |
| `urn:x-cast:com.google.cast.multizone` | Multi-zone status/group requests | Deferred |
| `urn:x-cast:com.google.cast.player.message` | Player-message extension | Not needed for first receiver path |
| `urn:x-cast:com.google.cast.debugoverlay`, `cac`, `sse` | Additional compiled extension namespace constants | Not needed for first receiver path |

The presence of a namespace constant does not prove that every command in that namespace is necessary for YouTube or ordinary Cast playback. Implement the Core path first and add compatibility extensions only when a sender trace requires them.

## Connection and sender lifecycle

The message dispatcher distinguishes the connection namespace and recognizes:

- `CONNECT`: creates/associates a sender session and sends a `CONNECTED` response.
- `CLOSE`: removes the matching sender session.
- It publishes `senderconnected` and `senderdisconnected` system events with the affected `senderId`.
- The connected event copies `userAgent` from sender metadata when present; the disconnected event copies `reason` when present.

The receiver tracks sender sessions independently. A decoded media JSON router alone is insufficient: TestCast needs a transport-level sender registry and connection lifecycle before media messages can be routed reliably.

## Heartbeat

The heartbeat handler parses the JSON payload and replies to `PING` with `PONG` on the same heartbeat namespace. This is a separate control-plane operation, not a media command.

## Device authentication

The native code contains protobuf message types `CastMessage`, `AuthChallenge`, `AuthResponse`, `AuthError` and `DeviceAuthMessage`. The dispatcher parses the device-auth message and delegates challenge handling to the authentication/credential provider before sending its response.

The decompiled listing establishes the message types and dispatch point, but it does not by itself prove a complete Google-trusted certificate chain or which private identity a sender will accept. TestCast must use its own identity and test the challenge/response against actual sender implementations; it must not copy credentials from the reference binary.

## Receiver namespace commands

The receiver handler visibly recognizes these requests:

| Request | Observed behavior |
|---|---|
| `GET_STATUS` | Sends `RECEIVER_STATUS`. |
| `GET_APP_AVAILABILITY` | Reads the requested `appId` values and returns `APP_AVAILABLE` or `APP_UNAVAILABLE` per app. |
| `SET_VOLUME` | Updates volume `level` and/or `muted`, then emits an updated `RECEIVER_STATUS`. |
| `LAUNCH` | Looks up the requested `appId`; missing app produces `LAUNCH_ERROR` with `NOT_FOUND`; a successful launch creates application/session state and emits a ready response plus receiver status. |

The success response contains an application object with fields including `applicationId`, `applicationName`, `sessionId`, `launchingSenderId`, and optional version/system-version values.

The generated `RECEIVER_STATUS` includes the current `applications` array, `isActiveInput`, and `volume`. A running application entry contains `appId`, `displayName`, `namespaces`, `sessionId`, `statusText`, `transportId` and `isIdleScreen`.

One additional receiver request branch is present in the decompilation but its command string remains an unresolved data reference in this listing. It is deliberately not guessed here.

## Receiver discovery and setup information

The receiver-discovery handler recognizes `GET_DEVICE_INFO` and returns `DEVICE_INFO`. The populated fields include:

- `deviceCapabilities`
- `controlNotifications`
- `deviceIconUrl`
- `deviceId`
- `deviceModel`
- `friendlyName`
- `receiverMetricsId`
- `wifiProximityId`

The setup namespace includes an `eureka_info` request path and creates a response containing request/response status fields and device information. This is distinct from the DIAL HTTP device-description endpoint.

## YouTube MDX is a Cast channel

The binary registers `urn:x-cast:com.google.youtube.mdx` as a Cast namespace. Its state callback path reads `ready`, active namespace data, and—on a separate update path—`statusText` and `dialData`. This remains part of Cast V2 message routing. It is not the SSDP/HTTP DIAL launch mechanism described in `youtube-dial.md`.

## TestCast implementation gaps

The current TestCast code has only a media controller and a minimal media/system router. It still needs:

1. Cast V2 protobuf framing and a TLS listener.
2. Sender-aware CONNECT/CLOSE lifecycle and system events.
3. Heartbeat PING/PONG.
4. Device Auth protobuf parsing and a tested credential response.
5. Receiver namespace state machine and `RECEIVER_STATUS` serialization.
6. Receiver discovery `GET_DEVICE_INFO`.
7. YouTube MDX namespace routing.
8. End-to-end tests for browser/mobile sender behavior.

Discovery must remain disabled until these pieces can complete a usable session.
