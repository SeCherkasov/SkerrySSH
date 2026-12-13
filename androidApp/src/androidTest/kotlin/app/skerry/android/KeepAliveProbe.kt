package app.skerry.android

import android.app.Activity
import android.app.Instrumentation
import android.app.NotificationManager
import android.content.Intent
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import app.skerry.shared.ssh.ConnectionType
import app.skerry.shared.ssh.SshAuth
import app.skerry.shared.ssh.SshTarget
import app.skerry.ui.connection.ConnectionUiState
import java.lang.ref.WeakReference
import java.net.InetAddress
import java.net.ServerSocket

/**
 * Disposable debug app only. Run with POST_NOTIFICATIONS granted on an API 36 emulator.
 * Rotation normally goes through configChanges, so explicitly request full Activity recreation.
 */
class KeepAliveProbe : Instrumentation() {
    @Volatile
    private var resumed = WeakReference<Activity>(null)

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun callActivityOnResume(activity: Activity) {
        super.callActivityOnResume(activity)
        if (activity is MainActivity) resumed = WeakReference(activity)
    }

    override fun onStart() {
        val result = runCatching {
            check(targetContext.packageName == "app.skerry.keepaliveprobe")
            targetContext.startActivity(Intent(targetContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            await("activity startup") { resumed.get() != null }
            KeepAliveWakeLockSetting.set(targetContext, true)
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { listener ->
                listener.soTimeout = 15000
                exercise(listener)
            }
        }
        val report = Bundle()
        report.putString("probe", result.exceptionOrNull()?.stackTraceToString()?.take(2000) ?: "PASS")
        finish(if (result.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED, report)
    }

    private fun exercise(listener: ServerSocket) {
        val sessions = KeepAliveRuntime.sessionsController()
        var id = ""
        runOnMainSync {
            val target = SshTarget("127.0.0.1", listener.localPort, "", ConnectionType.TELNET)
            id = sessions.open(null, "Loopback", "", target, SshAuth.Password(""))
        }
        try {
            listener.accept().use { socket ->
                await("first notification and wake lock") { active(id) }
                val retired = List(3) { recreate() }
                await("collection of retired activities") {
                    Runtime.getRuntime().gc()
                    retired.all { it.get() == null }
                }
                check(active(id))
                restartService(id)
                // The original socket must still deliver input after all three recreations.
                socket.soTimeout = 5000
                runOnMainSync {
                    val connected = sessions.tab(id)?.focusedPane?.controller?.uiState as ConnectionUiState.Connected
                    connected.terminal.typeInput("probe")
                }
                val received = StringBuilder()
                while (!received.endsWith("probe")) {
                    val byte = socket.getInputStream().read()
                    check(byte >= 0 && received.length < 4096)
                    received.append(byte.toChar())
                }
                runOnMainSync { sessions.close(id) }
                await("last session cleanup") { notificationCount() == 0 && !wakeLockHeld() }
            }
        } finally {
            runOnMainSync { sessions.close(id) }
        }
    }

    private fun recreate(): WeakReference<Activity> {
        val old = resumed
        runOnMainSync { checkNotNull(old.get()).recreate() }
        await("activity recreation") { resumed !== old && resumed.get() != null }
        waitForIdleSync()
        return old
    }

    private fun restartService(id: String) {
        val service = Intent(targetContext, SessionKeepAliveService::class.java)
        check(targetContext.stopService(service))
        await("service shutdown") { !wakeLockHeld() }
        targetContext.startForegroundService(service.setAction(SessionKeepAliveService.ACTION_SYNC_WAKE_LOCK))
        await("service replay") { active(id) }
    }

    private fun active(id: String): Boolean =
        KeepAliveRuntime.bridge?.snapshotSessions()?.keys == setOf(id) && notificationCount() == 2 && wakeLockHeld()

    private fun notificationCount() = targetContext.getSystemService(NotificationManager::class.java).activeNotifications.size

    private fun wakeLockHeld(): Boolean =
        ParcelFileDescriptor.AutoCloseInputStream(uiAutomation.executeShellCommand("dumpsys power"))
            .bufferedReader().useLines { lines ->
                lines.any { "PARTIAL_WAKE_LOCK" in it && "skerry:session-keepalive" in it }
            }

    private fun await(stage: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 15000
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < deadline) { stage }
            SystemClock.sleep(150)
        }
    }
}
