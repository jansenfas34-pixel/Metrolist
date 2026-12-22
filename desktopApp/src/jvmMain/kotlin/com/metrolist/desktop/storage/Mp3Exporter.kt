package com.metrolist.desktop.storage

import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.mutableStateMapOf
import com.metrolist.desktop.state.app.AppState
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.utils.XdgUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.awt.Desktop
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/**
 * "Baixar MP3": usa o motor de download do próprio Metrolist para buscar o áudio
 * e o FFmpeg (o mesmo motor de conversão do Open Video Downloader) para gerar um
 * MP3 com título, artista, álbum e capa, salvo em  Música\Metrolist.
 */
object Mp3Exporter {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val conversions = Semaphore(2)
    private val ffmpegLock = Mutex()

    /** Músicas sendo convertidas agora (id -> etapa), lido pelo menu. */
    val inProgress = mutableStateMapOf<String, String>()

    private val isWindows = System.getProperty("os.name").orEmpty().lowercase().contains("win")

    val outputDir: File
        get() = File(System.getProperty("user.home"), "Music${File.separator}Metrolist").also { it.mkdirs() }

    private val toolsDir: File
        get() = File(XdgUtils.getXdgDataHome(), "metrolist${File.separator}tools").also { it.mkdirs() }

    fun canExport(song: SongItem): Boolean = DownloadManager.isDownloadableSong(song) || DownloadManager.isDownloaded(song.id)

