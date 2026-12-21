# ClipSync

ClipSync 让 Android 设备和 Windows 电脑共用一个剪贴板：在任一设备上复制的文本、图片和文件，都能在其他设备上直接粘贴。

[English](https://github.com/lcebot/clipsync/blob/main/README.md)

## 功能

- **设备直连：** 同一网络里的设备会自动发现彼此并直接连接，不经过服务器中转。不在同一网络时，也能通过公网地址或 DDNS 域名直接连接。
- **文件同步：** 可一次性复制多个文件到剪贴板并同步，支持断点续传、传输去重。同一网络里的设备只从互联网下载一次，再在局域网里互相转交。
- **通过分享加入剪贴板：** 将文件分享到 ClipSync 即可加入剪贴板并同步，文件数量不限。可通过此功能绕过部分 ROM 对剪贴板文件数量的限制。
- **注重隐私：** 所有内容都经过加密，密钥自动轮换。

## 安装

需要 Android 15 或更高版本、64 位 ARM 处理器，以及 64 位 Windows。在 [Releases](https://github.com/lcebot/clipsync/releases) 下载 `app-release.apk` 和 `windows.zip`，所有设备使用的版本需一致。

Android 的 APK 可直接安装。Windows 上需要把 `windows.zip` 解压到一个固定的文件夹，然后运行 `install.ps1` 开放防火墙端口并注册任务计划自启动，卸载时运行 `uninstall.ps1` 即可恢复原状。解压前请先在 `windows.zip` 的属性中勾选“解除锁定”，否则 PowerShell 会拒绝运行脚本。

## 配对

1. 先在一个设备上生成密钥：在 Android 的设置向导里选择“生成新密钥”，或在 Windows 点击“配对新设备”。之后会显示九位数字的配对码。
2. 在其他设备上选择“配对并获取已有密钥”，输入配对码，再到发起配对的设备上确认。
3. 跨网络连接时，可打开“通过地址直连”填入地址，例如使用 DDNS 域名。被连接的设备需要有公网 IPv6 或 IPv4 地址并开放 TCP 47521 端口。使用 IPv4 时通常需要在路由器设置端口转发。

## LSPosed 模块

Android 只允许前台应用读取剪贴板，所以没有 root 时，ClipSync 只能在打开时发送复制的内容，接收不受影响。启用模块后，每次复制都会立即发送剪贴板内容，Android 也不会再在后台冻结 ClipSync。模块要求支持 Xposed API 102 的 LSPosed。

## 隐私

ClipSync 不使用中心化中转服务器，设备之间直接通信。不添加直连地址时，所有内容都只在局域网里传输。日志只记录文件名和大小，不记录复制的内容。收到的文件默认两小时后自动删除。

## 许可证

[GPL-3.0](https://github.com/lcebot/clipsync/blob/main/LICENSE)。
