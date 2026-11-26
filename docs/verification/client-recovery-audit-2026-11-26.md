# Warpy connection recovery audit — 2026-11-26

Reviewed connection validation, displayed uptime, physical network handoff,
recovery after loss of connectivity, and cancellation of pending recovery in
Android and Windows Warpy 1.0.8.

## Android

- The previous validator accepted HTTP 200 and redirects from endpoints
  expected to return 204. It now requires 204 over HTTPS and a live VPN
  interface. The session and UI clear the connected timer on recovery and
  show network waiting when the physical connection disappears.
- The network monitor waits for a default route, excludes known captive
  portals, and rechecks the selected network after settling. Changes to IPv4
  addresses or default routes now trigger recovery on the same interface.
- 219 production JVM tests passed. Production lint completed with zero errors
  and 37 warnings. The signed APK was installed over the existing app on the
  OnePlus 15 and MainActivity launched successfully.
- On the previous build the controlled Wi-Fi → cellular → Wi-Fi test already
  passed (6.7 s and 4.4 s). On the new build, successful HTTPS responses
  through the same VPN exit returned after 7.0 s and 4.3 s respectively.
- With both radios temporarily off, the main screen showed “Ожидание сети”
  and HTTPS failed as expected. After restoring cellular and then Wi-Fi, Warpy
  created replacement VPN networks and HTTPS returned through the same exit
  after 3.4 s and 5.2 s. Both radios were restored.
- The APK at `D:\Sync\VetomenAPK\Warpy.apk` has SHA-256
  `1c11950ec07a0662e685bbb6d033553f95ce1d7174ec67246401c74c8b8b9aa9`.

## Windows

- Startup and recovery checks now require a DNS response through the system
  TUN as well as a working proxy path. A successful selector delay check
  alone can no longer mark a broken system TUN as connected.
- 99 Rust and 130 JavaScript tests passed. Four opt-in Rust tests were skipped
  in the default run. The opt-in DNS probe also passed against the running
  `warpy-tun` adapter. Both DNS probe hosts were resolved through that adapter.
  The installed service and core retained their process IDs, and an HTTPS
  request returned 204 through the active connection.
- The new build is for a later installation. The installed Windows service
  was kept running throughout the audit.
- The installer at `D:\Sync\VetomenAPK\Warpy-setup.exe` has SHA-256
  `ac9037977a4f308ec417956839f0263c819d10b8fe644091251c0084e2f2bb38`.
  Its updater signature passed verification.

The original multi-hour Android outage did not recur in the controlled checks.
Those checks exercise the recovered data path on one phone and one profile.
