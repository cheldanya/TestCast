# Cast transport implementation boundary

The Cast implementation is split into layers so media behavior can be tested without pretending that transport is complete.

## Current layer

`CastMediaController` accepts decoded JSON media payloads and returns addressed or broadcast responses. `CastSessionRouter` handles media and system messages, tracks connected sender IDs and wraps controller output in namespace envelopes.

The controller supports status, load, playback, stop, seek, volume and playback-rate operations. It maintains the media session ID, current position, buffering watchdog, idle reason and supported-command mask. It does not claim support for track editing because the first Media3 adapter does not yet expose stable Cast track IDs.

The inspected native component also declares `urn:x-cast:com.google.youtube.mdx`. Keep that identifier within the Cast namespace/channel implementation. It is not a substitute for the separate YouTube DIAL HTTP/SSDP app-launch path.

## Not enabled yet

The following must be implemented and tested before publishing a Cast DNS-SD record:

1. TLS listener and certificate lifecycle.
2. Cast V2 protobuf message framing and parsing.
3. Device-auth challenge/response and sender compatibility tests.
4. Connection, heartbeat, sender-connect/disconnect and namespace routing.
5. Setup/status namespaces and device information responses.
6. End-to-end tests from at least one browser sender and one mobile sender.

Discovery intentionally remains off until the complete path works. This prevents a false-positive receiver entry that appears selectable but cannot establish a usable media session.
