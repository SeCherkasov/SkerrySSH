# Android backup and device transfer

Skerry keeps local app data out of Android backup and device transfer. An in-place app update
should retain the vault. Before uninstalling or moving devices, make independent arrangements
to recover the vault and any device-local files.

The application manifest retains `android:allowBackup="false"`. The legacy
`fullBackupContent` resource excludes all nine storage domains. On Android 12 and later,
`dataExtractionRules` excludes those same domains separately under `cloud-backup` and
`device-transfer`. This covers app roots, files, databases and shared preferences in both
credential-protected and device-protected storage plus app-specific external files.
See [Android backup rules](https://developer.android.com/identity/data/autobackup)
for version and manufacturer differences. The policy concerns app data. It cannot control
copies that users save outside the application.

## Reproducing the check

Use only a disposable emulator with synthetic data. The migration test removes the app.
Follow [Android's transport test procedure](https://developer.android.com/guide/topics/data/testingbackup)
and use the serial of that emulator for every adb command.

1. Run `:androidApp:processReleaseMainManifest`, `:androidApp:assembleDebug` and
   `:androidApp:testDebugUnitTest`. Inspect both merged manifests and the packaged debug
   manifest with `aapt2 dump xmltree APK --file AndroidManifest.xml`. Inspect both packaged
   XML resources the same way. Expect nine legacy exclusions and eighteen modern exclusions.
2. Install the preceding debug APK, create a synthetic vault and add marker files to the app
   root, files, databases and shared preferences. Update with `adb install -r` using the
   same signing key. Compare the vault bytes before opening the updated app. Launch it
   once and return to Home so the package is eligible for testing.
3. Enable Backup Manager with the encrypted local transport selected. Run
   `bmgr backupnow --monitor app.skerry` in the device shell. Check the package result,
   since the overall operation can succeed for an excluded package.
4. Enable D2D test mode, select and initialize the test migration transport, then repeat
   the package backup. Check transport logs for the reason if preflight rejects the package.
   Reinstall after uninstalling, request a restore of only this package from the test set
   and check app storage for the vault and markers. Discard the emulator.

## Observed on API 36

Both merged manifests and the packaged debug resources matched the rules. Updating the
previous build preserved the encrypted fixture byte for byte. LocalTransport reported
`Backup is not allowed`. With D2D test mode enabled, the migration transport reported
that the package had no backup data and discarded the partial archive. Backup Manager
reported `ERROR_PREFLIGHT`. The restore request started zero packages and finished with
code `-1000`. The fresh app directory held only empty cache directories.

This verifies exclusion on that emulator. A successful end-to-end migration, physical OEM
transfer tools, an actual cloud backup and an older Android runtime remain untested.
