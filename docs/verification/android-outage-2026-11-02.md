# Android VPN outage investigation — 2026-11-02

## Findings

The test phone is now running Android 17 (SDK 37). The previous local APK was
1.0.8 (25), installed November 1. Both its original SNKT/VLESS and Hysteria2
profiles failed when inspected on home Wi-Fi.

- The Hysteria2 endpoint `xui.senkatto.ru` did not resolve on the phone or PC.
  Independent Google and Cloudflare DNS-over-HTTPS queries returned SERVFAIL.
  Cloudflare reported no reachable authority for the `senkatto.ru` delegation;
  Google named unresponsive Beget nameservers. Disabling DNSSEC validation on
  the Google query did not recover an answer. This is an observed DNS failure,
  not a confirmed explanation of every transport failure.
- The server remained reachable through the PC's established VPN. Its Xray,
  Hysteria, and WARP processes were running; no new Xray error, IP-limit ban,
  memory exhaustion, or restart was found. Hysteria runs in a container: its
  actual config was read through the process root, not an obsolete host path.
  The phone's authentication and Salamander parameters matched that config.
  Its TLS certificate was valid through December 22.
- New TCP connections from the home connection to the server's IPv4 ports
  22, 443, 2053, and 8443 timed out. Independent IPv4 destinations remained
  reachable. A bounded server capture did not observe the test connections.
  A raw UDP path check also was not observed. These tests suggest a path
  problem before the VPS; they do not identify the responsible router/provider.
  The PC's already established UDP connection continued carrying traffic.
- A separate Hysteria2 profile using the server's numeric IPv4 address with
  unchanged TLS SNI and verification did not recover connectivity on Wi-Fi.
  Isolated PC Hysteria checks on UDP 2443 and 22443 also timed out. Merely
  bypassing the failed DNS lookup was therefore insufficient.
- The phone could reach the same server's IPv6 address on port 8443. Added
  `SNKT-IPv6` using the original SNKT authentication and Reality parameters,
  changing only the endpoint address/port. The original profiles were retained.
  The user selected the new profile and confirmed that internet access returned.
  A subsequent 1 MiB transfer through the Android TUN returned HTTP 200 in
  1.96 seconds, with successive service probes returning HTTP 204.

`SNKT-IPv6` requires a usable IPv6 connection. It must not be described as a
verified mobile-data fallback or a permanent repair of the IPv4/DNS failures.
The cellular internet network in the captured state had only an IPv4 address.
On follow-up, the user also reported that the original IPv4 SNKT profile failed
without Wi-Fi. A direct cellular baseline without VPN remains necessary before
assigning a cause to that separate failure. Standard Android network policy
reported no effective UID block for Warpy while foregrounded; background data
restriction was disabled.

## Captured application failures and change

The crash buffer retained a native `libhiddify-core.so` abort at 17:07, before
this investigation; its useful native stack was unavailable. This failure is
not diagnosed or fixed by the change below.

At 17:16, the app also crashed with
`ForegroundServiceDidNotStartInTimeException` during a new connection request.
Foreground promotion previously occurred inside the asynchronous core startup,
which can wait behind teardown of the previous core. Start and outbound-select
commands now call `startForeground()` immediately in `onStartCommand`, before
queueing that work. Native resource startup keeps its existing foreground call.

This addresses the Android service deadline, not the DNS outage, unavailable
IPv4 path, or earlier native abort. Platform guidance:
https://developer.android.com/develop/background-work/services/fgs/troubleshooting#internal-exception-foregroundservicedidnotstartintimeexception

## Verification and installation

- All 209 production JVM tests passed. Production lint: 0 errors, 20 warnings.
  Built the production release APK only, with the existing signing certificate.
- APK SHA-256:
  `c9e60d60d8361b2c7b73e813dbd20d580dacab3295f26b9f64b30baecae559c2`.
  Copied to `D:\Sync\VetomenAPK\Warpy.apk` and staged in the phone's Downloads.
- Automatic review rejected a combined connection/install command without a
  stated reason. The user connected the new profile and installed the APK
  manually. A subsequent combined launch/APK-hash command was also rejected;
  no automatic retry of those actions was attempted.
- Read-only verification confirmed package update time 17:29:28, a new app
  process, MainActivity resumed, and successful tunnel probes. A 1 MiB request
  returned HTTP 200 in 2.75 seconds through the Android TUN. The installed APK's
  hash was not read; the above digest describes the delivered artifact.
- A prolonged teardown/start race and the earlier native abort have not been
  reproduced after this update. A normal launch alone does not prove either
  can never recur.

The PC's active VPN and server configuration were left unchanged. Public version
remains 1.0.8 (25); no GitHub push, release, or public artifact upload was made.
Diagnostic files and profile QR material are private, ignored local artifacts;
they must not be included in Git commits or public reports.
