# Moonlight Tizen Android Installer

An Android companion app for sideloading **Moonlight Tizen** (`.wgt`) directly onto Samsung Smart TVs (Tizen 5.5+) from your phone over Wi-Fi, without needing a PC or Tizen Studio.

## Features

- **SSDP TV Discovery:** Automatically finds Samsung Smart TVs on the local network and displays Developer Mode status and configured `Host PC IP`.
- **GitHub Release Downloads:** Fetches `.wgt` releases (`Moonlight.wgt` and `Moonlight-ForceGM.wgt`) directly from `rtmonteiro/moonlight-tizen`, or lets you pick a local `.wgt` file from your phone.
- **On-Device Certificate & WGT Signing:** Authenticates with your Samsung account (local OAuth callback on port `4794`), generates Author & Distributor certificates for your TV's DUID, caches them locally for future updates, and signs the `.wgt` with SHA-512 XML-DSig.
- **Install / Update / Launch / Uninstall:** Communicates directly with the TV over SDB (TCP port `26101`).

## Samsung TV Setup

1. On your Samsung TV, open the **Apps** screen.
2. Press `1`, `2`, `3`, `4`, `5` on the remote to open the **Developer Mode** dialog.
3. Turn **Developer Mode** **ON**.
4. Enter your **phone's Wi-Fi IP address** (shown at the top of this app) as the **Host PC IP**.
5. Power off the TV completely (hold the Power button until the Samsung logo appears) and turn it back on.

## Building the APK

Requires JDK 17+ and the Android SDK (`ANDROID_HOME`).

```bash
cd android-installer
gradle assembleRelease
```

The APK will be generated at:
`android-installer/app/build/outputs/apk/release/app-release.apk`
