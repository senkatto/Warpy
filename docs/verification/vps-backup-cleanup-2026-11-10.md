# VPS backup and conservative cleanup — 2026-11-10

## Result

The verified cleaned backup is on the user's PC:

`D:\Backups\AdminVPS\2026-11-10-pre-migration`

- Clean filesystem archive: `server-clean.tar.zst`, 5,531,057,069 bytes.
- Portable Docker image archive: `docker-images.tar.zst`, 969,126,931 bytes.
- Separate logical database copies, private container/configuration inventory,
  verification records and Russian recovery notes are in the same folder.
- An initial full pre-cleanup archive was downloaded and verified before any
  deletion. It was removed locally only after the cleaned replacement passed
  complete verification. The final backup does not retain that obsolete copy.
- Folder access is restricted to the current Windows user, SYSTEM and local
  administrators. Credentials and application data were not committed to Git
  or uploaded publicly.

Root filesystem use decreased from 18,400,382,976 to 14,593,163,264 bytes:
**3,807,219,712 bytes reclaimed** (about 3.81 GB / 3.55 GiB). Final available
space was 15,395,635,200 bytes. These measurements include removal of the
temporary server-side backup staging area.

## Preservation and consistency

The server, active desktop VPN, applications and databases were not stopped.
No DNS, firewall, kernel-network, client-profile or service configuration was
changed. PostgreSQL dumps used the running containers' own PostgreSQL 16 tools.
All custom dumps were fully rendered by `pg_restore` to `/dev/null` without
connecting to a target database. Global roles and permissions were saved.

- PostgreSQL: Nototron and vacancies databases plus their maintenance databases.
- Redis: authenticated RDB export verified with `redis-check-rdb`; the temporary
  export file inside the container was removed afterwards.
- Six SQLite stores: online backup API, destination switched to DELETE journal
  mode and closed explicitly; copies passed `PRAGMA quick_check`.
- Total database files: 13, including two PostgreSQL globals files. SHA-256
  values matched on the PC. Last database-snapshot completion was
  `2026-11-10T13:12:59.998390Z` (16:12:59 Moscow).
- All 17 container image IDs were present in the OCI export index. All 244
  exported OCI blobs passed their content-addressed SHA-256 checks.

The filesystem archive keeps numeric ownership, modes, ACLs, xattrs, hard links
and sparse-file information. Pseudo filesystems, runtime sockets, external
mounts, swap and mounted Docker rootfs views are excluded. Persistent Docker
volumes, containerd/Docker storage, application code/data, `/etc`, `/root`,
certificates, SSH keys and installed software are retained.

This is a live file backup with individually consistent database copies, not
an atomic VM/disk snapshot. No clean-host full recovery was performed. Recovery
instructions explain mountpoint/swap preparation, logical database restoration,
Docker loading and the old-IP settings that must be checked after migration.

## Cleanup applied

An exact-path manifest was generated before cleanup. Candidates were regular,
single-link files under reviewed old-backup, rotated-log and package-cache
locations. Docker bind sources, mounted data, open files, symlinked paths and
current named rollback archives were protected. Deletion rechecked device,
inode, type, size, modification timestamp and SHA-256 for each file.

- 832 old backup files removed: 1,414,211,003 bytes.
- 66 rotated log files removed: 536,631,549 bytes.
- 26 old atop files removed: 392,914,945 bytes.
- 11 old sysstat files removed: 14,399,024 bytes.
- Total manifest deletion: 935 files / 2,358,156,521 bytes.
- Large current syslog truncated in place, preserving inode/ownership/mode:
  235,055,447 previous bytes.
- Journald rotated and vacuumed with its native tool to a 100 MB target;
  reported reclaimed archived journals: 420.8 MiB.
- Docker's native image prune removed unused images older than seven days;
  reported reclaimed space: 468.8 MB. All 17 remaining images are referenced.
- No container or volume prune was run. All 19 containers (18 running and one
  intentionally created/stopped) and all 13 volumes were retained.
- Latest Auroom/Fendino rollback archives remain on the server for operational
  rollback, but are excluded from the clean PC archive as redundant copies.
- Temporary server staging and the temporary pre-cleanup PC archive were
  removed after successful backup verification.

## APT exception

All 78 package-cache candidates were skipped because existing package jobs
hold the APT locks. The observed `apt-get` PID 2637125 started on October 11 and
remained waiting. `apt-get clean` returned the expected lock error. No package
process was killed, no lock file was forcibly removed and no package was
uninstalled. The regenerable package cache is omitted from the cleaned backup.
Investigating the stuck package job is separate from this file-cleanup task.

## Verification

- Initial archive SHA-256 matched server and PC; full tar/zstd traversal passed
  before deletion. GNU tar and zstd both returned 0.
- Clean archive SHA-256:
  `1e7e1e540a382b16e46cff0ad1876be00979a27b1f5c10461af34f80b099f98f`.
- Clean archive: 267,835 entries, 11,013,512,964 payload bytes; full traversal
  and checksums passed, as did all 13 database-file checks.
- All 11,986 protected application/configuration files matched before/after
  cleanup and in both archives. The independently changing x-ui telemetry
  cache `system_metrics.gob` was retained but excluded from immutable-file
  comparison; it is not a configuration or credential store.
- No deleted manifest entries, nonempty server log payloads, package-cache
  payloads or retained nested rollback files were present in the clean archive.
  Log directory structure and permissions were preserved.
- Container IDs, statuses, start timestamps, image IDs and health states were
  unchanged. Critical native service identities/start timestamps also matched.
- The two existing SSH website-entry units retried automatically during the
  run; no manual restart of those units or VPN cores was performed.
- All nine sampled local HTTP application/API checks returned 200 and matched
  their pre-cleanup responses. No Docker bind source was missing.
- Physical home Ethernet HTTPS checks to Auroom and Fendino returned 200 with
  valid certificate verification after cleanup.

Only private backup artifacts contain full database/configuration material.
This tracked report intentionally contains no credentials or customer data.
