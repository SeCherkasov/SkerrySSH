# Android HTTPS regression check

Run from the repository root with the usual Android build environment, OpenSSL, Python 3 and
`adb` on PATH. Use a disposable running emulator. Substitute its serial from `adb devices`.

```sh
python3 androidApp/src/androidTest/https_probe.py emulator-5554
```

The script generates two short-lived local certificate chains. Only the first root is added
to a temporary [debug trust configuration](https://developer.android.com/privacy-and-security/security-config#debug-overrides).
Only the opt-in debug build uses those resources. Its application ID is `app.skerry.tlsprobe`.
The script refuses to replace an installed probe, binds two loopback servers, forwards their
ports with adb and removes its forwards, packages and temporary files on exit. No system
certificate store changes or real accounts are needed.

The instrumentation calls the standard constructors for `KtorSyncClient` (ping and pull)
and `OpenAiProvider` (model discovery and streaming chat). A successful run prints
`probe=PASS` and instrumentation code `-1`. On an API 36 emulator the matching IP certificate
worked for all four calls. Ping returned false on both invalid endpoints. The other requests
reported network errors with the following causes.

| Presented identity | Expected cause |
| --- | --- |
| Trusted chain for 127.0.0.1 accessed as localhost | SSLPeerUnverifiedException |
| Matching IP, root outside the test trust store | SSLHandshakeException |

## Android lint

Debug lint identifies `TrustAllX509TrustManager` in `org.bouncycastle:bcpkix-jdk18on:1.85`.
The anonymous manager returned by the EST utility
`org.bouncycastle.est.jcajce.JcaJceUtils.getTrustAllTrustManager()` accepts server chains
without checking them. The dependency is present on the shared SSHJ classpath. No Skerry
call site uses that EST helper. Both paths above use the Ktor OkHttp engine in
`shared/src/jvmSharedMain/kotlin/app/skerry/shared/io/UntrustedHttpClient.kt` with the default
certificate and hostname checks. The warning remains visible. Recheck this assessment if the
dependency, HTTP engine or client trust configuration changes. This test covers these client
paths only and does not audit every transitive use of the provider.
