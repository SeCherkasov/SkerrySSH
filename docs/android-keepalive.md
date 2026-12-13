# Check Android session lifetime

Use a disposable API 36 emulator. The probe installs an isolated debug app, enables its wake lock and opens a loopback Telnet connection. It needs no account or external host. Set `ANDROID_SERIAL` to the emulator before running the commands.

```sh
./gradlew -Pskerry.keepAliveProbe :androidApp:assembleDebug :androidApp:assembleDebugAndroidTest
apk=androidApp/build/keepAliveProbe/outputs/apk
adb install -r "$apk"/debug/*.apk
adb install -r "$apk"/androidTest/debug/*.apk
adb shell pm grant app.skerry.keepaliveprobe android.permission.POST_NOTIFICATIONS
adb shell am instrument -w app.skerry.keepaliveprobe.test/app.skerry.android.KeepAliveProbe
```

Look for `probe=PASS` and result code `-1`. The app normally handles rotation in place. The probe requests three full activity recreations and waits for weak references to all three old activities to clear. It restarts the foreground service, checks for one session notification plus its summary and a partial wake lock, sends input over the original socket, then closes the session and waits for both notifications and the lock to disappear. This checks service recreation while the process remains alive. Process death also terminates the socket.

Remove both packages afterwards.

```sh
adb uninstall app.skerry.keepaliveprobe.test
adb uninstall app.skerry.keepaliveprobe
```
