package me.rerere.workspace

import android.content.Context
import android.content.Intent
import android.os.Environment
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

/**
 * [WorkspaceShellRunner] implementation that executes commands via Termux intents.
 *
 * Commands are written to a temporary script file, then dispatched to Termux via the
 * `com.termux.RUN_COMMAND` broadcast intent. Termux executes the script and writes
 * stdout/stderr/exit code to result files under shared storage
 * (`Android/data/<app-pkg>/files/termux-workspace/`). The runner polls those files
 * until they appear or the timeout elapses.
 *
 * Requires Termux (com.termux) to be installed on the device.
 */
class TermuxWorkspaceShellRunner(
    private val appContext: Context,
) : WorkspaceShellRunner {

    private val resultDir: File by lazy {
        val ext = appContext.getExternalFilesDir(null)
            ?: Environment.getExternalStorageDirectory()
        File(ext, "termux-workspace").apply { mkdirs() }
    }

    override fun execute(context: WorkspaceShellContext): WorkspaceCommandResult {
        if (!isTermuxAvailable()) {
            return WorkspaceCommandResult(
                exitCode = 127,
                stdout = "",
                stderr = "Termux is not installed on this device",
            )
        }

        val runId = java.util.UUID.randomUUID().toString().take(8)
        val scriptFile = File(resultDir, "cmd_$runId.sh")
        val stdoutFile = File(resultDir, "out_$runId.txt")
        val stderrFile = File(resultDir, "err_$runId.txt")
        val exitFile = File(resultDir, "exit_$runId.txt")

        // Clean up any stale result files from a previous run with the same id
        listOf(stdoutFile, stderrFile, exitFile).forEach { it.delete() }

        // Write the command as a shell script that captures stdout/stderr/exit code
        val cwd = if (context.cwd.isNotBlank()) context.cwd else "."
        val script = buildScript(context.command, cwd, stdoutFile.absolutePath, stderrFile.absolutePath, exitFile.absolutePath)
        scriptFile.outputStream().use { out ->
            out.write(script.toByteArray(StandardCharsets.UTF_8))
            out.flush()
        }
        scriptFile.setReadable(true, false)
        scriptFile.setExecutable(true, false)

        // Send the RUN_COMMAND intent to Termux
        val intent = Intent("com.termux.RUN_COMMAND").apply {
            putExtra("com.termux.RUN_COMMAND_PATH", scriptFile.absolutePath)
            putExtra("com.termux._ARGUMENTS", arrayOf("sh", scriptFile.absolutePath))
            putExtra("com.termux.WORKDIR", context.filesDir.absolutePath)
            putExtra("com.termux.SESSION_ACTION", "com.termux.SESSION_ACTION_EXEC")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        appContext.sendBroadcast(intent)

        // Poll for result files
        val deadline = System.currentTimeMillis() + context.timeoutMillis
        var timedOut = false
        while (System.currentTimeMillis() < deadline) {
            if (exitFile.exists()) {
                break
            }
            try {
                Thread.sleep(200)
            } catch (_: InterruptedException) {
                timedOut = true
                break
            }
        }

        if (!exitFile.exists()) {
            timedOut = true
        }

        val stdout = if (stdoutFile.exists()) stdoutFile.readText(StandardCharsets.UTF_8) else ""
        val stderr = if (stderrFile.exists()) stderrFile.readText(StandardCharsets.UTF_8) else ""
        val exitCode = if (exitFile.exists()) {
            exitFile.readText(StandardCharsets.UTF_8).trim().toIntOrNull() ?: -1
        } else {
            -1
        }

        // Cleanup
        listOf(scriptFile, stdoutFile, stderrFile, exitFile).forEach { it.delete() }

        return WorkspaceCommandResult(
            exitCode = if (timedOut) -1 else exitCode,
            stdout = stdout,
            stderr = stderr,
            timedOut = timedOut,
            truncated = false,
        )
    }

    private fun isTermuxAvailable(): Boolean {
        return try {
            appContext.packageManager.getPackageInfo("com.termux", 0)
            true
        } catch (e: android.content.pm.PackageManager.NameNotFoundException) {
            false
        }
    }

    private fun buildScript(
        command: String,
        cwd: String,
        stdoutPath: String,
        stderrPath: String,
        exitPath: String,
    ): String {
        return """#!/system/bin/sh
cd "$cwd" || exit 127
{ $command; } >"$stdoutPath" 2>"$stderrPath"
echo \$? >"$exitPath"
"""
    }
}
