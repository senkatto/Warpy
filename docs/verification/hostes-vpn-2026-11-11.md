# Hostes VPN test server — 11 November 2026

## Scope

Provisioned `31.58.235.108` for VPN testing only. No sites, databases, bots,
public DNS records, or active desktop VPN settings were migrated or changed.
The server runs Ubuntu 24.04.4 LTS amd64 with one vCPU, approximately 2 GiB
RAM, a 10 GiB system disk, and 512 MiB swap. Cloudflare trace identifies the
direct egress country as Poland.

The live AdminVPS configuration was read through an SSH channel from the new
server because a direct PC-to-AdminVPS SSH connection timed out. The old
server's services and files were not modified. A separate SSH key and the
local alias `vps-hostes-warpy` provide administrative access to the new VPS.
The bootstrap password was used only for initial authentication.

## Services and compatibility

| Endpoint | Service | Transport |
| --- | --- | --- |
| TCP 443 | VLESS REALITY with Vision | Xray 26.3.27 |
| TCP 18443 | Additional VLESS REALITY XHTTP | Xray 26.3.27 |
| UDP 2443 | Hysteria2 with Salamander | Hysteria v2.12.1 |

The native Xray and Hysteria executables and geodata were copied from the
working server. No Docker daemon or control panel was installed. Credentials,
REALITY keys, short ID, Hysteria password, and Salamander password were newly
generated for this VPS; existing user accounts were not duplicated.

The REALITY target remains `www.apple.com:443`, matching the source server.
The XHTTP import specifies `stream-one`, verified with the installed Warpy core.

Current routing and private-address restrictions were preserved, including
the source's different YouTube policies between Xray and Hysteria. Xray uses
its DoH resolvers, and Hysteria uses its existing authenticated HTTPS resolver.
The direct outbound uses IPv4 because no public IPv6 address is assigned.

The old HE tunnel's IPv6 address was not reused. Routes previously using that
address use this VPS's own Cloudflare WARP proxy instead. WARP
`2026.8.2115.0` operates in **proxy mode**, listening only on
`127.0.0.1:40000`; it does not replace the server's default route.

## TLS and renewal

A new, publicly trusted Let's Encrypt certificate was issued specifically for
the server's IPv4 address using Certbot 5.10.0. The certificate is independent
of the old server and its DNS/certificate renewal. The initial certificate
expires on 18 November 2026 at 05:33:11 UTC; the short validity is expected for
Let's Encrypt IP certificates.

`warpy-cert-renew.timer` checks twice daily, with a randomized delay and
persistent execution. `warpy-cert-deploy` checks the certificate's IP SAN and
copies the live certificate/key with root ownership and read access for the
VPN service group. Hysteria reads the current files for new handshakes.
Certbot's staging renewal simulation succeeded.

The client verifies the certificate against the IP address. TLS verification
is enabled; no `insecure` option is set. Server SNI guarding is disabled
because IP-based TLS clients need not send a DNS SNI name. This does not
disable certificate verification in the clients.

## Operating limits

- `warpy-xray`, `warpy-hysteria`, WARP, and the certificate timer are enabled
  at boot. Both VPN processes run as the unprivileged `warpyvpn` account.
- Service sandboxing restricts filesystem writes and capabilities. Each VPN
  process has a 512 MiB memory ceiling; WARP has its own 512 MiB ceiling.
- TCP uses BBR and fq, PMTU probing, and 16 MiB maximum socket buffers.
  TCP memory thresholds are 192/256/384 MiB, adjusted for this 2 GiB VPS.
- Xray access logging is disabled. Hysteria logs warnings and errors and has
  update checks disabled. Journald storage is capped at 64 MiB and seven days.
- UFW allows SSH, the three VPN listener ports, and TCP 80 for ACME renewal.
  The WARP SOCKS port is not publicly exposed.
- Final snapshot: root filesystem 4.6 GiB used / 4.7 GiB available; approximately
  1.4 GiB RAM available and no swap in use. This snapshot is not a memory-leak
  endurance test.

## Verification

