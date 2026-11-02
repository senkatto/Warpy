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
The user also reported that the original IPv4 SNKT profile failed without Wi-Fi.
Standard Android network policy reported no effective UID block for Warpy while
foregrounded; background data restriction was disabled. Always-on VPN lockdown
and system HTTP proxy were off; private DNS was in opportunistic mode.

A subsequent controlled mobile-only test at 17:49 MSK ran with Warpy stopped
and Wi-Fi temporarily disabled, then restored Wi-Fi automatically. An IPv4
HTTPS request returned HTTP 204 in 0.324 s from the cellular interface. TCP
connections to the VPS's ports 8443 and 2053 each timed out after 3 s, and a
parallel server capture did not observe their SYNs. Earlier non-VPN Wi-Fi
requests to Google (IPv4 and IPv6) and Yandex also returned successfully.
These direct tests establish an endpoint/path failure outside the Android VPN;
they do not by themselves diagnose the user's reported browser failures.

Both SIM APNs already used IPV4V6, but the active Yota data connection was not
assigned a global IPv6 address. No APN settings were changed.

## Hosting panel inspection

AdminVPS identifies service 299550 as a VPS in Finland. Its dashboard explicitly
warns of new TSPU/RKN restrictions affecting European servers and a support
response time of 1–2 days. The server has one IPv4 address. An additional IPv4
is offered for 299 RUB on the monthly billing cycle; it was not ordered, and
its reachability is unverified. No service, billing, network, or access settings
were changed in the panel.

The relevant old ticket 350202 contains an August 30 support reply stating that
they updated this VPS's network configuration. The user explicitly approved
sending the prepared request. Ticket **171199** was created at 18:10 MSK and
its posted text and in-progress status were verified. Only an automated reply
was present; there was no engineer's resolution at verification time.

The request includes current measurements and explicit instructions to preserve
the existing IP/connections, avoid a reboot/migration, and not add paid services
without separate agreement. Root credentials were not provided: the form's
required access fields contain an explicit non-credential notice. The message
omits the client's home/mobile public IPs, although the provider automatically
records the web request's source IP. No attachments were uploaded. A confirmation
screenshot was saved privately for the user; ticket access tokens are not
included in this repository document.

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

## Follow-up after the automated hosting reply

At 18:44 MSK, both Google and Cloudflare DNS-over-HTTPS returned a successful
A answer for `xui.senkatto.ru`, pointing to the existing IPv4. The earlier DNS
failure had recovered without a configuration change in this investigation.
New source-bound home TCP tests to ports 22, 80, 443, 2053, and 8443 still
timed out, while the same baseline to `1.1.1.1:443` succeeded.

The PC UI and saved profile identify Hysteria2 on UDP 2443. Its saved kill
switch is disabled. The phone and PC Hysteria authentication and Salamander
parameters match; no credentials were printed or committed. An isolated
installed sing-box process, with no TUN and explicit binding to Ethernet and
its IPv4 address, could not establish a fresh session on UDP 2443 or 22443.
These probes left the active service and its existing session running.

A temporary UDP 443 redirect to the existing Hysteria listener was also tested
without restarting either core. During the final bounded test, a capture
filtered to inbound UDP 443 on the server's public interface saw no packets,
and the redirect's packet counter remained zero. The isolated client timed
out. The temporary rule was removed and the original PREROUTING rules were
verified afterward. These observations do not identify the filtering device
or establish whether the hosting provider or a client-side provider is
responsible.

The phone still obtained a direct, Wi-Fi-bound IPv4 HTTP 204 baseline. A
Wi-Fi-bound connection to the server's IPv6 listener reached TLS, while its
IPv4 listener timed out. A generic HTTPS request to a Reality listener is not
an authenticated VPN test; its hostname verification failure must not be
misreported as a broken Hysteria certificate.

After the temporary test was removed, a request through the PC's existing VPN
returned HTTP 204 in 0.81 s. Xray and Hysteria retained their original PIDs.
No app source, persistent server configuration, hosting purchase, or additional
support message was changed or submitted. Mobile VPN recovery remains
unresolved; the current evidence supports testing a different reachable IPv4
or ingress route rather than claiming that an app rebuild fixes this path.

