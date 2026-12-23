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

6. The DIAL app server has its own start/stop lifecycle and its own application registry, separate from Cast message dispatch.
7. App registration is per application ID. The registry stores the app metadata and its allowed domain suffixes; the observed registration adds only YouTube with `.youtube.com`.
8. The app-origin validation path checks the request origin against the registered app's suffix list. An allowed origin is answered with HTTP 200 and an `Access-Control-Allow-Methods` header; a rejected origin receives HTTP 403 `Forbidden`.
9. The app-operation dispatcher looks up the registered app ID and calls its registered application callback. The decompiled listing confirms the callback dispatch, but does not expose enough context to assign every callback to a precise HTTP method/path.
10. The DIAL device-description handler answers `GET /ssdp/device-desc.xml` with HTTP 200, XML content type, a `URLBase`, and an `Application-URL` header pointing to the local `/apps/` root.
11. `OPTIONS` requests are answered with HTTP 200 and the methods `GET, POST, DELETE, OPTIONS`.
12. The device descriptor's DIAL service entry points its control, event and SCPD URLs to `/ssdp/notfound`. A GET to that placeholder returns an empty SCPD action list. It is not evidence of a complete generic DIAL control service.

The `additionalDataUrl` string is built with a loopback host in the reference code. TestCast must verify how that URL is consumed by the YouTube client before deciding whether to reproduce it literally or provide a network-reachable address. Do not silently hardcode loopback into a URL expected to be called by another device.

## Clean-room implementation plan

- Implement SSDP discovery and the DIAL device description using TestCast's own device identity and friendly name.
- Advertise the local `Application-URL` for the YouTube app endpoint.
- Implement only the YouTube app resource and its required launch/status behavior.
- Validate allowed origins against the configured YouTube domain suffix.
- Generate the YouTube `additionalDataUrl` from the DIAL server's configured port and app ID, after confirming the address semantics.
- Keep YouTube DIAL lifecycle independent from the Cast V2 listener while sharing the foreground runtime and playback service.
- Keep the DIAL app registry constrained to the single YouTube application; do not expose a generic third-party app registration API.

## Still to recover and verify

The strings and registration calls above are not enough to claim a complete YouTube DIAL implementation. Before enabling it, map and test:

- Exact HTTP methods, paths and status codes for YouTube app launch, app-state polling and stop.
- Request-body fields and response XML/JSON shapes.
- The transition mapping between DIAL app state and the Cast/media session.
- SSDP search response headers, USN/NT/LOCATION values, cache timing and byebye behavior for this particular DIAL device.
- Whether the `dial_data` endpoint returns any additional state beyond the URL advertised in the launch response.
- Which origin values YouTube actually sends and whether the observed suffix check is sufficient for the required security boundary.

## Decompiled-source navigation

The following locations in the supplied C listing are useful anchors for future re-analysis:

| Area | C listing location |
|---|---|
| YouTube app registration and DIAL server startup | `FUN_0009dc78`, around line 45,577 |
| App-launch metadata and additional-data URL handoff | `FUN_0009ddbc` / `FUN_0009e030`, around lines 45,637–45,712 |
| DIAL server shutdown | `FUN_0009debc`, around line 45,688 |
| DIAL device-description object | `FUN_0012fc40`, around line 193,699 |
| DIAL device/server registration | `FUN_0012f600`, around line 193,261 |
| App registry and domain validation | `FUN_00131efc`, `FUN_00132c2c`, `FUN_00132e04`, `FUN_00132e5c`, around lines 195,198–195,439 |
| HTTP device-description route | `FUN_000aba84`, around line 58,142 |

No proprietary source, binary, signing key or application resource should be copied into this repository.
