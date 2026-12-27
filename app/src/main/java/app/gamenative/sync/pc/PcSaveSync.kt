package app.gamenative.sync.pc

import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import org.json.JSONObject

/**
 * Two-way save sync with pc-sync/pc_sync_server.py. A three-way compare against the hashes from the
 * last successful sync decides the direction of each file, so neither side's clock matters.
 * No Android imports: the whole thing runs in plain JVM tests.
 *
 * Deletions are not propagated: a file missing on one side is copied back from the other.
 */
object PcSaveSync {
    const val CONFIG_NAME = "pcsync.json"

    data class Config(val urls: List<String>, val token: String, val game: String)

    enum class Choice { PHONE, PC }

    sealed interface Result {
        data class Synced(val downloaded: Int, val uploaded: Int) : Result

        /** Both sides changed the same files. Nothing was touched; call again with a [Choice]. */
        data class Conflict(val files: List<String>, val phoneModified: Long) : Result

        data class Failed(val reason: String) : Result
    }

    fun readConfig(gameDir: File): Config? {
        val file = File(gameDir, CONFIG_NAME)
        if (!file.isFile) return null
        return runCatching {
            val json = JSONObject(file.readText().removePrefix("\uFEFF"))
            val urls = json.getJSONArray("urls")
            Config(
                urls = (0 until urls.length()).map { urls.getString(it).trimEnd('/') },
                token = json.getString("token"),
                game = json.getString("game"),
            )
        }.getOrNull()
    }

    /**
     * @param userDir the Wine prefix's drive_c/users/<user> folder
     * @param gameDir the game's install folder
     * @param stateFile where the hashes of the last sync are remembered, one per game
     * @param backupDir receives a copy of every phone file before it is overwritten
     */
    @Synchronized
    fun sync(config: Config, userDir: File, gameDir: File, stateFile: File, backupDir: File, choice: Choice? = null): Result =
        try {
            run(config, userDir, gameDir, stateFile, backupDir, choice)
        } catch (e: Exception) {
            Result.Failed(e.message ?: e.javaClass.simpleName)
        }

    private class Remote(val path: String, val sha: String)

    private fun run(
        config: Config,
        userDir: File,
        gameDir: File,
        stateFile: File,
        backupDir: File,
        choice: Choice?,
    ): Result {
        val (base, manifest) = connect(config)
        val root = resolveRoot(manifest.getString("save_path"), userDir, gameDir)
        val gameUrl = "$base/v1/games/${config.game}"

        // Keys are lowercased: the PC's file system ignores case and the phone's does not.
        val remote = manifest.getJSONArray("files").let { array ->
            (0 until array.length()).map { array.getJSONObject(it) }
                .map { Remote(it.getString("path"), it.getString("sha256")) }
                .associateBy { it.path.lowercase() }
        }
        val local = if (root.isDirectory) {
            root.walkTopDown()
                .filter { it.isFile && !it.name.endsWith(TEMP_SUFFIX) }
                .associateBy { it.relativeTo(root).invariantSeparatorsPath.lowercase() }
        } else {
            emptyMap()
        }
        val state = if (stateFile.isFile) JSONObject(stateFile.readText()) else JSONObject()

        val downloads = mutableListOf<String>()
        val uploads = mutableListOf<String>()
        val conflicts = mutableListOf<String>()
        for (key in (remote.keys + local.keys).sorted()) {
            val phoneSha = local[key]?.let { sha256(it.readBytes()) }
            val pcSha = remote[key]?.sha
            val lastSha = state.optString(key).ifEmpty { null }
            when {
                phoneSha == pcSha -> state.put(key, phoneSha)
                phoneSha == null -> downloads += key
                pcSha == null -> uploads += key
                phoneSha == lastSha -> downloads += key
                pcSha == lastSha -> uploads += key
                choice == Choice.PC -> downloads += key
                choice == Choice.PHONE -> uploads += key
                else -> conflicts += key
            }
        }
        if (conflicts.isNotEmpty()) {
            return Result.Conflict(conflicts, conflicts.maxOf { local.getValue(it).lastModified() })
        }

        // Fetch everything before touching a save, so a dropped connection leaves the old set intact.
        val fetched = downloads.associateWith { key ->
            val file = remote.getValue(key)
            val data = request(config, "$gameUrl/file?path=${encode(file.path)}")
            if (sha256(data) != file.sha) throw IOException("${file.path} changed while downloading")
            data
        }
        val stamp = System.currentTimeMillis().toString()
        for ((key, data) in fetched) {
            val existing = local[key]
            val target = existing ?: resolveIgnoringCase(root, remote.getValue(key).path)
            if (existing != null) {
                existing.copyTo(File(File(backupDir, stamp), existing.relativeTo(root).path), overwrite = true)
            }
            replace(target, data)
            state.put(key, remote.getValue(key).sha)
            save(stateFile, state)
        }
        for (key in uploads) {
            val file = local.getValue(key)
            val data = file.readBytes()
            val path = remote[key]?.path ?: file.relativeTo(root).invariantSeparatorsPath
            val sha = sha256(data)
            request(config, "$gameUrl/file?path=${encode(path)}", data, mapOf("X-Sha256" to sha, "X-Base" to (remote[key]?.sha ?: "")))
            state.put(key, sha)
            save(stateFile, state)
        }
        save(stateFile, state)
        return Result.Synced(downloads.size, uploads.size)
    }

