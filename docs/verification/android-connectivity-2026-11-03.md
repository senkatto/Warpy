# Android SNKT-IPv6 recovery — 2026-11-03

## Observed failure

The OnePlus 15 was reachable through the user's supplied ADB port 43857.
Warpy 1.0.8 (25), last updated November 2 at 23:09, was open with SNKT-IPv6
selected. Its foreground VPN service was stopped initially.

A controlled connection attempt started the core and Android TUN normally,
but all tunnel validation attempts failed with connection resets. It then
stopped cleanly. There was no new application crash during that attempt.

The Wi-Fi interface had global IPv6 addresses and a reachable link-local
gateway, but no IPv6 default route. An IPv6 route lookup for the numeric VPN
endpoint returned `Network is unreachable`, and a bound connection failed
immediately. Direct Wi-Fi IPv4 HTTPS returned 204. A fresh direct IPv4 TCP
connection to the VPS's 8443 port still timed out after three seconds.

## Root cause of this incident

Android's NetworkStack log contained this exact event at **13:29:00 MSK**:

`Disabled accept_ra_defrtr sysctl on loss of IPv6 default router`

The active interface showed `accept_ra=2`, `accept_ra_defrtr=0`, and
`disable_ipv6=0`. Thus an IPv6 address alone did not establish a usable
external IPv6 path.

The phone's received-packet/APF diagnostics showed current router
advertisements with a nonzero 1800-second router lifetime. The router's IPv6
gateway was reachable locally. Its authenticated UI showed WAN IPv6 and the
delegated LAN prefix. Available LAN, DHCP, application and system pages were
read only; no router configuration was changed or reboot requested.

The exact Android mechanism is documented in AOSP IpClient: after loss of an
IPv6 default router while IPv4 remains provisioned, it disables acceptance
of default-router advertisements until the next network provisioning.
This matches both the explicit device log and observed interface state:
https://android.googlesource.com/platform/packages/modules/NetworkStack/+/f953b0fc73c47eea28018af50a9b1d690e1165c4/src/android/net/ip/IpClient.java#1867

The VPS's native IPv6 outbound check returned 204 and its IPv6 8443 listener
was present. Xray, Hysteria and WARP retained their original processes.
No server configuration or service was changed.

## Recovery and verification

- Reconnected only the phone's Wi-Fi using a bounded detached shell script
  with an exit trap to ensure Wi-Fi was enabled again. Mobile settings,
  saved Wi-Fi credentials, router and desktop VPN were preserved.
- The script recorded `accept_ra_defrtr` changing from 0 to 1. The IPv6
  default route through the existing gateway returned; a Wi-Fi-bound IPv6
  HTTPS baseline returned 204.
- Android changed the wireless ADB port. Built-in discovery was empty, but
  a standard multicast mDNS query explicitly sent on physical Ethernet
  discovered port 41101 on the paired phone. Reconnected without scanning
  TCP ports or changing desktop network/VPN settings.
- The server's IPv6 TCP 8443 path then connected in 1.20 seconds. A generic
  HTTPS request using its numeric IP did not match the Reality cover
  certificate, as expected; certificate verification was not disabled and
  this was not treated as an authenticated VPN test.
- Started SNKT-IPv6 normally. At 16:41:28 the first authenticated local-proxy
  check returned 204. Subsequent periodic checks also returned 204.
- Android reported a validated Warpy VPN on `tun0`, including IPv4/IPv6
  routes and tunnel DNS. The app displayed approximately 94 ms.
- A **1 MiB HTTPS download through the actual Android TUN** returned 200,
  exactly 1,048,576 bytes in **2.146 seconds**, with local socket address
  `172.19.0.1`. This independently verifies data transfer beyond a proxy probe.

Warpy was left connected. No app source, APK, public version, release or GitHub
content was changed. The temporary on-device recovery script/log were removed
after collection; private evidence remains in ignored local backups.

## Limits and separate findings

This restores this Wi-Fi session, not the provider's blocked IPv4 path or a
mobile-data fallback. The observed active cellular data network had only IPv4.
If Android again suppresses the default IPv6 router after a network loss,
reprovisioning the phone's Wi-Fi may be necessary again. No global Android
bad-Wi-Fi policy, root setting or unsupported system override was applied.

The crash buffer also retained earlier native `libhiddify-core.so` SIGABRTs
at 13:17 and 14:03. Their single native frame does not establish the cause.
They were not reproduced or claimed fixed by the Wi-Fi recovery; the current
failed attempt had a separate, directly observed routing failure.

## Automatic recovery without additional system privileges

The user chose not to grant additional system privileges. No Shizuku helper,
global connectivity-policy change, root operation, or APK/source change was
made. Ordinary applications targeting Android 10 or later cannot toggle Wi-Fi
with `WifiManager.setWifiEnabled`; exceptions for device/profile owners and
system applications do not apply to Warpy:
https://developer.android.com/reference/android/net/wifi/WifiManager#setWifiEnabled(boolean)

The phone's imported reserve profiles were checked by Warpy's separate direct
profile-probe service while SNKT-IPv6 stayed selected. No usable IPv4 reserve
was established; the displayed checks were unavailable. This does not establish
whether those subscriptions are current or diagnose every reserve endpoint.

At 17:28 MSK, a Wi-Fi-bound IPv4 control returned HTTP 204 in 0.204 seconds;
a connection to the VPS IPv4 on TCP 8443 timed out. The phone's IPv6 default
route and acceptance of router advertisements remained present. The cellular
interface with an IPv6 address was an IMS network, not the Internet-capable
data network, so that address was not treated as a usable mobile fallback.

Server inspection confirmed the original Xray PID 1271531 on TCP 8443 and
Hysteria PID 1271672 on UDP 2443. Native server IPv6 HTTPS returned 204. These
processes are not standalone `xray.service`/`hysteria-server.service` units;
querying those nonexistent unit names is not evidence of stopped VPN cores.

Restoring the suppressed Android Wi-Fi IPv6 default route is therefore not
implemented or claimed fixed. Without additional system privileges, reliable
recovery from this specific condition needs an independently reachable ingress
or a repair to the underlying network. Repeatedly restarting the VPN core
cannot restore the missing physical route. The working phone SNKT-IPv6 and
desktop alternate VPN were preserved throughout these checks.
