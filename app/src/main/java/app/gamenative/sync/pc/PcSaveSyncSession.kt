package app.gamenative.sync.pc

import android.content.Context
import app.gamenative.utils.ContainerUtils
import app.gamenative.utils.CustomGameScanner
import com.winlator.xenvironment.ImageFs
import java.io.File
import timber.log.Timber

/** Android side of [PcSaveSync]: finds the folders for a custom game that has a pcsync.json. */
object PcSaveSyncSession {
    /** Returns null when the game has no PC sync set up. Blocking; call off the main thread. */
    fun sync(context: Context, appId: String, choice: PcSaveSync.Choice? = null): PcSaveSync.Result? {
        val gameDir = CustomGameScanner.getFolderPathFromAppId(appId)?.let(::File) ?: return null
        if (!File(gameDir, PcSaveSync.CONFIG_NAME).isFile) return null
        val config = PcSaveSync.readConfig(gameDir)
            ?: return PcSaveSync.Result.Failed("${PcSaveSync.CONFIG_NAME} is not valid")
        val container = runCatching { ContainerUtils.getContainer(context, appId) }.getOrNull()
            ?: return PcSaveSync.Result.Failed("no container yet")
        return PcSaveSync.sync(
            config = config,
            userDir = File(container.rootDir, ".wine/drive_c/users/${ImageFs.USER}"),
            gameDir = gameDir,
            stateFile = File(context.filesDir, "pcsync/$appId.json"),
            backupDir = File(context.filesDir, "pcsync/backups/$appId"),
            choice = choice,
        ).also { Timber.tag("PcSaveSync").i("$appId: $it") }
    }
}
