# VLESS outage and Android handoff investigation — 2026-11-01

The user reported a simultaneous VLESS failure on home Wi-Fi around 20:10 MSK
and another loss of connectivity after leaving Wi-Fi. The test phone already
had the local TUN-rebuild update from commit `230614e` installed.

## Captured evidence

- Android's retained network metrics show replacement VPN networks around
  20:05 and 20:11, with DNS requests timing out for 10–20 seconds. The Wi-Fi
  network itself remained present. These metrics identify stalled requests,
  not whether the original cause was DNS, transport, or the remote server.
  Error percentages alone are not diagnostic: blocked queries also fail during
  healthy operation.
- At 20:15:29, after Wi-Fi was lost, a new VPN network over cellular was
  established. Further replacement networks appeared at 20:17:47 and 20:17:58;
  the app's retained status events include a manual stop at 20:17:57.
- No Warpy process crash or process kill was recorded during the incident.
  The small Android logcat buffers had already overwritten its detailed logs.
- Xray and Hysteria remained running under `x-ui.service`, whose activation
  timestamp is October 29. No restart, recent kernel failure, or Xray error was
  found for the reported time. The VLESS IP-limit jail had zero failures/bans.
  Connection tracking, available RAM, disk space, and process limits were not
  exhausted at inspection time; this does not reconstruct historical usage.
- Independent VLESS requests bound to the PC's physical Ethernet address
  succeeded on public port 2053 and backend port 8443, twice each (0.58–1.06 s).
  Server direct and WARP requests also succeeded. These are current checks,
  not proof that service was healthy at 20:10.
- With the phone screen off, a controlled Wi-Fi → cellular → Wi-Fi handoff
  rebuilt both VPN sessions. Four requests through the Android TUN returned
  HTTP 204 in 0.74–0.96 s. Recovery validation completed about 3 seconds after
  the selected physical network changed. Wi-Fi was restored automatically.
  The reported street failure did not reproduce in this check.

## Verified recovery defect

The session runtime treated every core-start exception as a terminal failure.
If the physical network disappeared during startup and the service wrapped an
I/O exception, it cleared the desired running state and could no longer retry
when the network returned.

For an I/O startup failure while no physical network is available, the runtime
now enters its existing network-wait path. It preserves the user's running
intent and rebuilds the session when a network becomes available, including
when no new callback arrives. Manual stop still cancels the wait. Configuration
errors retain the existing terminal behavior.

Both new regression tests failed before this change. This is a confirmed code
defect and a narrowly scoped recovery fix; the available evidence does not prove
it caused the simultaneous home VLESS outage or this particular street failure.

The active PC VPN and server configuration were left unchanged. There is no
public version increment or GitHub release for this local update.

## Build and installation

- All 209 production JVM tests passed after the change; lint reported 0 errors
  and 22 existing warnings. The two new tests cover retry after a wrapped I/O
  startup failure and cancelling that retry with manual stop.
- The production APK was verified against the existing release certificate,
  installed over the test phone's application, and MainActivity launched cold
  successfully. The retained SNKT profile reconnected. A request through the
  Android TUN returned HTTP 204; the app displayed SNKT / VLESS as connected.
- The APK also replaced `D:\Sync\VetomenAPK\Warpy.apk`. SHA-256:
  `24113156100f2b8d70bbf83658b7f707ab6f0c2c0d4981b1d1f34c41b65d991e`.
- After installation, a second screen-off test removed both physical networks,
  restored cellular, then restored Wi-Fi. Both post-outage requests returned
  HTTP 204 through the Android TUN (1.51 s / 1.15 s), without using the VPN
  button. A subsequent 1 MiB download completed in 0.88 s. Wi-Fi and mobile data
  were restored, and the VPN foreground service remained active. This tests the
  device's normal recovery path; the narrower startup I/O race was reproduced
  deterministically in JVM tests, not induced on the phone.
