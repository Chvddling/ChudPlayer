package newpipe.desktop.download

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import newpipe.desktop.data.AppDirs
import newpipe.desktop.net.Http
import newpipe.desktop.data.Service
import newpipe.desktop.data.SettingsStore
import newpipe.desktop.data.SubsonicClient
import newpipe.desktop.data.VideoItem
import newpipe.desktop.update.AppInfo
import newpipe.desktop.update.YtDlp
import okhttp3.Request
import java.io.File
import java.util.zip.ZipInputStream

/**
 * Saves songs into "<music folder>\Downloads", best quality, with tags and cover.
 *
 * - YouTube / SoundCloud: yt-dlp takes the best audio stream as it is (no re-encoding:
 *   Opus or AAC on YouTube, MP3/AAC/Opus on SoundCloud) and FFmpeg puts it in a proper
 *   file with title, artist, date and the thumbnail as cover.
 * - Squidify: the server's original file (often FLAC), already tagged by the server.
 *
 * One song at a time; the rest wait in line.
 */
class Downloader(
    private val settings: SettingsStore,
    private val squid: () -> SubsonicClient,
) {
    enum class State { WAITING, RUNNING, DONE, FAILED }

    class Job(val item: VideoItem) {
        var state by mutableStateOf(State.WAITING)
        var progress by mutableStateOf(0f)
        var message by mutableStateOf("")
        var file: File? = null
    }

    val jobs = mutableStateListOf<Job>()

    /** One line for the status bar, e.g. "Downloading “Stronger” 42% (2 waiting)". Empty when idle. */
    var status by mutableStateOf(""); private set

    /** Called on the UI thread whenever a song lands in the Downloads folder. */
    var onSaved: (File) -> Unit = {}

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val queue = Channel<Job>(Channel.UNLIMITED)

    init {
        scope.launch { for (job in queue) run(job) }
    }

    fun canDownload(item: VideoItem) = item.serviceId != Service.LOCAL.id && !item.isLive

    /** The folder songs go to, or null when no music folder is set yet. */
    fun folder(): File? {
        val music = settings.value.musicFolder.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isDirectory } ?: return null
        return File(music, "Downloads")
    }

    /** Queues [item]. Returns false (and queues nothing) when no music folder is set. */
    fun download(item: VideoItem): Boolean {
        if (folder() == null) return false
        if (jobs.any { it.item.url == item.url && (it.state == State.WAITING || it.state == State.RUNNING) }) return true
        val job = Job(item)
        jobs += job
        queue.trySend(job)
        updateStatus()
        return true
    }

    private fun updateStatus() {
        val running = jobs.firstOrNull { it.state == State.RUNNING }
        val waiting = jobs.count { it.state == State.WAITING }
        val last = jobs.lastOrNull { it.state == State.DONE || it.state == State.FAILED }
        status = when {
            running != null -> buildString {
                append("Downloading “${running.item.title}”")
                if (running.message.isNotEmpty()) append(" – ${running.message}")
                else if (running.progress > 0f) append(" ${(running.progress * 100).toInt()}%")
                if (waiting > 0) append(" ($waiting waiting)")
            }
            last?.state == State.DONE -> "Saved to Downloads: ${last.file?.name ?: last.item.title}"
            last?.state == State.FAILED -> "Download failed: ${last.item.title} – ${last.message}"
            else -> ""
        }
    }

    private suspend fun run(job: Job) {
        val dir = folder()
        if (dir == null) {
            job.state = State.FAILED; job.message = "no music folder set"; updateStatus(); return
        }
        job.state = State.RUNNING
        updateStatus()
        try {
            val file = withContext(Dispatchers.IO) {
                dir.mkdirs()
                if (job.item.serviceId == Service.SQUIDIFY.id) squidify(job, dir) else withYtDlp(job, dir)
            }
            job.file = file
            job.state = State.DONE
            job.progress = 1f
            onSaved(file)
        } catch (e: Exception) {
            e.printStackTrace()
            job.state = State.FAILED
            job.message = e.message ?: e::class.simpleName ?: "error"
        }
        updateStatus()
    }

    private fun setMessage(job: Job, msg: String) = scope.launch { job.message = msg; updateStatus() }
    private fun setProgress(job: Job, p: Float) = scope.launch { job.message = ""; job.progress = p; updateStatus() }

    // ------------------------------------------------------------------ Squidify

    private fun squidify(job: Job, dir: File): File {
        val id = SubsonicClient.parse(job.item.url)?.second ?: throw IllegalStateException("not a Squidify song")
        val req = Request.Builder().url(squid().url("download", mapOf("id" to id))).header("User-Agent", "ChudPlayer").build()
        Http.client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Squidify answered ${resp.code}")
            val body = resp.body ?: throw IllegalStateException("empty answer")
            val type = body.contentType()?.toString().orEmpty()
            if (type.contains("json") || type.contains("xml")) throw IllegalStateException("the server doesn't allow downloads")
            val fromHeader = resp.header("Content-Disposition")
                ?.let { Regex("filename\\*?=(?:UTF-8'')?\"?([^\";]+)\"?").find(it)?.groupValues?.get(1) }
                ?.let { runCatching { java.net.URLDecoder.decode(it, Charsets.UTF_8) }.getOrDefault(it) }
            val ext = fromHeader?.substringAfterLast('.', "")?.takeIf { it.length in 2..5 } ?: when {
                "flac" in type -> "flac"
                "mpeg" in type || "mp3" in type -> "mp3"
                "mp4" in type || "m4a" in type || "aac" in type -> "m4a"
                "opus" in type -> "opus"
                "ogg" in type -> "ogg"
                "wav" in type -> "wav"
                else -> "mp3"
            }
            val name = listOf(job.item.uploader, job.item.title).filter { it.isNotBlank() }.joinToString(" - ")
            val target = uniqueFile(dir, safeName(name.ifBlank { "Squidify $id" }), ext)
            val part = File(dir, target.name + ".part")
            val total = body.contentLength()
            body.byteStream().use { input ->
                part.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    var lastShown = 0f
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (total > 0) {
                            val p = done.toFloat() / total
                            if (p - lastShown > 0.01f) { lastShown = p; setProgress(job, p) }
                        }
                    }
                }
            }
            if (!part.renameTo(target)) throw IllegalStateException("could not save the file")
            return target
        }
    }

    // ------------------------------------------------------------------ YouTube / SoundCloud

    private suspend fun withYtDlp(job: Job, dir: File): File {
        if (!YtDlp.exe.isFile) {
            setMessage(job, "getting yt-dlp…")
            YtDlp.ensure()
        }
        if (!YtDlp.exe.isFile) throw IllegalStateException("yt-dlp could not be downloaded")
        if (!FFmpeg.ready()) {
            setMessage(job, "getting FFmpeg (one time, ~100 MB)…")
            FFmpeg.install()
        }
        setMessage(job, "starting…")
        val args = listOf(
            YtDlp.exe.absolutePath,
            "--no-playlist", "--no-colors", "--newline", "--windows-filenames", "--no-mtime",
            "--ffmpeg-location", FFmpeg.dir.absolutePath,
            "-f", "bestaudio/best",
            // keep the original audio (no re-encoding), just put it in a proper audio file
            "-x", "--audio-quality", "0",
            "--embed-metadata", "--embed-thumbnail", "--convert-thumbnails", "jpg",
            "--progress-template", "download:CHUDPCT %(progress._percent_str)s",
            "--print", "after_move:CHUDFILE %(filepath)s",
            "-o", File(dir, "%(artist,uploader,channel)s - %(title)s.%(ext)s").absolutePath,
            job.item.url,
        )
        val p = ProcessBuilder(args).redirectErrorStream(true).start()
        val tail = ArrayDeque<String>()
        var saved: File? = null
        val pct = Regex("""(\d+(?:\.\d+)?)%""")
        p.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
            lines.forEach { line ->
                when {
                    line.startsWith("CHUDPCT") -> pct.find(line)?.groupValues?.get(1)?.toFloatOrNull()?.let { setProgress(job, it / 100f) }
                    line.startsWith("CHUDFILE ") -> saved = File(line.removePrefix("CHUDFILE ").trim())
                    line.startsWith("[ExtractAudio]") -> setMessage(job, "saving audio…")
                    line.startsWith("[EmbedThumbnail]") -> setMessage(job, "adding cover…")
                    line.startsWith("[Metadata]") -> setMessage(job, "adding tags…")
                }
                tail.addLast(line)
                if (tail.size > 8) tail.removeFirst()
            }
        }
        val code = p.waitFor()
        val file = saved
        if (code != 0 || file == null || !file.isFile) {
            val err = tail.lastOrNull { it.contains("ERROR", ignoreCase = true) } ?: tail.lastOrNull() ?: "yt-dlp exit $code"
            throw IllegalStateException(err.removePrefix("ERROR: ").take(200))
        }
        return file
    }

    companion object {
        fun safeName(s: String): String =
            s.replace(Regex("""[\\/:*?"<>|\u0000-\u001F]"""), "_").trim().trimEnd('.').take(150).ifBlank { "song" }

        fun uniqueFile(dir: File, base: String, ext: String): File {
            var f = File(dir, "$base.$ext")
            var i = 2
            while (f.exists()) { f = File(dir, "$base ($i).$ext"); i++ }
            return f
        }
    }
}