## PC outage and external-VPN control at approximately 20:58 MSK

The user reported that all PC profiles had stopped working and connected a
different VPN. Warpy's core was no longer running. Its readable service log
contained recovery HTTP 504s and subsequent startup HTTP 503s; the core log
was not accessible with the current normal permissions and was not obtained
by changing ACLs or bypassing the service IPC.

SSH through the user's replacement VPN reached the original VPS. Xray and
Hysteria retained PIDs 1271531 and 1271672. The host had approximately 1.96 GiB
available RAM, 12 GiB free disk, low load, and successful outbound HTTP 204
checks both directly and through its WARP proxy. No service restart or server
configuration change was made.

An isolated installed sing-box process then used the original phone profiles'
VLESS/Reality and Hysteria/Salamander credentials and TLS settings, with the
known numeric server IPv4. It created only a local SOCKS listener, not a TUN,
and followed the user's replacement VPN through the normal system route.
End-to-end HTTPS returned HTTP 204 through VLESS in 0.61 s and Hysteria2 in
0.25 s. The same VLESS test explicitly bound to the physical Ethernet path
failed after 5 s. This is stronger evidence of a direct ingress/path problem
than a raw local TCP connect alone, which a TUN proxy can acknowledge before
the actual remote handshake. It verifies the tested protocol parameters and
basic server forwarding, not every application or routing rule.

The isolated process and its temporary credential-bearing config were removed
in a finally block. The replacement VPN remained active. A refreshed hosting
ticket still showed only the automated answer and the user's 18:49 follow-up;
no engineer response was present. No additional support message was sent.

## Cross-network localization, 21:24–21:36 MSK

The investigation was extended to distinguish an unavailable direct path from
a local app/profile failure and to narrow the point of loss.

### Local and paired server observations

- Windows ICMP tracing used `IcmpSendEcho2Ex` with the physical Ethernet source
  address, preserving the replacement VPN. Both control traces began at the
  home router, then traversed the MGTS/MTS network. `1.1.1.1` answered at hop 8;
  the hosting network's gateway `89.125.86.1` answered at hop 11. In contrast,
  `89.125.86.185` produced only the home-router reply at hop 1 and timed out
  through hop 24. Missing intermediate ICMP responses alone do not locate a
  specific filtering device.
- A synchronized capture on VPS `eth0` covered TCP 2053/8443, UDP 2443, and
  ICMP to the server. Test sockets were bound both to the physical source
  address and to Ethernet using Windows `IP_UNICAST_IF`. The direct control
  to `1.1.1.1:443` succeeded; direct server TCP tests timed out. Three small UDP
  test datagrams and the ICMP trace were also sent. The VPS observed zero
  packets from the home public source, but observed the simultaneous control
  connection through the replacement VPN. No kernel capture drops were
  reported. This identifies loss before the VPS's guest network interface.
- A reverse UDP trace, explicitly bound to server `eth0`, traversed the
  hosting/transit network and reached MTS AS8359 before replies ceased. This
  does not prove the return path is faulty: the home CGNAT endpoint need not
  answer unsolicited probes.
- The phone was discovered via ADB mDNS again. With Wi-Fi, its VPN, and mobile
  data all left enabled, an HTTPS request bound to the active mobile data
  interface returned HTTP 200 from Cloudflare with a cellular source address.
  The same interface could not establish TCP to the VPS on 8443. Thus the
  mobile failure was reproduced independently of the home router without
  interrupting the ADB or VPN connections. Its mobile public prefix maps to
  MegaFon AS25159; the home public prefix maps to MGTS AS25513 in RIPEstat.
- Router diagnostics required login. No credentials were guessed and no
  router settings were changed. The request for manual login became
  unnecessary after the independent network tests below and was withdrawn
  in the user-facing update.

### Independent external controls

