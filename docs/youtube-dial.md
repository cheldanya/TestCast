# YouTube DIAL implementation notes

## Scope

Implement only the DIAL path required to discover and launch the YouTube receiver application. Do not build a generic DIAL application framework and do not add unrelated receiver protocols.

This feature is separate from Cast V2. In particular, `urn:x-cast:com.google.youtube.mdx` belongs to the Cast channel layer; the DIAL integration uses SSDP/HTTP.

## Findings from the supplied native-library analysis

The following behavior is directly visible in the decompiled ARMv7 shared-library listing:

1. A DIAL application entry is registered with the application ID `YouTube`.
2. The registration carries the domain suffix `.youtube.com`, which is used by the app-origin validation path.
3. A DIAL device-description endpoint is exposed at `/ssdp/device-desc.xml`.
4. The device description declares `urn:dial-multiscreen-org:device:dial:1` and includes an `Application-URL` rooted at `/apps/`.
5. The YouTube app registration constructs an `additionalDataUrl` of the form:

   `http://127.0.0.1:{port}/apps/{appId}/dial_data?`

6. The DIAL app server lifecycle is started and stopped separately from Cast message handling.

The source listing also contains a generic DIAL service descriptor whose control/event/SCPD URLs point to a not-found placeholder. Do not mistake that placeholder for a fully implemented generic DIAL control service.

## Clean-room implementation plan

- Implement SSDP discovery and the DIAL device description using TestCast's own device identity and friendly name.
- Advertise the local `Application-URL` for the YouTube app endpoint.
- Implement only the YouTube app resource and its required launch/status behavior.
- Validate allowed origins against the configured YouTube domain suffix.
- Generate the YouTube `additionalDataUrl` from the local address/port and app ID; do not hardcode a loopback URL into responses sent to remote senders unless packet-level behavior confirms that this is required.
- Keep YouTube DIAL lifecycle independent from the Cast V2 listener while sharing the foreground runtime and playback service.

## Still to recover and verify

The strings and registration calls above are not enough to claim a complete YouTube DIAL implementation. Before enabling it, map and test:

- Exact HTTP methods, paths and status codes for YouTube app launch, app-state polling and stop.
- Request-body fields and response XML/JSON shapes.
- The transition mapping between DIAL app state and the Cast/media session.
- SSDP search response headers, USN/NT/LOCATION values, cache timing and byebye behavior.
- Whether the `dial_data` endpoint returns any additional state beyond the URL advertised in the launch response.

No proprietary source, binary, signing key or application resource should be copied into this repository.
