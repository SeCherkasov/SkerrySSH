import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidMultiplatformLibrary)
    alias(libs.plugins.kotlinxSerialization)
}

kotlin {
    jvmToolchain(21)

    // expect/actual for classes/objects (SerialSystem) is still Beta — the flag removes a noisy warning.
    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

    jvm("desktop") {
        // kotlin("test") picks its backend from the Test task configuration: this enables JUnit 5
        testRuns["test"].executionTask.configure {
            useJUnitPlatform()
            // A packaged app's JVM carries this jpackage restart marker; the tests prove it never
            // leaks into a spawned inference host (see LlmHostCommandLine.scrubEnvironment).
            environment("_JPACKAGE_LAUNCHER", "1")
            // The test process environment is captured in the configuration cache. Track the
            // opt-in fixture settings explicitly so changing or unsetting one refreshes it.
            listOf(
                "SKERRY_RDP_HOST", "SKERRY_RDP_PORT", "SKERRY_RDP_USER", "SKERRY_RDP_PASSWORD",
                "SKERRY_RDP_DOMAIN", "SKERRY_OPENSSH_TESTS", "SKERRY_LOCAL_AI_MODEL",
                "SKERRY_LOCAL_AI_DOWNLOAD_IT", "SKERRY_BENCH",
            ).forEach { name ->
                providers.environmentVariable(name).orNull?.let { environment(name, it) }
            }
            // Read by LlamatikNativeIsaTest to decide whether a guard it cannot run is a failure or
            // a skip. A Gradle property rather than an environment variable: workers inherit the
            // daemon's environment, so a variable set on this invocation would not reach a daemon
            // an earlier step already started, and the guard would quietly skip.
            systemProperty("skerry.ci", providers.gradleProperty("skerryCi").getOrElse(""))
        }
    }

    androidLibrary {
        namespace = "app.skerry.shared"
        compileSdk = libs.versions.android.compileSdk.get().toInt()
        minSdk = libs.versions.android.minSdk.get().toInt()

        compilerOptions {
            jvmTarget = JvmTarget.JVM_21
        }
    }

    // Default hierarchy template + a shared JVM node jvmShared (desktop JVM + Android) under commonMain.
    // Customizing the template (rather than manual dependsOn) stays compatible with the default target grouping.
    applyDefaultHierarchyTemplate {
        common {
            group("jvmShared") {
                withJvm()
                // withAndroidTarget() only matches the old KotlinAndroidTarget; the target of the new
                // com.android.kotlin.multiplatform.library plugin is caught with a predicate on its name.
                withCompilations { it.target.name == "android" }
            }
        }
    }

    sourceSets {
        commonMain.dependencies {
            // api: Flow is part of the public ssh contract (ShellChannel.output)
            api(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
            // a single VaultCrypto on all targets (Argon2id + XChaCha20-Poly1305)
            implementation(libs.ionspin.libsodium)
            // api: okio.Path/FileSystem appear in the public FileVault constructor (commonMain)
            api(libs.okio)
            // multiplatform locks instead of JVM-only @Synchronized (FileVault implementation detail)
            implementation(libs.kotlinx.atomicfu)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
            // in-memory FileSystem for FileVault tests without a real FS
            implementation(libs.okio.fakefilesystem)
        }
        // Shared JVM source set (created by the template above): pure JVM/Java API for desktop and Android —
        // sshj transport, SFTP client, file-based host/known-hosts stores.
        val jvmSharedMain by getting {
            dependencies {
                // Client⇆server wire contract (shared with server — a single source of DTOs instead of a mirror).
                implementation(project(":sync-wire"))
                implementation(libs.sshj)
                // sshj logs via slf4j-api; without a binding SLF4J prints "No SLF4J providers
                // were found" and goes NOP. An explicit no-op provider removes that warning on
                // both targets (desktop + Android). runtimeOnly — the code never references slf4j-nop.
                runtimeOnly(libs.slf4j.nop)
                // Explicit: sshj's transitive bcprov is not visible on the compile classpath, while SshjTransport
                // references BouncyCastleProvider to replace the stripped-down system "BC" on Android.
                implementation(libs.bouncycastle.prov)
                // sshj pins bcpkix/bcutil to 1.80; without this they stay behind the bumped bcprov (1.85),
                // and 1.80's bcpkix references OIDs that moved in 1.85 -> NoSuchFieldError at runtime.
                // Pinning bcpkix to the same version aligns bcutil transitively.
                runtimeOnly(libs.bouncycastle.pkix)
                // Sync client (Phase 2): HTTP+WS to the self-hosted server. iOS is deferred — the client
                // lives in the shared JVM node (desktop + Android), same as the sshj transport.
                implementation(libs.ktor.client.core)
                // OkHttp rather than CIO: CIO bounds each response header line but not how many there
                // are, so a hostile server could stream headers until the app ran out of memory.
                implementation(libs.ktor.client.okhttp)
                implementation(libs.ktor.client.content.negotiation)
                // The frame codec alone: sockets to the server go through the client's own connector
                // (io/UntrustedWebSocket.kt), not Ktor's client plugin.
                implementation(libs.ktor.websockets)
                implementation(libs.ktor.serialization.kotlinx.json)
                // SRP-6a client side (verifier generator + client exchange).
                implementation(libs.nimbus.srp)
                // Local AI (Phase 3): llama.cpp behind a KMP binding — on-device GGUF
                // inference (desktop JVM + Android arm64) with no external calls. A single
                // LocalLlmRuntime implementation for both targets (LlamatikRuntime).
                implementation(libs.llamatik)
            }
        }
        val desktopMain by getting {
            dependencies {
                // Native access to serial ports (SerialSystem actual). Desktop only —
                // on Android, serial will go over USB-OTG as a separate implementation.
                implementation(libs.jserialcomm)
                implementation(libs.jna.core)
                // Real PTY for the local-shell transport (LocalShell actual): job control, window
                // size, raw mode on Linux/macOS/Windows. Bundles its own natives + JNA (compatible
                // with the JNA already on the classpath). Desktop only — Android uses a native helper.
                implementation(libs.pty4j)
                // Desktop libsodium loads its native library through goterl resource-loader
                // (ionspin transitive). Its pinned 2.0.2 breaks on non-ASCII install paths (Chinese
                // dirs/usernames, spaces) — isJarFile() passes percent-encoded URLs to new JarFile().
                // Override to 2.1.0 which decodes via URI; otherwise libsodium init crashes at
                // startup on Chinese paths. Android loads libsodium via JNA directly, unaffected.
                implementation(libs.goterl.resource.loader)
            }
        }
        androidMain.dependencies {
            // BiometricPrompt + CryptoObject for AndroidBiometricKeyStore (Keystore-fenced key)
            implementation(libs.androidx.biometric)
            // USB-OTG serial: CDC-ACM/FTDI/CP210x/CH34x drivers on top of the USB Host API (SerialSystem actual).
            implementation(libs.usbserial)
            implementation(libs.yubikit.android)
            implementation(libs.yubikit.fido)
        }
        val desktopTest by getting {
            dependencies {
                implementation(libs.sshd.core)
                // SFTP subsystem of the embedded server for SshjSftpClient integration tests
                implementation(libs.sshd.sftp)
                // e2e sync: a real self-hosted server is started inside the test, the client talks
                // to it over real HTTP — proof of the zero-knowledge round-trip.
                implementation(project(":server"))
                // The Netty engine + ktor core are needed by the test to start embeddedServer (for :server
                // these are implementation dependencies and do not reach the test transitively).
                implementation(libs.ktor.server.core)
                implementation(project.dependencies.platform(libs.netty.bom))
                implementation(libs.ktor.server.netty)
                // MockEngine: TDD for HTTP clients (OpenAiProvider) without a real network — we verify
                // the request (url/headers/body) and feed back canonical responses.
                implementation(libs.ktor.client.mock)
                // Self-signed server certificates for the RDP transport tests: an RDP host presents
                // one it generated itself, and the TLS upgrade has to be exercised against that shape.
                implementation(libs.bouncycastle.pkix)
                implementation(libs.bouncycastle.prov)
            }
        }
    }
}

// Kover coverage — applied via pluginManager; the classpath comes from the root buildscript.
pluginManager.apply("org.jetbrains.kotlinx.kover")
