# RGRemote Build Qualification and Release Testing

## Debug qualification

Run from the repository root.

```powershell
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug --stacktrace
```

The debug APK is `app/build/outputs/apk/debug/app-debug.apk` with application ID
`com.rgremote.app.debug`. Use the approved Android Lab route for managed
installation and smoke checks. Use an eligible real-LAN route and compatible
TVs for the discovery, pairing, wake, and execution cases in the
[QA checklist](../QA_CHECKLIST.md).

## Release artifact

`assembleRelease` builds the minified release variant. `app/build.gradle.kts`
uses the release signing configuration only when the local
`keystore.properties` exists. The release task refuses to build without that configuration.
Checks for an authorized release must verify the actual artifact with
`apksigner verify --print-certs`, compare it with the intended signer,
and exercise the installed release variant. Keep signing material outside
source control and follow the approved release workflow.

## Public distribution

Roku's developer ECP documentation covers local discovery and command shapes.
It also states that ECP commands may not be sent from third-party platforms,
explicitly including mobile applications. Roku's consumer support article
describes third-party apps as technically possible while discouraging their use.
These sources do not establish distribution authorization for RGRemote.
Resolve that restriction with Roku before distributing ECP functionality.
[Roku ECP documentation](https://developer.roku.com/dev/docs/external-control-api)
[Roku support](https://support.roku.com/article/article/install-the-mobile-app)

Android documents runtime LAN access enforcement for apps targeting API 37 and
higher. RGRemote currently targets API 36. Recheck discovery and LAN access
requirements at the next target-SDK upgrade.
[Android local network permission](https://developer.android.com/privacy-and-security/local-network-permission)

Remote v2 behavior is based on observed implementations such as
[androidtvremote2](https://github.com/tronikos/androidtvremote2).
Acceptance of a frame by the local TLS stack is not an execution acknowledgment.
