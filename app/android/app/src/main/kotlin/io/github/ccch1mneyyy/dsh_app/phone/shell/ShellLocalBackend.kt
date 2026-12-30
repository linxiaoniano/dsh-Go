package io.github.ccch1mneyyy.dsh_app.phone.shell

import android.content.Context
import android.os.Process
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs `/system/bin/sh` as the app's own UID. No Shizuku, ADB or root is involved;
 * SELinux and the app sandbox still constrain what the command can reach.
 */
internal class ShellLocalBackend(
    context: Context,
    private val onChanged: () -> Unit,
) {
    private val guard = Any()
    private val home = context.filesDir.path
    @Volatile private var channel: ShellLink? = null

    fun connect(wanted: () -> Boolean): ShellConnection {
        val uid = Process.myUid()
        channel?.takeIf { it.alive() && it.uid == uid && wanted() }?.let { return ShellConnection(it) }
        if (!wanted()) return ShellConnection(errorCode = "cancelled")
        val host = ShellHost(ShellJobCore { command, _ -> LocalShellProcess(command, home) })
        val link = ShellLink(
            backend = "app",
            exchange = { request -> host.handle(request) },
            transportAlive = { true },
            retire = { host.destroy() },
        )
        if (!link.probe() || link.uid != uid) {
            link.close()
            return ShellConnection(errorCode = "identityChanged")
        }
        val previous = synchronized(guard) {
            if (!wanted()) {
                link.close()
                return ShellConnection(errorCode = "cancelled")
            }
            channel.also { channel = link }
        }
        previous?.close()
        onChanged()
        return ShellConnection(link)
    }

    fun disconnect() {
        val old = synchronized(guard) { channel.also { channel = null } }
        old?.close()
        onChanged()
    }
}

/** `setsid` makes the shell a process-group leader so cleanup can kill its whole tree. */
internal class LocalShellProcess(command: String, home: String) : ShellOwnedProcess {
    private val process = ProcessBuilder("/system/bin/setsid", "/system/bin/sh", "-c", command).apply {
        environment().clear()
        environment().putAll(localShellEnvironment(home))
        directory(File(home))
        redirectInput(File("/dev/null"))
    }.start()
    private val stopped = AtomicBoolean(false)

    override val stdout = process.inputStream
    override val stderr = process.errorStream

    override fun waitFor(): Int = process.waitFor()

    override fun terminate() {
        if (!stopped.compareAndSet(false, true)) return
        runCatching { Os.kill(-process.pid().toInt(), OsConstants.SIGKILL) }
        runCatching { process.destroyForcibly() }
    }

    override fun close() {
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
        runCatching { process.outputStream.close() }
    }
}
