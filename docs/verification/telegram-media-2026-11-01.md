# Telegram media investigation — 2026-11-01

Reported on the OnePlus 15 using Warpy SNKT/VLESS. The installed client was the
production-signed local 1.0.8 handoff update from commit `230614e`; Telegram was
13.1.1. Telegram's UID was included in the Android VPN, rather than bypassed.

## Observations

- A video download remained around 3 MB of 32.8 MB and made little progress.
- A separate 5,000,000-byte HTTPS download through the phone's same SNKT tunnel
  completed in 1.148456 s, approximately 34.8 Mbit/s.
- The VPS had no failed service units, around 1.9 GiB available RAM, and only
  50 pages of kernel TCP memory at the sampled instant. WARP had no restarts and
  remained below its existing 400 MiB cgroup limit.
- Existing Xray rules sent Telegram directly from the VPS. Direct and WARP TCP/HTTP
  reachability checks to a Telegram DC both completed quickly. These short checks
  do not measure authenticated Telegram media throughput.
- Canceling and resuming only the file download did not resolve the symptom.
- Temporarily switching only the phone to the server's Hysteria profile did not
  resolve it either. The phone was then returned to SNKT and its tunnel verified.

## Resolution and limits

The user fully stopped Telegram through Android app settings, reopened it, and
confirmed that the same video downloaded. This supports a stalled Telegram
connection or transfer-queue explanation, but does not identify the exact internal
fault or establish that recurrence is impossible.

No server configuration, client code, public version, or release artifact was
changed for this issue. The PC VPN was kept running. Temporary on-device diagnostic
files and local screenshots/UI dumps remain: automatic review rejected the cleanup
command without giving a reason. Local diagnostic files are in the ignored backup
directory and are not included in Git.

## Follow-up: automatic recovery feasibility

Tested the hypothesis that core shutdown leaves application TCP streams waiting
silently. A controlled streaming HTTPS response was active through SNKT when the
phone VPN was stopped. Curl immediately reported `Recv failure: Connection reset
by peer` (exit 56), after receiving 120 bytes; the transfer ended at 2.278233 s,
rather than waiting for its 25 s timeout. SNKT was restarted and an independent
HTTPS request succeeded. The PC VPN was not changed.

This test does not support adding another connection-close operation to shutdown.
The healthy proxy check also cannot diagnose an internal Telegram transfer queue.
No automatic reset heuristic or client source change was introduced on this basis.
Disabling Telegram streaming playback was proposed as a reversible compatibility
test, with the explicit tradeoff that videos must finish downloading before playback;
it is not yet a verified remedy for the reported stall.

The user chose to preserve streaming playback, so that setting was not changed.
They then reported a first-time GIF taking about five seconds to load; its size
was unknown. No VPN restart was observed during the checked window. A separate
5,000,000-byte public Telegram APK range download completed through the phone's
SNKT tunnel in 1.847443 s; the same range completed directly on the VPS in 0.562394 s.
This is an HTTP hosting-path check, not a measurement of that native GIF transfer.

During a short aggregate Telegram UID traffic-counter capture, the user tried new
media and confirmed that everything was loading immediately. The frozen-download
symptom was not reproduced. These aggregate counters cannot identify Telegram's
internal request or decoder state. No permanent fix, newer verified Telegram
download-loader patch, client-code change, or server-route change was established.
