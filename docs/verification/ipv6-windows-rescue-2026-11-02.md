# Windows IPv6 preparation and free ingress checks — 2026-11-02

## Scope and constraints

The user requested free recovery first, excluded the other configured VPS
targets, and chose to leave the hosting follow-up as a draft. Those VPSs were
not contacted or changed. No support follow-up was submitted and no hosting
purchase, primary IP change, reboot, public release, or Git push was performed.
The replacement VPN stayed active during preparation. The user subsequently
authorized installing the Windows build, enabling Ethernet IPv6, and a short
transition to SNKT-IPv6 while retaining the replacement VPN as a fallback.

## Free CDN experiment

An isolated Cloudflare Quick Tunnel first served only an immutable diagnostic
marker from a loopback HTTP listener on the existing VPS. The official
cloudflared 2026.10.7 binary was downloaded from its published release and
verified against SHA-256
`1f99fb518b83dec2ba8d870a7cc991d82a77e6196295a3d2754ba17ab9f91872`.
The cloudflared process ran without root privileges.

Direct requests to the marker succeeded on PC Ethernet (HTTP 200, 0.56 s),
phone Wi-Fi (0.27 s), and phone mobile data (0.67 s). No existing VPN profile
keys or user traffic were served in this marker phase.

A subsequent bounded VMess AEAD/WebSocket test used a separate random key and
loopback-only inbound, added and removed with Xray's HandlerService API. It
reused the existing server routing without restarting the Xray/Hysteria cores.
The PC client had no TUN and was explicitly bound to Ethernet. TLS verification
remained enabled; the VMess layer also encrypted its payload independently.

- An end-to-end HTTPS request through this path returned HTTP 204 in 0.39 s.
- A direct 5 MiB download stalled after only 6,845 bytes and timed out at 20 s.
- Through the existing replacement VPN, the same CDN VPN path downloaded
  1 MiB in 0.48 s. Therefore a small successful page request was insufficient
  to call the CDN route a usable media fallback.
- A bounded comparison using four observed Cloudflare edge addresses found no
  usable large-transfer alternative in that trial. The first comparison was
  invalid because it requested the local SOCKS port before startup completed;
  it was repeated with an explicit socket-readiness check. An early hostname
  propagation failure was also excluded from network-path conclusions.

Every temporary tunnel, local probe core, API-added inbound, listening port,
and remote working directory was removed after testing. Main Xray and Hysteria
retained their original PIDs. No CDN profile was installed or selected in either
client, and this experiment is not a production fallback. Quick Tunnels also
have no uptime guarantee and change hostname when recreated:
https://developers.cloudflare.com/tunnel/get-started/quick-tunnels/

## Windows IPv6 issue and change

The physical Ethernet binding `ms_tcpip6` is disabled, explaining the absence
of a direct IPv6 path on the PC. The phone receives native IPv6 on home Wi-Fi;
its active Yota data connection has only IPv4. The phone is not roaming, so
changing the APN's roaming protocol is not supported as a repair by these tests.

Separately, the Windows runtime already rejected ordinary IPv6 traffic but
configured only an IPv4 TUN address. Without capturing IPv6, that rule alone
could not protect IPv6 packets routed outside the TUN after physical IPv6 was
enabled. Added `fdfe:dcba:9877::1/126` to the shared Windows TUN address list.
Existing IPv4 DNS policy, IPv6 rejection, and the direct route/TUN exclusion
for the VPN server's IPv6 endpoint remain in place.

This captures ordinary IPv6 traffic under the existing VPN policy. It does not
unblock the server's IPv4 or establish a mobile-data fallback. Windows activation
and its bounded live checks are recorded below.

## Verification and artifacts

- The new JavaScript regression failed before the change because the TUN did
  not capture IPv6. All 130 JavaScript tests now pass.
- Native Rust: 98 tests passed, 3 manual tests ignored. The new test checks
  IPv6 capture, endpoint exclusion, and direct-endpoint rule precedence.
- Regenerated fixture comparison: existing cases changed only in 52 TUN
  address lists; 3 new captured cases were added. Native/legacy parity passed.
- The bundled sing-box accepted a generated config for the actual SNKT-IPv6
  profile, including both TUN addresses and the server's /128 exclusion.
