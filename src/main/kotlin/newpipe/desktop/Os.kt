package newpipe.desktop

import java.io.File

/** Which system ChudPlayer runs on (Windows or Linux). */
object Os {
    val isWindows: Boolean = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)
    val isLinux: Boolean = !isWindows

    /** ".exe" on Windows, nothing on Linux. */
    val exeSuffix: String = if (isWindows) ".exe" else ""

    /** Finds a program on the PATH (e.g. a system-wide ffmpeg on Linux). */
    fun which(name: String): File? =
        System.getenv("PATH").orEmpty().split(File.pathSeparator)
            .filter { it.isNotBlank() }
            .map { File(it, name + exeSuffix) }
            .firstOrNull { it.isFile && it.canExecute() }

    /** Runs a command and waits for it; true when it exited with 0. */
    fun run(vararg cmd: String, timeoutSec: Long = 300): Boolean = runCatching {
        val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        p.inputStream.readAllBytes()
        p.waitFor(timeoutSec, java.util.concurrent.TimeUnit.SECONDS) && p.exitValue() == 0
    }.getOrDefault(false)
}
