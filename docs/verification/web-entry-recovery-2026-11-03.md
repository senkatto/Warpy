# Auroom web access recovery — 2026-11-03

## Result

`https://auroom.one` serves the current VPS application through the existing
Timeweb hosting account. The user confirmed that the home page and catalog
open on the phone with VPN disabled. The working desktop VPN was preserved.
No website files, database, leads, or application services were migrated.

The old Timeweb `knife` directory was preserved. Only the domain binding was
changed from `knife` to the new isolated `web-entry` directory.

## Delivery path

Browser HTTPS → Timeweb `185.114.245.75` → PHP relay → private Unix socket →
authenticated encrypted SSH channel → VPS loopback `127.0.0.1:4321`.

The VPS establishes the SSH connection through its existing WARP SOCKS proxy
at `127.0.0.1:40000`, to Timeweb's IPv6 SSH endpoint. Direct VPS–Timeweb
connections failed; TCP remote forwarding is disabled by the host, while
private Unix-socket forwarding was accepted. No public TCP listener was added.

The SSH key remains root-only on the VPS. Its Timeweb authorization disables
shell, PTY, agent/X11 forwarding and user startup scripts. A reserved invalid
TCP destination limits local TCP forwarding. The server host key is pinned
and strict host-key checking is enabled. The socket is outside `public_html`
and was observed with mode 0600.

The PHP relay allows only Auroom hostnames and a read-only technical host.
It replaces incoming forwarding headers, passes application responses,
streams response bodies and retains Range and cookie headers. Raw multipart
input is preserved by `php_flag enable_post_data_reading Off` in `.htaccess`.
The www hostname redirects to the apex.

Public HTTPS uses the existing Timeweb Let's Encrypt certificate, valid until
2026-12-19 at the time of verification. The private channel terminates at the
loopback HTTP application, so delivery does not depend on renewal of the
VPS public-domain certificate. Traffic across hosting networks is encrypted
by SSH. Temporary Caddy loopback-header changes were fully reverted; the
active Caddy JSON and startup file matched the original configuration.

## DNS and hosting changes

- Auroom apex and inherited www A: `89.125.86.185` → `185.114.245.75`, TTL 600.
- The temporarily enabled apex VPS AAAA record was disabled again. This keeps
  visitors and certificate validation on the same front end.
- Temporary `origin` AAAA and Gcore `preview` CNAME records were disabled.
- MX, TXT, CAA and NS matched the saved pre-change public DNS responses.
- Both unused Gcore experiments were paused, not deleted.
- No new paid service, card, subscription or hosting-plan upgrade was added.

## Verification

Physical Windows Ethernet was selected explicitly using IP_UNICAST_IF 15
and source `192.168.1.2`; the desktop VPN remained connected. Tests selected
the new server while preserving the real TLS hostname and certificate checks.

- Home, catalog, contact page, CSS, JavaScript, logo, font, robots and 1 MB
  sitemap: HTTP 200; expected content types and complete response bodies.
- Home SHA-256 matched the existing VPS response:
  `4448fee0fc66c712e4903fcb3b2da6f4dad0e434496e2d9a39ee615839904a94`.
- Missing page: application 404. HEAD: 200 with no body.
- HTTP preserved the path and query in its HTTPS redirect. www redirected
  to the apex with 301.
- Captcha API: 200. A multipart request with an attachment and deliberately
  invalid request type reached the application and returned its expected 400
  validation response. No lead was created and no notification was sent.
- Existing authenticated browser session still displayed Auroom's editor
  toolbar. Visible logo and hero image finished loading.
- The new systemd service is enabled on boot. A controlled termination of
  its SSH process during staging recovered automatically after the configured
  five-second restart delay. The final direct-to-application target was then
  started and passed the HTTP/TLS/content checks above.
- Python syntax checked; deployed helper SHA-256 matched the tracked copy:
  `557a5a9d70d37188661c8866ee01842243766ad379255e1c0768c50c351387e0`.

Independent HTTPS measurement (12:14 UTC):
https://api.globalping.io/v1/measurements/2EQ4SCfIfGeo1yYCS00021R5a

| Probe | ASN | Resolved IPv4 | HTTP | Valid TLS | Total |
| --- | --- | --- | --- | --- | --- |
| Moscow / MGTS | 25513 | 185.114.245.75 | 200 | yes | 291 ms |
| Novosibirsk / MTS | 8359 | 185.114.245.75 | 200 | yes | 591 ms |
| Kostroma / Rostelecom | 12389 | 185.114.245.75 | 200 | yes | 377 ms |

These samples and the user's phone confirm the tested paths, not every
Russian provider. Browser checks used the existing browser connection;
the separate Ethernet and independent probes establish access without VPN.

## Operations and recovery

Tracked deployment files: `tools/web-entry/`. On Timeweb, only `index.php`
and `.htaccess` belong in `/home/c/cc43914/web-entry/public_html`.
The VPS service is `auroom-timeweb-entry.service`; helper, pinned host key
and private diagnostic backups are under `/root/web-entry-bridge`.

For a delivery failure, inspect/restart only this web service and check WARP's
existing SOCKS endpoint. Do not restart VPN cores or switch client profiles.
Automatic SSH liveness checks use 20 seconds / three missed replies and
systemd retries every five seconds. A stale disconnected socket is removed
only at its fixed private pathname when a connection attempt is refused.

Emergency DNS rollback is A `89.125.86.185`, TTL 600; the original VPS site
is still running. This returns the old path, which remains blocked on the
tested MGTS/MTS networks, so it is not itself a Russian-access repair.

This solution depends on the existing paid Timeweb account remaining active,
the VPS application, server WARP and the SSH delivery channel. It adds no new
hosting charge but is not independent of those services. No prolonged outage
or server reboot was induced for testing.

## Nototron: concrete blocker

The Nototron application remains on AdminVPS, and its local verified HTTPS
response is healthy. Registry WHOIS confirmed `registrar: BEGET-RU` and all
six Beget nameservers. This is both the registrar and current DNS provider,
not the location of the website application.

The Beget control panel returned HTTP 502 from physical home Ethernet, the
desktop VPN path and server WARP. No Beget credentials or usable authenticated
DNS session were available. Consequently its public DNS cannot be changed
through the accessible accounts in this session. The user's report of a
Beget incident was not independently established as the cause of the 502.

Nototron DNS, application and files were left unchanged. Its web entry and
certificate must be prepared and verified before changing its A record when
DNS administration becomes available; do not point it at the Auroom-only
relay as-is. No files under `D:\n8n\NOTOTRON` were edited.
