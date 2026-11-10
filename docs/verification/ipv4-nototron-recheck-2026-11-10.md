# IPv4 VPN and Nototron recheck — 2026-11-10

## Result

Read-only diagnostics around 15:07–15:17 Moscow time. The working replacement
VPN remained connected. No DNS, firewall, routing, VPN profile, application or
server-service configuration was changed. No support message was sent and no
paid action was taken.

The current failure affects the path to public IPv4 `89.125.86.185` before
TLS or VLESS authentication. It is reproducible from the home connection and
independent MGTS, MTS and Rostelecom probes. Helsinki can reach the same ports
and obtains a valid HTTPS 200 response from Nototron. These results support
upstream filtering or a route failure; they do not identify the filtering
organization or prove an official registry entry.

No server configuration defect was identified that explains this access
failure. The tests do not establish that another port or the same address
can never become accessible again.

## Server and DNS

- `nototron.ru` A remains `89.125.86.185`; no public AAAA was returned.
- The domain still uses Beget nameservers.
- Caddy HTTPS with the real Nototron hostname resolved to loopback: 200,
  certificate verification successful.
- Backend `127.0.0.1:8080/healthz` and `/readyz`: 200.
- Xray listens on TCP 8443; the existing kernel rule redirects public TCP
  2053 to 8443. The loopback-only 2053 listener is not the public VPN endpoint.
- Hysteria process and UDP 2443 listener are present. A full Hysteria/QUIC
  authentication and data-transfer test was not performed.
- `x-ui` and `warp-svc` are active with NRestarts 0. Server direct outbound
  HTTPS and outbound HTTPS through the WARP SOCKS endpoint both returned 200.
- No failed systemd units. About 1.9 GiB memory available; root filesystem
  62% used with about 11 GiB free at the sampled time.
- Local INPUT policy accepts traffic; inspected raw/NAT/mangle prerouting
  rules did not show a drop for these public destinations. Provider-side
  filtering and the exact failing network hop were not separately identified.

## Direct home checks

Windows physical Ethernet was re-discovered as interface **16**, address
`192.168.1.2`. The previous interface 15 is now a Bluetooth interface and was
not reused. IPv4 test sockets explicitly selected Ethernet using IP_UNICAST_IF.

| Destination / port | Result |
| --- | --- |
| VPS TCP 22, 80, 443, 8443 | Each timed out after five seconds |
| VPS TCP 2053, 3200, 4443, 10443 | Each timed out after five seconds |
| VPS 443 with Nototron or Auroom TLS hostname | Timed out before TCP completed |
| Cloudflare 1.1.1.1 HTTPS control | TCP/TLS/HTTP 200, about 0.23 s |
| Existing Fendino Timeweb entry HTTPS | TCP/TLS/HTTP 200, about 0.41 s on final check |

A bounded server capture saw zero matching SYN/RST packets from the sampled
home egress address. A second capture for the dedicated diagnostic destination
port 10443, without a source-address filter, also saw zero packets during the
home probe. No listeners or firewall rules were added for this check. These
captures contain only connection headers and are kept in the ignored backup
directory, not in Git.

The existing Hurricane Electric IPv6 address is present on `he-ipv6`.
Attempts to test it through the selected physical Windows interface returned
WinError 10013 (access denied). No security setting or active VPN was disabled
to work around this refusal. IPv6 reachability from this PC remains unverified
in this run; it must not be described as either working or unavailable.

## Independent measurements

TCP 443:
https://api.globalping.io/v1/measurements/2pg2dzMYDrS9O6xf800021Ti6

TCP 8443:
https://api.globalping.io/v1/measurements/2aSFzziSRVMfm6hI700021Ti6

Nototron HTTPS:
https://api.globalping.io/v1/measurements/2LIMMuKbVC6531xpB00021Ti5

| Probe | ASN | TCP 443 | TCP 8443 | HTTPS |
| --- | --- | --- | --- | --- |
| Moscow / MGTS | 25513 | 0/3 | 0/3 | TCP establishment timeout |
| Novosibirsk / MTS | 8359 | 0/3 | 0/3 | TCP establishment timeout |
| Kostroma / Rostelecom | 12389 | 0/3 | 0/3 | TCP establishment timeout |
| Helsinki / Hetzner | 24940 | 3/3 | 3/3 | 200, valid TLS, 238 ms |

These samples are time- and network-specific, not a measurement of every
Russian connection. Full authenticated VLESS data transfer was not tested;
on the failing routes the connection cannot reach that stage.

## Recovery paths and boundaries

For the website, an independent HTTPS entry such as the existing Timeweb
arrangement can avoid the failing public-IPv4 path while retaining the VPS
application and data. Before any DNS change it needs a separate host binding,
certificate and origin connection, plus validation of Nototron login/API/sync
requirements. The Fendino relay must not be treated as a drop-in replacement
for application-specific protocols or WebSocket support.

The Beget panel returned HTTP 200 in this run, unlike the earlier outage.
This is a public availability check, not authenticated DNS-management access.
No Beget DNS changes were made.

For IPv4 VPN, the practical paths are upstream route/access restoration by
the hosting provider or a separately reachable IP/relay. Pricing or a free
IP replacement has not been established. Existing shared web hosting is not
being repurposed as a VPN entry. No new IP, relay or subscription was ordered.

Incidental observation: the Fendino SSH web-entry service logged stale remote
socket forwarding failures. The first direct request returned 502; a later
request returned 200 after its existing automatic retry behavior. No changes
to that service were made during this diagnostic task.

Raw results and diagnostic scripts are under the ignored local directory
`.backups/ipv4-recheck-2026-11-10/`.
