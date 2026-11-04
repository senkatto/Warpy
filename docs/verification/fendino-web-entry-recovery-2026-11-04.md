# Fendino web access recovery — 2026-11-04

## Result

`https://fendino.ru` now delivers the existing VPS website through the user's
existing Timeweb account. The user confirmed that the home page, catalog and
images open on the phone with VPN disabled. Physical home Ethernet and three
independent Russian network probes also passed HTTPS checks.

The website, application data and editor remain on the VPS. No paid service
or tariff upgrade was ordered. The optional paid SSL setup was explicitly
disabled before ordering the free Let's Encrypt certificate.

## Delivery and deployment

Browser HTTPS → Timeweb `185.114.245.110` → PHP relay → private Unix socket →
encrypted SSH channel → existing VPS application `127.0.0.1:3200`.

- Timeweb account/server: `chinacoderu`, `bitrix360.timeweb.ru`.
- New site: `fendino-entry`, PHP 8.2; apex and www bound to this directory.
- Relay: `/home/c/chinacoderu/fendino-entry/public_html/index.php` and `.htaccess`.
- Private socket: `/home/c/chinacoderu/fendino-entry/fendino-origin.sock`, mode 0600.
- VPS unit: `fendino-timeweb-entry.service`, enabled on boot.
- VPS helper: `/root/web-entry-bridge/fendino-socks-ssh-proxy.py`.
- Existing server WARP SOCKS `127.0.0.1:40000` carries the outbound SSH connection.
- SSH host key pinned in `/root/web-entry-bridge/fendino_known_hosts`; subsequent
  connections require strict host-key checking.
- The private SSH key remains on the VPS. A public-key authorization with
  `restrict`, a forced false command and a reserved local-forward destination
  was added without replacing other keys. **Hosting limitation:** Timeweb's
  SSH wrapper still executed a harmless command despite the forced-command
  option. Shell denial must therefore not be assumed from these options.

The shared helper retains its original Auroom endpoint when invoked without
arguments; `bitrix360` selects the new fixed endpoint. The deployed Auroom
helper and relay were not replaced. No VPN core, WARP or Caddy was restarted;
Xray and Hysteria process start times remained 2026-10-29.

## DNS and HTTPS

- Apex A: `89.125.86.185` → `185.114.245.110`, TTL 600.
- `www.fendino.ru` retains its CNAME to the apex.
- MX, TXT, NS and absence of AAAA matched the pre-change snapshot.
- No CAA record is published; mail records were not changed.
- New Timeweb certificate covers both apex and www, expires
  `2027-02-02T13:50:49Z`; automatic renewal is enabled in the panel.
- Public delivery does not depend on renewal of the original VPS certificate.

## Verification

The Windows checker selected physical Ethernet with `IP_UNICAST_IF` 15 and
source `192.168.1.2`; the working desktop VPN remained connected. TLS chain
and hostname verification stayed enabled.

- Home, collection, journal index/article, CSS, JS, image, font, robots,
  sitemap and health endpoint: HTTP 200, complete bodies and expected types.
- Home body matched the VPS application SHA-256:
  `2510c35fdb7ddf98c5befc8f51a3d7061e1933eb2a6c84d92a6205015d9770c8`.
- Missing path: application 404. HEAD: 200 with no body.
- HTTP redirects preserve path/query; www HTTPS redirects to the apex with 301.
- A Range request returned the full image with 200. No partial-content support
  is claimed; ordinary image loading passed.
- JSON and multipart POST bodies reached `/api/inquiries` and returned the
  application's honeypot 202 response. These requests had only the honeypot
  field and could not create a customer inquiry. Real lead creation, attachment
  storage and authenticated editor actions were not exercised.
- PHP syntax checked on Timeweb; deployed relay and helper hashes matched local
  files. Python syntax and systemd unit verification passed.
- Controlled termination of only the new SSH process produced a temporary 502;
  systemd restarted it after five seconds and the subsequent request returned
  the original complete page. No prolonged outage or server reboot was tested.

Independent measurement:
https://api.globalping.io/v1/measurements/2kwoMc8R5ESqvQ2DK00021RVK

| Probe | ASN | Resolved IPv4 | HTTP | Valid TLS | Total |
| --- | --- | --- | --- | --- | --- |
| Moscow / MGTS | 25513 | 185.114.245.110 | 200 | yes | 278 ms |
| Novosibirsk / MTS | 8359 | 185.114.245.110 | 200 | yes | 568 ms |
| Saint Petersburg / Rostelecom | 12389 | 185.114.245.110 | 200 | yes | 392 ms |

These checks establish the tested paths, not every Russian provider.

## Recovery and dependencies

Inspect or restart only `fendino-timeweb-entry.service` for a delivery-channel
failure. Check the existing WARP SOCKS endpoint and the loopback application.
SSH liveness checks use 20 seconds / three missed replies; restart delay is
five seconds. The relay removes its fixed stale socket only on connection
refusal. The original application and Caddy were preserved.

Emergency DNS rollback is A `89.125.86.185`, TTL 600. It restores the old path,
which timed out on the tested physical home connection before this repair.
Backups and raw verification results are under the ignored local directory
`.backups/fendino-web-entry-2026-11-04/`. No private certificate key is retained
there. The solution depends on the existing paid Timeweb hosting staying active,
the VPS application, WARP and the SSH channel; it adds no new hosting charge.
