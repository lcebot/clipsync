# ClipSync

ClipSync gives Android devices and Windows PCs one shared clipboard: text, images and files copied on any device can be pasted straight away on the others.

[中文说明](https://github.com/lcebot/clipsync/blob/main/README_zh.md)

## Features

- **Direct between devices:** Devices on the same network find each other and connect directly, with no server in between. On different networks, they can still connect directly through a public address or a DDNS name.
- **File sync:** Several files can be copied to the clipboard at once and synced, with interrupted transfers resumed and nothing sent twice. Devices on one network download a file from the internet only once, then pass it to each other over the LAN.
- **Add to the clipboard by sharing:** Files shared to ClipSync go onto the clipboard and are synced, any number of them at once. This also gets around the limit some ROMs put on how many files the clipboard can hold.
- **Private:** Everything is encrypted, and the key rotates automatically.

## Install

ClipSync needs Android 15 or later on a 64-bit ARM processor, and 64-bit Windows. Download `app-release.apk` and `windows.zip` from [Releases](https://github.com/lcebot/clipsync/releases), and keep every device on the same release.

The APK installs as is. On Windows, unzip `windows.zip` to a folder that will stay put and run `install.ps1`, which opens the firewall port and registers a scheduled task that starts ClipSync at sign-in. Before unzipping, tick Unblock in the properties of `windows.zip`, or PowerShell will refuse to run the scripts. Running `uninstall.ps1` puts everything back as it was.

## Pairing

1. First create a key on one device: **Create a new key** in the setup guide on Android, or **Pair new devices** on Windows. It then shows a nine-digit code.
2. On the other devices, choose **Pair and get the existing key**, enter the code, and confirm on the device that started the pairing.
3. To connect across networks, turn on **Direct connection by address** and add an address, such as a DDNS name. The device being connected to needs a public IPv6 or IPv4 address with TCP port 47521 open. With IPv4, this usually also means a port forward on the router.

## LSPosed module

Android lets only the app in the foreground read the clipboard, so without root ClipSync sends what is copied only while it is open, though receiving is not affected. With the module, every copy is sent as it happens, and Android no longer freezes ClipSync in the background. The module requires an LSPosed version with Xposed API 102.

## Privacy

ClipSync has no central relay server, and devices talk to each other directly. With no direct address added, everything stays on the local network. The log records file names and sizes but never what is copied. Received files are deleted after two hours by default.

## License

[GPL-3.0](https://github.com/lcebot/clipsync/blob/main/LICENSE).