/**
 * FFmpeg, fetched on first use (yt-dlp's own builds) and kept next to yt-dlp.
 * On Linux an ffmpeg already installed on the system is used when there is one.
 */
object FFmpeg {
    private val win = newpipe.desktop.Os.isWindows
    private val URL = "https://github.com/yt-dlp/FFmpeg-Builds/releases/download/latest/" +
        if (win) "ffmpeg-master-latest-win64-gpl.zip" else "ffmpeg-master-latest-linux64-gpl.tar.xz"
    private val ownDir: File = File(AppDirs.dir, "bin")
    private val sfx = newpipe.desktop.Os.exeSuffix
    private fun ownReady() = File(ownDir, "ffmpeg$sfx").isFile && File(ownDir, "ffprobe$sfx").isFile
    private fun systemDir(): File? = if (win) null else newpipe.desktop.Os.which("ffmpeg")
        ?.takeIf { newpipe.desktop.Os.which("ffprobe") != null }?.parentFile

    /** The folder holding ffmpeg and ffprobe (for yt-dlp's --ffmpeg-location). */
    val dir: File get() = if (ownReady()) ownDir else systemDir() ?: ownDir

    fun ready() = ownReady() || systemDir() != null

    fun install() {
        ownDir.mkdirs()
        val archive = File(ownDir, if (win) "ffmpeg.zip.part" else "ffmpeg.tar.xz.part")
        val req = Request.Builder().url(URL).header("User-Agent", "ChudPlayer/${AppInfo.version}").build()
        Http.client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("FFmpeg download failed (${resp.code})")
            resp.body?.byteStream()?.use { input -> archive.outputStream().use { input.copyTo(it) } }
                ?: throw IllegalStateException("empty FFmpeg download")
        }
        try {
            if (win) unzip(archive) else untar(archive)
        } finally {
            archive.delete()
        }
        if (!ownReady()) throw IllegalStateException("FFmpeg could not be installed")
    }

    private fun unzip(zip: File) {
        ZipInputStream(zip.inputStream().buffered()).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                val name = e.name.substringAfterLast('/')
                if (!e.isDirectory && (name == "ffmpeg.exe" || name == "ffprobe.exe")) {
                    val tmp = File(ownDir, "$name.part")
                    tmp.outputStream().use { z.copyTo(it) }
                    val target = File(ownDir, name)
                    if (target.exists()) target.delete()
                    tmp.renameTo(target)
                }
            }
        }
    }

    /** Linux: unpack with the system's tar (xz support is standard). */
    private fun untar(tarXz: File) {
        val tmp = File(ownDir, "ffmpeg-unpack").apply { deleteRecursively(); mkdirs() }
        try {
            if (!newpipe.desktop.Os.run("tar", "-xJf", tarXz.absolutePath, "-C", tmp.absolutePath)) {
                throw IllegalStateException("could not unpack FFmpeg (is xz installed?)")
            }
            for (name in listOf("ffmpeg", "ffprobe")) {
                val found = tmp.walkTopDown().firstOrNull { it.isFile && it.name == name && it.parentFile.name == "bin" }
                    ?: throw IllegalStateException("$name missing in the FFmpeg download")
                val target = File(ownDir, name)
                if (target.exists()) target.delete()
                found.copyTo(target)
                target.setExecutable(true)
            }
        } finally {
            tmp.deleteRecursively()
        }
    }
}
