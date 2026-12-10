# RGRemote QA Checklist

## Build

- Run from the repository root.
- `.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug --stacktrace` succeeds.
- `.\gradlew.bat assembleRelease` succeeds when release testing is in scope.
- No build file declares `kotlin.android`.
- `local.properties` and keystore secrets are not documented or staged.

## Release APK Install

- `app/build\outputs\apk\release\app-release.apk` exists after `assembleRelease`.
- `apksigner verify --print-certs` passes.
- An authorized signed release matches the approved release certificate.
- Release builds require signing configuration. Resolve the [public distribution blockers](docs/release-testing.md) before publishing.
- Install the artifact through an eligible Android Lab or approved device route.
- App launches after install without clearing required paired-device state unexpectedly.

## Roku MVP

- Scan discovers the TCL Roku TV on the same subnet.
- Scan does not show **Online** until `query/device-info` succeeds (SSDP alone is not enough).
- The status line shows the Roku service's power mode when available.
- Wake stays available when the saved Roku is offline. When Fast TV Start
  leaves the Roku service online with a dark panel, open More Controls and
  choose Wake explicitly. Failure gives connection or delivery feedback.
- Recoverable pre-write transport failures can retry and rescan. HTTP access
  rejection and uncertain post-write delivery produce distinct feedback.
- Reassign a saved address to a different Roku and confirm zero writes to it.
  Repeat with and without a competing saved row.
- `query/device-info` succeeds after Roku Network Access is Enabled or Permissive.
- D-pad, OK, Home, Back, Play, volume, mute, and power commands send as ECP keypresses.
- HDMI buttons use `InputHDMI1` through `InputHDMI4`.
- Status refresh reads `query/active-app` and displays HDMI inference only as a hint.

## Roku Connection Regression (manual)

Run on the same Wi-Fi as the TCL Roku TV after `testDebugUnitTest` passes.

1. **ECP gate.** Scan with the TV on. The app should report Online after device-info verifies the TV.
2. **Live control:** Send D-pad, Home, volume, and Power off; confirm TV responds.
3. **Wake / standby:** Put TV in standby (not full power off). Tap Wake; status should recover to online when ECP answers.
4. **Full off.** Verify Wake stays available and an unsuccessful wake reports the observed failure.
5. **Stale IP recovery.** Change the TV's DHCP address on an eligible test LAN. Scan or send Home to the saved target. Verify a single Home reaches the matching serial.
6. **Network access denied:** Use a TV setting that declines key commands.
   Confirm the app reports rejection promptly.
7. **Lifecycle and removal:** Restart discovery during active resolution,
   switch APs, background and resume, and remove a TV during recovery. Confirm
   old callbacks cannot move the saved address and removed targets get no retry.

## Google TV Phase 2

- mDNS discovery listens for `_androidtvremote2._tcp.`.
- Pairing generates an Android Keystore RSA client credential.
- Start pairing opens TLS on port 6467 and sends the v2 pairing handshake.
- Finish pairing accepts a 6-character hex PIN and stores the credential alias in Room.
- Remote commands use TLS on port 6466 and stay isolated from Roku code.
- Send a navigation, volume, text, and power command across a dropped link.
  Verify no duplicate frame after the write begins and that uncertain delivery
  stops a text batch. Verify later commands can reconnect.
- Remove or re-pair a device during negotiation and confirm the old endpoint or
  credential cannot send the application command.

## Watch Flows

- **Watch Google TV** requires a saved HDMI mapping, sends the Roku input command, waits, then sends Google TV Home.
- **Watch Roku** sends Roku Home and selects the Roku tile.
- App never claims automatic panel visibility detection.

## Visual QA — Halo Remote

Authoritative target: `docs/ui-target.md` plus `docs/reference/halo-*.png`.

- Dark and light layouts reproduce the minimal header, device chip, halo ring, glass dock, and More Controls affordance from the reference mockup.
- The idle ring shows no dots, arrows, or labels; direction arrows appear only while pressed.
- Each of the five ring zones (Up/Down/Left/Right/center) sends the correct command on the selected ecosystem.
- Hold-and-release on a ring direction leaves no stuck or delayed navigation (no queued commands after lift).
- Back, Home, and Power in the glass dock use correct ecosystem-specific semantics; Roku power with unknown power mode does not send `PowerToggle`.
- All secondary controls (volume, mute, transport, app shortcuts, HDMI, keyboard, watch mode) remain reachable via More Controls; Apps and Settings remain reachable.
- Device status reflects reachability. Offline Roku Wake and paired Google TV reconnect controls remain accessible.
- Deterministic previews (`ui/preview/VisualContractPreviews.kt`) exist for dark/light × Online/Checking/Offline/Not paired; screenshot baselines cover the same matrix once PR05 lands.
- Primary device check on Samsung S25 Ultra; also verify a small-phone profile and font scale 1.3x without clipping or overlap.
- Landscape and >=600dp widths keep the ring usable and secondary controls accessible.

## Pairing And Persistence

- Roku discovery and saved Roku device survive app restart.
- Google TV pairing credential alias is stored without exposing private key material.
- Paired Google TV commands work after app restart.
- Removing or replacing a device does not corrupt the other device lane.
- Room schema changes include a migration plan before release.

## Known Limitations

- Google TV Remote v2 is reverse-engineered and may break after OS updates.
- Roku active-app HDMI values are hints, not proof of visible panel input.
- Visual QA is screenshot/manual driven until the PR05 Roborazzi baselines land.
- Hardware verification requires devices on the same local network with multicast/NSD allowed.
