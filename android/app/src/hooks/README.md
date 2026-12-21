# Test build

`app-hooks.apk` is the release build plus commands sent over adb, for testing several devices on one
desk. It is signed like the release build and installs over it, keeping the pairing and the settings.
Only the shell can send the commands, as each entry point asks for the DUMP permission.

## Commands

Every command answers with the device's state as JSON in the broadcast's result data: its node id and
name, the links forced to internet, its own limits, each connected peer with its link and roster, and
the share sheet's and the copy's progress.

```sh
R="-n io.github.lcebot.clipsync/.TestHooksReceiver"
adb shell am broadcast $R --es cmd dump
adb shell am broadcast $R --es cmd internet --es peers "Pixel 9,DESKTOP-1"   # or all, or none
adb shell am broadcast $R --es cmd limits --es internet 10M --es lan 100M
adb shell am broadcast $R --es cmd answer --es choice skip                     # or all, or cancel
adb shell am broadcast $R --es cmd background
adb shell am broadcast $R --es cmd reload
adb shell am start -n io.github.lcebot.clipsync/.TestShareActivity --es files 180M,2M
```

`internet` makes the links to the named peers count as over the internet although they are on one
LAN, matched on the device name or on the start of the node id. Both ends of a link have to be told,
as each judges the link for itself, and the service reconnects so that the change applies at once.
On Windows the same comes from a JSON file named by the `CLIPSYNC_TEST_HOOKS` environment variable,
`{"internet": ["Pixel 9"]}`, read at each connection.

`TestShareActivity` makes one file of each size, each with new content, and shares them with
"Copy to ClipSync" as another app would.

## Removing it

Delete `src/hooks`, `src/release`, the `hooks` build type in `build.gradle.kts`, the two calls to
`TestHooks` (in `Connection` and `SyncService`), the workflow's test build step, and on Windows
`clipsync_testhooks.py` with its import and two calls in `clipsync.py`.
