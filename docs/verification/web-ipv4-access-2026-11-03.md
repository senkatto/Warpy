# Shared website IPv4 reachability — 2026-11-03

Read-only checks around 12:58–13:00 MSK. The working replacement VPN remained
connected. No application, DNS, firewall, hosting, or VPN settings were changed.

## Local and server checks

- OS A lookups for both `auroom.one` and `nototron.ru` returned
  `89.125.86.185`. Neither lookup returned an AAAA record.
- Source-bound TCP probes explicitly selected Windows Ethernet interface 15
  with IP_UNICAST_IF and source `192.168.1.2`, while the VPN remained active.
  Ports 22, 80, and 443 on the VPS timed out at four seconds. The same direct
  probe to `1.1.1.1:443` connected successfully.
- Through the active replacement VPN, `auroom.one` returned HTTP 200 in 0.20 s.
  `nototron.ru` reset during TLS in that specific path, so that path does not
  establish external HTTPS availability for the latter site.
- SSH through the replacement VPN succeeded. From the VPS, verified HTTPS
  requests with each site's normal SNI/hostname resolved to `127.0.0.1:443`
  both returned HTTP 200 in 0.06 s. Certificate verification remained enabled.
  Caddy's active config contained both domains and their www aliases.

## Independent TCP 443 probes

Public Globalping measurement:
https://api.globalping.io/v1/measurements/2LE2LYn1cplRc9xKs00021R3Q

| Probe | ASN | Successful TCP connections |
| --- | --- | --- |
| Moscow, Moscow city telephone network | 25513 | 0/3 |
| Novosibirsk, MTS | 8359 | 0/3 |
| Saint Petersburg, Rostelecom | 12389 | 3/3 |
| Helsinki, Hetzner | 24940 | 3/3 |

The measurement targets the numeric IP on TCP 443 without an HTTP hostname or
TLS SNI. It therefore supports a shared destination/route problem affecting
the two websites from the failing access networks. It does not establish a
domain-specific block, universal Russian unavailability, an official registry
entry, or which organization/device drops the packets. Independent-probe
control measurements were not repeated in this check; the direct local
Cloudflare TCP control succeeded.

The current probes differ from the previous night's Kostroma/Rostelecom
sample: the Saint Petersburg probe is reachable now. Scope conclusions must
therefore remain network- and time-specific. Both website applications are
responding locally, while the shared public IPv4 remains inaccessible from
the tested MGTS/MTS paths. Repairing website code or changing their A records
to another domain on the same IPv4 would not repair that numeric-IP path.
