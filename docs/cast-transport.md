# Cast transport implementation boundary

The Cast implementation is split into layers so media behavior can be tested without pretending that transport is complete.

## Current layer

`CastMediaController` accepts decoded JSON media payloads and returns addressed or broadcast responses. `CastSessionRouter` currently handles the media and system namespaces, tracks connected sender IDs and wraps controller output in namespace envelopes.

The controller supports status, load, playback, stop, seek, volume and playback-rate operations. It maintains the media session ID, current position, buffering watchdog, idle reason and supported-command mask. It does not claim support for track editing because the first Media3 adapter does not yet expose stable Cast track IDs.

## Recovered control-plane requirements

The reference binary's Cast handler also implements sender CONNECT/CLOSE lifecycle, heartbeat PING/PONG, Device Auth protobuf handling, receiver application launch/status/availability/volume, and receiver device-information responses. The complete findings and the known/unresolved behaviors are recorded in [cast-control-plane.md](cast-control-plane.md).

The binary also declares `urn:x-cast:com.google.youtube.mdx`. Keep that identifier within the Cast namespace/channel implementation. It is not a substitute for the separate YouTube DIAL HTTP/SSDP app-launch path in [youtube-dial.md](youtube-dial.md).

## Not enabled yet

The following must be implemented and tested before publishing a Cast DNS-SD record:

1. TLS listener and certificate lifecycle.
2. Cast V2 protobuf message framing and parsing.
3. Device-auth challenge/response and sender compatibility tests.
4. Connection, heartbeat, sender-connect/disconnect and namespace routing.
5. Receiver status, launch/availability, setup and device-information responses.
6. YouTube MDX namespace routing.
7. End-to-end tests from at least one browser sender and one mobile sender.

Discovery intentionally remains off until the complete path works. This prevents a false-positive receiver entry that appears selectable but cannot establish a usable media session.
