# Windows IPv6 preparation and free ingress checks — 2026-11-02

## Scope and constraints

The user requested free recovery first, excluded the other configured VPS
targets, and chose to leave the hosting follow-up as a draft. Those VPSs were
not contacted or changed. No support follow-up was submitted and no hosting
purchase, primary IP change, reboot, public release, or Git push was performed.
The working replacement VPN on the PC remained active throughout this work.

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

This prepares IPv6 transport while keeping ordinary IPv6 traffic subject to
the existing VPN policy. It does not enable Ethernet IPv6, unblock the server's
IPv4, or establish a mobile-data fallback. The installer has not been applied
on Windows and live IPv6 routing/leak behavior there remains unverified.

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

Applying the Ethernet protocol binding can restart the adapter; activation
therefore requires a separately agreed transition from the currently working
replacement VPN. No binding, DNS, or firewall settings have been changed.
Microsoft's command behavior:
https://learn.microsoft.com/en-us/powershell/module/netadapter/enable-netadapterbinding
