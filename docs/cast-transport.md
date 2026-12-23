# Cast transport and playback

This document describes the current independent implementation and the compatibility boundaries found during analysis of the supplied Java and native decompilation.

## Current Cast path

1. TCP listener accepts a TLS connection on port 8009.
2. The Cast V2 codec reads a four-byte network-order frame length and decodes the protobuf `CastMessage`.
3. Binary Device Authentication messages are parsed and answered using a locally persisted RSA identity.
4. Logical connection and heartbeat messages are handled.
5. The receiver responds to status and app-availability requests and creates a per-application `transportId` when an app is launched.
6. Media namespace JSON messages are routed to the Cast media controller.
7. The controller drives Media3 / ExoPlayer and sends the resulting media status to the sender(s).

The bootstrap receiver channel and an active application's transport channel are distinct. Replies to messages addressed to the app transport must use that transport ID as their source; using the bootstrap receiver ID for every reply breaks the sender's logical channel.

## Playback thread ownership

The Cast socket loop runs on a worker thread. ExoPlayer is created on the Android main looper. All Media3 reads and commands are therefore synchronously marshalled to the player's owning looper. This avoids invoking ExoPlayer from the TLS socket thread.

Before playback, the media controller selects the first URL from a Cast `contentId` containing multiple fallback URLs separated by a pipe, comma, whitespace or an `or` token. This mirrors the observed fallback-selection behavior in the Android source.

HTTP playback uses Media3's HTTP data source with redirects enabled and explicit connect/read timeouts. Playback exceptions are written to the `TestCast/Media3` log tag, with the media URL logged without query parameters.

## Discovery

The Cast adapter registers `_googlecast._tcp.` through Android NSD with receiver identity, protocol version, capabilities, friendly name and model TXT values. The service holds a Wi-Fi multicast lock while either Cast discovery or YouTube DIAL is active.

NSD success is reported separately from TCP listener status. A failed registration stores its error and logs the registration callback. A network-interface/IP change schedules a restart of only the currently enabled receiver services so announcements are rebound to the new network.

## Device Authentication schema findings

The native protobuf decompilation establishes the relevant Cast field numbers:

- `AuthChallenge`: field 1 is the signature algorithm (default RSASSA-PKCS1-v1_5), field 2 is the sender nonce, and field 3 is the hash algorithm (default SHA-1).
- `DeviceAuthMessage`: field 1 is the challenge, field 2 is the response, and field 3 is an error.
- `AuthResponse`: field 1 is the signature, field 2 is the client-auth certificate, field 3 carries intermediate certificates, field 4 is the signature algorithm, field 5 is the sender nonce, field 6 is the hash algorithm, and field 7 is the CRL.

The implementation signs the sender nonce concatenated with the TLS peer certificate DER. The generated identity is still only a local self-signed identity: the same local certificate is currently placed in `client_auth_certificate`, so it does not provide the Google-trusted Cast device certificate chain required by strict official senders. Correct protobuf field mapping is necessary, but it does not replace that trusted platform identity.

## YouTube DIAL

The separate YouTube DIAL adapter provides SSDP discovery, a device description and YouTube-specific app lifecycle endpoints on TCP/8008. It does not expose a generic DIAL launcher for arbitrary applications.

## Known limitations and next validation

- Verify discovery TXT values and app availability against packet captures from VLC, VK and at least one browser sender.
- Validate the local certificate response against sender DeviceAuth checks; self-signing does not establish Google trust.
- Test Cast LOAD with HTTP, HTTPS, redirects, authorization headers and common streaming types.
- Implement remaining sender-specific Cast status and media fields when captured traffic demonstrates they are required.
- The full web-based Cast media receiver shell observed in the decompilation is not yet reproduced. TestCast currently uses its own Media3 playback path.
