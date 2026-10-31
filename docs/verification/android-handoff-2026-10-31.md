# Android network handoff verification — 2026-10-31

The reported failure persisted on public Android 1.0.8: internet access after
leaving Wi-Fi required manually stopping and starting Warpy.

## Change

When the selected physical connection changes, the session reducer now closes
the old core and Android TUN before starting and validating a replacement session.
Previously, it retained the TUN and reset core connections. A successful local
HTTP proxy probe cannot establish that the retained TUN still carries app traffic.
Changes to DNS or metering on the same physical connection still avoid a rebuild.
Manual stop cancels a pending handoff rebuild.

This is a recovery change addressing that gap, not a confirmed diagnosis of the
original street failure: both baseline scripted handoffs passed on public 1.0.8.

## Verification

- 207 production JVM tests passed, including established-session replacement,
  recovery without another network callback, and stop during a handoff rebuild.
- Production lint: 0 errors, 22 existing warnings.
- Production APK signature verified with the existing release certificate.
- Installed over the existing app on OnePlus 15 with Android 16. MainActivity
  launched successfully and the saved VLESS SNKT connection resumed.
- With the screen off, tested Wi-Fi to cellular and back, then a complete network
  outage followed by cellular and Wi-Fi recovery. All four handoffs created new
  Android VPN networks (145 → 146 → 148 → 150 → 152).
- Each post-handoff HTTPS request returned HTTP 200 through the VPN. A 1 MiB
  download also completed. Logged handoff-to-validation times were about 2–4 s.
- Wi-Fi and mobile data were restored. Temporary on-device diagnostic files
  were removed after collection.

The production-signed APK was copied to `D:\Sync\VetomenAPK\Warpy.apk`.
SHA-256: `7c984a2fc04534a5fca66536fedbd250675163424dded00d11444100d5763040`.
The public version remains 1.0.8 (25); this is a local test update. No public
release, Windows changes, or server changes were made. A real street transition
and extended use remain to be verified by the user.
