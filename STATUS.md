# RGRemote Status

RGRemote is a LAN-only Android remote for TCL Roku TVs and compatible Google TV
devices, including the original Onn target. It uses Compose and retains saved
devices and pairing metadata in Room. Google TV Remote v2 remains experimental.

## Reliability status

- Roku SSDP announcements and scans verify serial identity before persistence.
  Commands require recent identity evidence for the saved endpoint. Network
  changes and transport failures invalidate that evidence. A conflicting
  saved identity always requires a fresh probe.
- Roku wake sends MAC-addressed wake packets before an identity-checked Home
  request. Directed broadcasts use actual interface prefixes when available.
  An unreachable TV does not establish that wake is unsupported.
- Google TV maintains a serialized, endpoint- and credential-bound TLS
  session. It can reconnect on a recoverable cached-connection failure before
  writing a command. Once a command may have been written, a link failure is
  surfaced as uncertain delivery and subsequent commands open a fresh session.
- HDMI observations are hints. HTTP acceptance and a completed local TLS write
  do not confirm physical execution.

## Qualification

Use the CI-equivalent command from the repo root.

```powershell
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug --stacktrace
```

Physical TCL Roku and Onn/Google TV discovery, stand-by wake, PIN pairing,
AP handoff, and command execution require qualification on an eligible real-LAN
route. See [QA checklist](QA_CHECKLIST.md).

Public distribution requires separate Roku ECP authorization and an approved
release signer. See [release testing](docs/release-testing.md).