    fun export(song: SongItem) {
        if (inProgress.containsKey(song.id)) return
        inProgress[song.id] = "Baixando…"
        scope.launch {
            try {
                val source = ensureDownloaded(song)
                setStep(song.id, "Preparando conversor…")
                val ffmpeg = ffmpegLock.withLock { locateOrInstallFfmpeg() }
                setStep(song.id, "Gerando MP3…")
                val target = conversions.withPermit { convert(ffmpeg, source, song) }
                notify("MP3 salvo: ${target.name}", "Mostrar") { reveal(target) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                notify("Não deu para gerar o MP3 de \"${song.title}\": ${e.message ?: e.javaClass.simpleName}")
            } finally {
                withContext(Dispatchers.Main) { inProgress.remove(song.id) }
            }
        }
    }

    fun exportAll(songs: List<SongItem>) = songs.filter(::canExport).forEach(::export)

    private suspend fun setStep(id: String, step: String) = withContext(Dispatchers.Main) { inProgress[id] = step }

    // 1) Usa o download do próprio Metrolist (mesmo motor da reprodução).
    private suspend fun ensureDownloaded(song: SongItem): File {
        DownloadManager.getLocalAudioPath(song.id)?.let { return File(it) }
        if (!DownloadManager.isDownloadableSong(song)) throw IOException("esta faixa não pode ser baixada")
        var started = false
        DownloadManager.download(song)
        withTimeout(TimeUnit.MINUTES.toMillis(20)) {
            DownloadManager.downloadStates.first { states ->
                when (states[song.id]) {
                    DownloadState.QUEUED, DownloadState.DOWNLOADING -> { started = true; false }
                    DownloadState.DOWNLOADED -> true
                    DownloadState.FAILED -> started
                    else -> false
                }
            }
        }
        return DownloadManager.getLocalAudioPath(song.id)?.let(::File)
            ?: throw IOException("o download falhou, tente de novo")
    }

    // 2) Acha o FFmpeg; no Windows baixa uma vez se não existir.
    private fun locateOrInstallFfmpeg(): File {
        val exe = if (isWindows) "ffmpeg.exe" else "ffmpeg"
        val candidates =
            listOfNotNull(
                System.getenv("METROLIST_FFMPEG")?.let(::File),
                System.getProperty("compose.application.resources.dir")?.let { File(it, exe) },
                File(toolsDir, exe),
            ) + System.getenv("PATH").orEmpty().split(File.pathSeparator).filter { it.isNotBlank() }.map { File(it, exe) }
        candidates.firstOrNull { it.isFile && it.canExecute() && hasMp3Encoder(it) }?.let { return it }
        if (!isWindows) throw IOException("instale o FFmpeg (ex.: sudo apt install ffmpeg)")
        return installFfmpegWindows(File(toolsDir, exe))
    }

    private fun hasMp3Encoder(ffmpeg: File): Boolean =
        runCatching {
            val p = ProcessBuilder(ffmpeg.absolutePath, "-hide_banner", "-encoders").redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor(20, TimeUnit.SECONDS) && out.contains("libmp3lame")
        }.getOrDefault(false)

    private fun installFfmpegWindows(target: File): File {
        val arm = System.getProperty("os.arch").orEmpty().contains("aarch64")
        val urls =
            if (arm) {
                listOf("https://github.com/BtbN/FFmpeg-Builds/releases/download/latest/ffmpeg-master-latest-winarm64-gpl.zip")
            } else {
                listOf(
                    "https://www.gyan.dev/ffmpeg/builds/ffmpeg-release-essentials.zip",
                    "https://github.com/BtbN/FFmpeg-Builds/releases/download/latest/ffmpeg-master-latest-win64-gpl.zip",
                )
            }
        notifyAsync("Baixando o conversor FFmpeg (só na primeira vez, cerca de 120 MB)…")
        var lastError: Exception? = null
        for (url in urls) {
            try {
                downloadFfmpegExe(url, target)
                if (hasMp3Encoder(target)) return target
                target.delete()
                lastError = IOException("o FFmpeg baixado não tem o codificador MP3")
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw IOException("não consegui baixar o FFmpeg (${lastError?.message})")
    }

    private fun downloadFfmpegExe(url: String, target: File) {
        val temp = File(target.parentFile, "ffmpeg.download.tmp")
        val conn = URI(url).toURL().openConnection() as HttpURLConnection
        conn.instanceFollowRedirects = true
        conn.connectTimeout = 30_000
        conn.readTimeout = 120_000
        conn.setRequestProperty("User-Agent", "Metrolist-MP3")
        try {
            if (conn.responseCode !in 200..299) throw IOException("o servidor respondeu ${conn.responseCode}")
            var found = false
            ZipInputStream(conn.inputStream.buffered()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (!entry.isDirectory && entry.name.replace('\\', '/').endsWith("/bin/ffmpeg.exe")) {
                        Files.copy(zip, temp.toPath(), StandardCopyOption.REPLACE_EXISTING)
                        found = true
                        break
                    }
                }
            }
            if (!found) throw IOException("ffmpeg.exe não veio no pacote")
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            conn.disconnect()
            temp.delete()
        }
    }

    // 3) Converte para MP3 com tags ID3 e capa.
    private fun convert(ffmpeg: File, source: File, song: SongItem): File {
        val meta = DownloadManager.downloadedFiles.value.find { it.songId == song.id }
        val cover = meta?.thumbnailFilePath?.let(DownloadManager::safePersistedFile)?.takeIf { it.isFile }
        val artist = song.artists.joinToString(", ") { it.name }.ifBlank { meta?.artist.orEmpty() }
        val title = song.title.ifBlank { meta?.title ?: song.id }
        val album = song.album?.name ?: meta?.album
        val year = song.year ?: meta?.year
        val target = uniqueFile(outputDir, safeName(if (artist.isBlank()) title else "$artist - $title"))
        val temp = File(target.parentFile, ".${System.nanoTime()}.tmp.mp3")

        fun command(withCover: Boolean) =
            buildList {
                addAll(listOf(ffmpeg.absolutePath, "-hide_banner", "-nostdin", "-y", "-i", source.absolutePath))
                if (withCover && cover != null) addAll(listOf("-i", cover.absolutePath))
                addAll(listOf("-map", "0:a:0"))
                if (withCover && cover != null) {
                    addAll(listOf("-map", "1:v:0", "-c:v", "mjpeg", "-disposition:v:0", "attached_pic"))
                    addAll(listOf("-metadata:s:v", "title=Album cover", "-metadata:s:v", "comment=Cover (front)"))
                }
                addAll(listOf("-c:a", "libmp3lame", "-q:a", "0", "-id3v2_version", "3", "-map_metadata", "-1"))
                addAll(listOf("-metadata", "title=$title"))
                if (artist.isNotBlank()) addAll(listOf("-metadata", "artist=$artist"))
                album?.takeIf { it.isNotBlank() }?.let { addAll(listOf("-metadata", "album=$it")) }
                year?.let { addAll(listOf("-metadata", "date=$it")) }
                song.trackNumber?.let { addAll(listOf("-metadata", "track=$it")) }
                addAll(listOf("-f", "mp3", temp.absolutePath))
            }

        fun run(cmd: List<String>): Pair<Int, String> {
            val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
            val log = p.inputStream.bufferedReader().readText()
            if (!p.waitFor(10, TimeUnit.MINUTES)) {
                p.destroyForcibly()
                return -1 to "tempo esgotado"
            }
            return p.exitValue() to log
        }

        try {
            var (code, log) = run(command(withCover = true))
            if (code != 0 && cover != null) {
                val retry = run(command(withCover = false))
                code = retry.first
                log = retry.second
            }
            if (code != 0 || !temp.isFile || temp.length() < 1024) {
                throw IOException("FFmpeg falhou: " + log.lines().lastOrNull { it.isNotBlank() }.orEmpty())
            }
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            return target
        } finally {
            temp.delete()
        }
    }

    internal fun safeName(raw: String): String {
        val cleaned =
            raw.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_")
                .replace(Regex("\\s+"), " ")
                .trim()
                .trimEnd('.', ' ')
                .take(150)
        val reserved = Regex("^(CON|PRN|AUX|NUL|COM\\d|LPT\\d)$", RegexOption.IGNORE_CASE)
        return cleaned.ifBlank { "musica" }.let { if (reserved.matches(it)) "_$it" else it }
    }

    private fun uniqueFile(dir: File, base: String): File {
        var file = File(dir, "$base.mp3")
        var n = 2
        while (file.exists()) file = File(dir, "$base ($n).mp3").also { n++ }
        return file
    }

    private fun reveal(file: File) {
        runCatching {
            if (isWindows) {
                ProcessBuilder("explorer.exe", "/select,${file.absolutePath}").start()
            } else {
                Desktop.getDesktop().open(file.parentFile)
            }
        }
    }

    private fun notifyAsync(message: String) {
        AppState.scope.launch { AppState.snackbarHostState.showSnackbar(message, duration = SnackbarDuration.Short) }
    }

    private fun notify(message: String, actionLabel: String? = null, onAction: (() -> Unit)? = null) {
        AppState.scope.launch {
            val result =
                AppState.snackbarHostState.showSnackbar(
                    message = message,
                    actionLabel = actionLabel,
                    withDismissAction = true,
                    duration = SnackbarDuration.Long,
                )
            if (result == SnackbarResult.ActionPerformed) onAction?.invoke()
        }
    }
}