    /** Tries each address in order (home network first, then Tailscale). */
    private fun connect(config: Config): Pair<String, JSONObject> {
        var last: IOException? = null
        for (url in config.urls) {
            try {
                return url to JSONObject(String(request(config, "$url/v1/games/${config.game}")))
            } catch (e: IOException) {
                last = e
            }
        }
        throw IOException("could not sync with the PC: ${last?.message ?: "no address configured"}")
    }

    private fun request(config: Config, url: String, body: ByteArray? = null, headers: Map<String, String> = emptyMap()): ByteArray {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 3_000
            connection.readTimeout = 30_000
            connection.setRequestProperty("Authorization", "Bearer ${config.token}")
            headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
            if (body != null) {
                connection.requestMethod = "PUT"
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(body.size)
                connection.outputStream.use { it.write(body) }
            }
            val status = connection.responseCode
            if (status == 401) throw IOException("wrong token in pcsync.json")
            if (status != 200) throw IOException("PC answered $status")
            return connection.inputStream.use { it.readBytes() }
        } finally {
            connection.disconnect()
        }
    }

    /** Turns a PC path such as %APPDATA%\Studio\Game into the same folder on the phone. */
    fun resolveRoot(savePath: String, userDir: File, gameDir: File): File {
        val parts = savePath.replace('\\', '/').split('/').filter { it.isNotEmpty() }
        val (start, prefix) = when (parts.firstOrNull()?.uppercase()) {
            "%APPDATA%" -> userDir to "AppData/Roaming/"
            "%LOCALAPPDATA%" -> userDir to "AppData/Local/"
            "%LOCALLOW%" -> userDir to "AppData/LocalLow/"
            "%DOCUMENTS%" -> userDir to "Documents/"
            "%SAVEDGAMES%" -> userDir to "Saved Games/"
            "%USERPROFILE%" -> userDir to ""
            "%GAME%" -> gameDir to ""
            else -> throw IOException("unknown save location: $savePath")
        }
        val relative = prefix + parts.drop(1).joinToString("/")
        return if (relative.isEmpty()) start else resolveIgnoringCase(start, relative.trimEnd('/'))
    }

    /** Like File(root, relative), but reuses existing entries that differ only in case, as Wine does. */
    private fun resolveIgnoringCase(root: File, relative: String): File {
        val parts = relative.split('/')
        if (relative.contains('\\') || relative.contains(':') || parts.any { it.isEmpty() || it == "." || it == ".." }) {
            throw IOException("unsafe path: $relative")
        }
        return parts.fold(root) { dir, name ->
            dir.list()?.firstOrNull { it.equals(name, ignoreCase = true) }?.let { File(dir, it) } ?: File(dir, name)
        }
    }

    private const val TEMP_SUFFIX = ".pcsync-tmp"

    private fun replace(target: File, data: ByteArray) {
        target.parentFile?.mkdirs()
        val temporary = File(target.path + TEMP_SUFFIX)
        temporary.writeBytes(data)
        if (!temporary.renameTo(target)) throw IOException("could not write ${target.name}")
    }

    private fun save(stateFile: File, state: JSONObject) {
        stateFile.parentFile?.mkdirs()
        replace(stateFile, state.toString().toByteArray())
    }

    private fun encode(value: String) = URLEncoder.encode(value, "UTF-8")

    private fun sha256(data: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
}