- Android: 209 JVM tests passed; production lint reported 0 errors and
  20 warnings. Its generated shared contract changed only Windows constants
  and the source digest; Android runtime behavior was not changed.
- Built the production-signed release APK, verified the existing signing
  certificate, copied it to `D:\Sync\VetomenAPK\Warpy.apk`, and installed it
  over the test phone. After the user unlocked/opened it, MainActivity was
  confirmed resumed with a new app process. Public version remains 1.0.8 (25).
- APK SHA-256:
  `944cf2dbce5a62a1acf089220e5ec5020e1665f9f3247779d8dda64145b2fdc7`.
- Built the native Windows release installer, verified its updater signature,
  and copied it to `D:\Sync\VetomenAPK\Warpy-setup.exe`. No UI behavior or
  public release version was changed.
- Installer SHA-256:
  `231599bb5b6fbeb87a0172a02ff7b01abf4f2b218cfc4778dfe9592b5363d119`.

## Authorized Windows activation

The installer was applied with administrative confirmation. The installed
executable matches the built executable except for the expected three-byte
NSIS bundle-type marker. The updated service and native UI launched.

Ethernet IPv6 was enabled on the inspected adapter (index 15). A persistent
host route for `2001:470:1f14:4ec::2/128` through `fe80::1` was added. IPv6
RA-based DNS was disabled and the physical IPv6 DNS-server list was emptied;
the existing physical IPv4 DNS settings were retained. Firewall profiles and
rules were not changed.

The first helper attempt used an unsupported `New-NetRoute` PolicyStore value
and rolled back. After correcting that command, the IPv6 socket returned
Windows AccessDenied / WSAEACCES 10013 while Sota Connect was connected. The
source address and endpoint route were valid. After disconnecting Sota, the
same endpoint TCP check succeeded. This is consistent with the other client's
IPv6 protection; the responsible WFP filter was not independently identified.

The agent disconnected Sota before activating Warpy. The user quickly enabled
Warpy themselves and restored the connection. Subsequent checks preserved that
working connection. Sota remains installed and disconnected.

The helper's endpoint-only guard initially found no physical IPv6 default
route, but a physical `::/0` route was present after the transition. The helper
result must not be read as an enduring no-default-route guarantee. Live Warpy
routes instead capture public IPv6 using more-specific prefixes, excluding
only the server endpoint from that capture. No system-wide kill switch was
enabled; behavior while Warpy is disconnected and across a reboot was not
verified.

Live observations around 23:41-23:43 MSK:

- `warpy-tun` was up, with both TUN address families present. The running
  sing-box had established TCP connections to the actual server's IPv6:8443
  using the native Ethernet global IPv6 source address.
- Default HTTPS returned 204 through local `172.29.99.1`; the observed public
  IPv4 egress was the VPS `89.125.86.185`, confirming no dependence on Sota.
- A 1 MiB HTTPS download completed in 1.13 s. A subsequent 10 MiB download
  completed in 1.52 s (about 6.9 MB/s). These are bounded checks, not a sustained
  throughput or outage-free guarantee.
- YouTube's page returned HTTP 200 in 1.12 s. The user confirmed sites,
  YouTube, and Telegram were working normally.
- Route lookup for `1.1.1.1` and `2606:4700:4700::1111` selected `warpy-tun`.
  HTTPS attempts to that IPv6 literal and `2001:4860:4860::8888` were reset,
  consistent with the configured ordinary-IPv6 rejection rather than a direct
  physical escape.
- TUN DNS servers were `172.29.99.2` and `fdfe:dcba:9877::2`; physical IPv6
  DNS was empty. OS DNS resolution succeeded. No packet-level DNS capture or
  full browser/WebRTC leak audit was performed in this activation check.

SNKT-IPv6 is therefore a verified working home-network path on this PC and
the test phone. The IPv4 outage and IPv4-only mobile-data path remain unresolved.
No production server restart, paid service, public release, or support reply
was needed for this recovery.

Microsoft's adapter and route command behavior:
https://learn.microsoft.com/en-us/powershell/module/netadapter/enable-netadapterbinding
https://learn.microsoft.com/en-us/powershell/module/nettcpip/new-netroute