The installed Windows Warpy sing-box executable was run as a separate process
with loopback-only SOCKS listeners. It created no TUN device and changed no
system proxy, routes, DNS settings, or active Warpy profiles. Every test
outbound explicitly bound to `Ethernet`.

Windows connection inspection observed local address `192.168.1.2` connecting
directly to `31.58.235.108` on TCP 443 and 18443. Tests therefore exercised the
home ISP path to the new VPS while the existing VPN remained active.

All three profiles passed:

- Cloudflare trace: HTTP 200, direct egress `31.58.235.108`, country `PL`.
- Google connectivity endpoint: HTTP 204.
- Gemini, ChatGPT, and YouTube landing pages: HTTP 200.
- A 5,000,000-byte HTTPS download.
- A UDP DNS request carried through the proxy to a public resolver, including
  VLESS XUDP and Hysteria UDP relay.

The final 5 MB transfers took 0.884 s for VLESS, 0.821 s for XHTTP, and 0.290 s
for Hysteria, including connection setup. These short samples do not establish
maximum throughput or sustained streaming performance. A final Hysteria
request passed after applying warning-only logging and the independent IP
certificate. There were no Xray/Hysteria error-level journal entries during
the checked deployment interval.

The old server remained active with unchanged recorded process identities:
`x-ui` PID 1271521, WARP PID 3090239, and Hysteria container PID 1271672
(container start time 29 October 2026). The desktop Warpy process IDs remained
5768 and 18128. Only the separate test client processes were stopped.

QR images were independently decoded and compared with the delivered URIs.
Physical-phone import, mobile-operator reachability, authenticated Gemini or
ChatGPT conversations, roaming, and long-duration stability were not tested.
Current successful home-ISP access does not guarantee future availability.

## Private operational files and delivery

Credentials, source snapshots, generated configuration, operational scripts,
and detailed results remain under the Git-ignored directory:

`D:\n8n\VPN\.backups\hostes-vpn-2026-11-11\`

Import links and verified QR PNGs are under the Git-ignored directory:

`D:\n8n\VPN\.artifacts\hostes-vpn-2026-11-11\`

`Warpy-Hostes.txt` contains all three profiles. Individual text and QR files
are also provided. No credentials or import URIs are included in this report.

Final deployed configuration SHA-256:

- Xray: `d5e9d5b7fbf270f795c91eab55157ef665fd771e97fe70b7eeadb8c267690d25`
- Hysteria: `23ca36ec0c3b909244a8cbff23d75c410cca77cb50fe4bc5deb51ccf2fa43e65`

To stop this test deployment, disable/stop `warpy-xray`, `warpy-hysteria`, and
`warpy-cert-renew.timer` **on the new VPS only**. The old server and the
currently active desktop connection are independent of these services.

## PC profile import

Added all three profiles to the installed Windows Warpy client in the `Hostes`
group. The existing 54 profiles, selected index, preferred profile, and other
settings were preserved; the final count is 57. An encrypted pre-import
settings snapshot is in the private `pc-import` operations directory.

SotaVPN was the currently running VPN, and Warpy was stopped. Since ordinary
Warpy URI import would automatically start a connection in that state, the
profiles were appended to its DPAPI-protected settings while only its GUI was
closed and reopened. No VPN start/switch command was used. The native UI
subsequently displayed the three Hostes profiles, with SNKT-IPv6 still selected.

SotaVPN retained PID 38256, the Warpy background service retained PID 5768,
and all 128 observed IPv4 routes were unchanged. The current connection still
returned HTTP 200 after import. No connection to a new Hostes profile was
activated in the main Warpy client.

## Follow-up: service migration

The subsequent migration of websites, databases and bots is recorded in
[hostes-services-migration-2026-11-11.md](hostes-services-migration-2026-11-11.md).
That follow-up supersedes the initial standalone ACME arrangement: the IP
certificate now uses Caddy's HTTP webroot, and public TCP/443 is shared through
HAProxy with the primary REALITY service. The three imported Hostes profiles
retain their original credentials and ports. The additional migrated legacy
profiles use VLESS/2053 and Hysteria/2444.