Globalping selected one probe in each of four networks. TCP checks sent three
connection attempts per probe to `89.125.86.185:8443`. A second measurement
reused the exact selected probes to test `1.1.1.1:443`; all control attempts
succeeded. A third measurement reused them for TCP traceroutes to VPS 8443.
Only public destination addresses and measurement parameters were submitted;
no profiles, credentials, or the user's home/mobile addresses were sent to
the measurement service.

| Probe network | Location | VPS TCP 8443 replies | Control TCP 443 replies |
| --- | --- | --- | --- |
| MGTS, AS25513 | Moscow | 0/3 | 3/3 |
| MTS, AS8359 | Novosibirsk | 0/3 | 3/3 |
| Rostelecom, AS12389 | Kostroma | 0/3 | 3/3 |
| Hetzner, AS24940 | Helsinki | 3/3 | 3/3 |

The independent MGTS TCP trace showed only its local gateway, followed by
timeouts; Rostelecom reached its BRAS before timeouts; the MTS trace returned
no hops. The Finnish trace reached the VPS at hop 9 in approximately 28 ms.
These traces support the paired-capture result and rule out this user's
PC, phone, or home router as the sole explanation of the outage.

Reproducible public results, created at 21:33–21:35 MSK:

- VPS TCP: https://api.globalping.io/v1/measurements/2NkWC9gJUSGSR5Cs100021QoT
- Same-probe control: https://api.globalping.io/v1/measurements/2wCtvt4H08dflqvw600021QoV
- TCP traceroutes: https://api.globalping.io/v1/measurements/2rtEKdZI4XQhPurXA00021QoV

Globalping API and protocol options were checked against its official source:
https://github.com/jsdelivr/globalping/blob/master/public/v1/spec.yaml
Windows interface and ICMP semantics were checked against Microsoft:
https://learn.microsoft.com/en-us/windows/win32/winsock/ipproto-ip-socket-options
https://learn.microsoft.com/en-us/windows/win32/api/icmpapi/nf-icmpapi-icmpsendecho2ex

### Conclusion and limits

The evidence strongly indicates destination IPv4 filtering or a blackhole
route on Russian access-network paths, consistent with the hosting provider's
earlier TSPU restriction notice. The failed public TCP tests precede VPN
authentication/TLS and reproduce across three independent Russian probes,
while Finnish and replacement-VPN controls succeed. This is substantially
more specific than merely observing an unavailable server.

These measurements do not identify a particular TSPU device, prove the legal
reason for filtering, determine the affected prefix length, or establish that
every Russian network is affected. A provider must confirm its filtering or
routing configuration. A different ingress address/relay or restoration by
the operator is needed for direct IPv4 recovery; another application rebuild
is not supported as a repair for the measured loss before the VPS.

All bounded captures and isolated clients ended. The replacement VPN and server
outbound control checks still returned HTTP 204 afterward. No server networking
rules, VPN services, or client code were changed. The diagnostic server `mtr`
binary itself aborted; an alternative raw-socket UDP trace was used, and only
the newly generated crash report matching that run's PID/date/command was
removed. The VPN cores retained their original PIDs. No additional support
message, hosting purchase, public release, or Git push was made.

## Subsequent read-only router inspection

The user subsequently logged into the Innbox G84 interface and reiterated that
nothing must be disrupted. Only the existing information, system log, and
routing status pages were read; no settings, logging options, or connectivity
state were changed.

The status page reported approximately 7 days 15 hours of continuous WAN
connection time and a WAN connection count of one. The latest 50 log entries
covered roughly 20:34–22:23 on the router clock, including the recent PC outage;
they showed repeated DHCP receipts of the same WAN address, time synchronization,
Wi-Fi client events, and the user's GUI login. No WAN link-down or reboot event
was present in that viewed interval. This limited log view is not a full
firewall audit.

The displayed IPv4 routing table contained the normal default route through
the provider gateway, LAN/WAN connected routes, and provider DNS routes. It
contained no destination-specific route for the VPS address or its network.
An IPv6 default route was also present. These observations support the prior
cross-network diagnosis; they do not establish the absence of all router
filtering policies. The router and both VPN connections were left untouched.
