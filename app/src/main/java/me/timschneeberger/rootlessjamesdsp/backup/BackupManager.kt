package me.timschneeberger.rootlessjamesdsp.backup

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.hippo.unifile.UniFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import me.timschneeberger.rootlessjamesdsp.BuildConfig
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.model.room.AllowedApp
import me.timschneeberger.rootlessjamesdsp.model.room.AppBlocklistDatabase
import me.timschneeberger.rootlessjamesdsp.model.room.BlockedApp
import me.timschneeberger.rootlessjamesdsp.preference.FileLibraryPreference
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.extensions.CompatExtensions.getApplicationInfoCompat
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.broadcastPresetLoadEvent
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.sendLocalBroadcast
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import me.timschneeberger.rootlessjamesdsp.utils.storage.Tar
import okio.buffer
import okio.gzip
import okio.sink
import okio.source
import org.json.JSONArray
import org.json.JSONObject
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import timber.log.Timber
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class BackupManager(private val context: Context): KoinComponent {
    private val preferences: Preferences.App by inject()
    var job: Job? = null

    /**
     * Create backup file from database
     *
     * @param uri path of Uri
     * @param isAutoBackup backup called from scheduled backup job
     */
    fun createBackup(uri: Uri, isAutoBackup: Boolean): String {
        Timber.d("Creating backup (auto=$isAutoBackup) to $uri")

        var file: UniFile? = null
        try {
            file = (if (isAutoBackup) {
                        // Get dir of file and create
                        var dir = UniFile.fromUri(context, uri)
                        dir = dir.createDirectory("automatic")

                        // Delete older backups
                        val numberOfBackups = preferences.get<String>(R.string.key_backup_maximum).toIntOrNull() ?: 2
                        val backupRegex = Regex("""jamesdsp_backup_\d+-\d+-\d+_\d+-\d+.tar.gz""")
                        dir.listFiles { _, filename -> backupRegex.matches(filename) }
                            .orEmpty()
                            .sortedByDescending { it.name }
                            .drop(numberOfBackups - 1)
                            .forEach { it.delete() }

                        // Create new file to place backup
                        dir.createFile(getBackupFilename())
                    } else {
                        UniFile.fromUri(context, uri)
                    })
                ?: throw Exception("Couldn't create backup file")

            if (!file.isFile) {
                throw IllegalStateException("Failed to get handle on file")
            }

            val blockedAppsTempFile = File(context.cacheDir, BLOCKED_APPS_FILENAME)
            val allowedAppsTempFile = File(context.cacheDir, ALLOWED_APPS_FILENAME)
            try {
                Tar.Composer(file.openOutputStream().sink().gzip().buffer().outputStream()).use { c ->
                    c.metadata = mutableMapOf(
                        META_MIN_VERSION_CODE to BuildConfig.VERSION_CODE.toString(),
                        META_FLAVOR to BuildConfig.FLAVOR,
                        META_IS_BACKUP to true.toString(),
                        META_HAS_DEVICE_PROFILES to false.toString(),
                        META_HAS_BLOCKED_APPS to false.toString(),
                        META_HAS_ALLOWED_APPS to false.toString()
                    )

                    File(context.applicationInfo.dataDir + "/shared_prefs")
                        .listFiles()
                        ?.filter { it.name.startsWith("dsp_") }
                        ?.filter { it.extension == "xml" }
                        ?.forEach { c.add(it, "shared_prefs/${it.name}") }

                    if(preferences.get<Boolean>(R.string.key_device_profiles_enable)) {
                        c.metadata[META_HAS_DEVICE_PROFILES] = true.toString()
                        File(context.applicationInfo.dataDir + "/files/profiles").let { root ->
                            root
                                .walkTopDown()
                                .forEach { c.add(it, "profiles/${it.toRelativeString(root)}") }
                        }
                    }

                    FileLibraryPreference.types.entries.forEach { entry ->
                        File(context.getExternalFilesDir(null), "/${entry.key}")
                            .listFiles()
                            ?.filter { entry.value.any { ext -> it.absolutePath.endsWith(ext) } }
                            ?.forEach { c.add(it, "${entry.key}/${it.name}") }
                    }

                    val blockedApps = runCatching {
                        runBlocking {
                            AppBlocklistDatabase.getDatabase(context, CoroutineScope(SupervisorJob()))
                                .appBlocklistDao()
                                .getAll()
                                .first()
                        }
                    }.getOrDefault(emptyList())
                    if (blockedApps.isNotEmpty()) {
                        val jsonArray = JSONArray()
                        blockedApps.forEach { app ->
                            jsonArray.put(
                                JSONObject().apply {
                                    put("uid", app.uid)
                                    put("package_name", app.packageName ?: JSONObject.NULL)
                                    put("app_name", app.appName ?: JSONObject.NULL)
                                }
                            )
                        }
                        blockedAppsTempFile.writeText(jsonArray.toString())
                        c.metadata[META_HAS_BLOCKED_APPS] = true.toString()
                        c.add(blockedAppsTempFile, BLOCKED_APPS_FILENAME)
                    }

                    val allowedApps = runCatching {
                        runBlocking {
                            AppBlocklistDatabase.getDatabase(context, CoroutineScope(SupervisorJob()))
                                .appBlocklistDao()
                                .getAllAllowed()
                                .first()
                        }
                    }.getOrDefault(emptyList())
                    if (allowedApps.isNotEmpty()) {
                        val jsonArray = JSONArray()
                        allowedApps.forEach { app ->
                            jsonArray.put(
                                JSONObject().apply {
                                    put("uid", app.uid)
                                    put("package_name", app.packageName ?: JSONObject.NULL)
                                    put("app_name", app.appName ?: JSONObject.NULL)
                                }
                            )
                        }
                        allowedAppsTempFile.writeText(jsonArray.toString())
                        c.metadata[META_HAS_ALLOWED_APPS] = true.toString()
                        c.add(allowedAppsTempFile, ALLOWED_APPS_FILENAME)
                    }
                }
            } finally {
                blockedAppsTempFile.delete()
                allowedAppsTempFile.delete()
            }


            return file.uri.toString()
        } catch (e: Exception) {
            Timber.e(e)
            file?.delete()
            throw e
        }
    }

    fun restoreBackup(uri: Uri, dirty: Boolean) {
        Timber.d("Restoring backup from $uri")

        val staging = File(context.cacheDir, "restore_staging")
        val rollback = File(context.cacheDir, "restore_rollback")
        try {
            context.contentResolver.openInputStream(uri)!!.source().gzip().buffer().inputStream().use { stream ->
                val metadata = Tar.Reader(stream, ::isKnownFile).extract(staging)
                if(metadata == null) {
                    throw UnsupportedOperationException(context.getString(R.string.backup_restore_error_format))
                }

                if(BuildConfig.VERSION_CODE < (metadata[META_MIN_VERSION_CODE]?.toIntOrNull() ?: 0)) {
                    throw UnsupportedOperationException(context.getString(R.string.backup_restore_error_version_too_new))
                }

                // Clean restore: move existing data aside first so a failure
                // mid-restore can roll back instead of leaving the user
                // without their previous settings.
                if(!dirty) {
                    rollback.deleteRecursively()
                    moveExistingDataAside(rollback)
                }

                try {
                    var enableDeviceProfiles = false
                    staging.listFiles()?.forEach { file ->
                        if(file.isDirectory && file.name == "shared_prefs")
                            file.copyRecursively(File(context.applicationInfo.dataDir + "/shared_prefs"), true)
                        else if(file.isDirectory && file.name == "profiles") {
                            enableDeviceProfiles = true
                            file.copyRecursively(
                                File(context.applicationInfo.dataDir + "/files/profiles"),
                                true
                            )
                        }
                        else if(file.isDirectory && file.name in FileLibraryPreference.types.keys) {
                            file.copyRecursively(File(context.getExternalFilesDir(null)!!.absolutePath + "/" + file.name), true)
                        }
                        else if(file.isFile && file.name == BLOCKED_APPS_FILENAME) {
                            restoreBlockedApps(file, dirty)
                        }
                        else if(file.isFile && file.name == ALLOWED_APPS_FILENAME) {
                            restoreAllowedApps(file, dirty)
                        }
                    }

                    context.broadcastPresetLoadEvent()
                    context.sendLocalBroadcast(Intent(Constants.ACTION_BACKUP_RESTORED))

                    if(enableDeviceProfiles)
                        preferences.set(R.string.key_device_profiles_enable, true)
                } catch (e: Exception) {
                    if(!dirty) {
                        Timber.e(e, "Restore failed; rolling back to previous data")
                        restoreRollbackData(rollback)
                    }
                    throw e
                }
            }
        } finally {
            staging.deleteRecursively()
            rollback.deleteRecursively()
        }
    }

    /** Moves the data a clean restore would overwrite into [rollbackDir]. */
    private fun moveExistingDataAside(rollbackDir: File) {
        val sharedPrefs = File(context.applicationInfo.dataDir, "shared_prefs")
        sharedPrefs.listFiles { file: File ->
            file.name.startsWith("dsp_") && file.extension == "xml"
        }?.forEach { moveToRollback(it, File(rollbackDir, "shared_prefs")) }

        moveToRollback(File(context.applicationInfo.dataDir, "files/profiles"), File(rollbackDir, "profiles"))

        context.getExternalFilesDir(null)?.listFiles()?.forEach {
            moveToRollback(it, File(rollbackDir, "ext"))
        }
    }

    private fun moveToRollback(source: File, rollbackSub: File) {
        if (!source.exists()) return
        val destination = File(rollbackSub, source.name)
        if (source.renameTo(destination)) return
        try {
            // Cross-filesystem fallback (e.g. external storage on adoptable media)
            source.copyRecursively(destination, overwrite = true)
            source.deleteRecursively()
        } catch (e: Exception) {
            Timber.w(e, "Failed to move ${source.absolutePath} aside for rollback")
        }
    }

    /** Copies the pre-restore snapshot back into place after a failed restore. */
    private fun restoreRollbackData(rollbackDir: File) {
        File(rollbackDir, "shared_prefs").listFiles()?.forEach {
            it.copyRecursively(File(context.applicationInfo.dataDir, "shared_prefs/${it.name}"), overwrite = true)
        }
        File(rollbackDir, "profiles").listFiles()?.forEach {
            it.copyRecursively(File(context.applicationInfo.dataDir, "files/profiles/${it.name}"), overwrite = true)
        }
        val external = context.getExternalFilesDir(null)
        File(rollbackDir, "ext").listFiles()?.forEach {
            external?.let { dir -> it.copyRecursively(File(dir, it.name), overwrite = true) }
        }
    }

    private fun restoreBlockedApps(jsonFile: File, dirty: Boolean) {
        val jsonArray = JSONArray(jsonFile.readText())
        val restored = ArrayList<BlockedApp>(jsonArray.length())
        for (i in 0 until jsonArray.length()) {
            val obj = jsonArray.optJSONObject(i) ?: continue
            val pkg = obj.optString("package_name").takeIf { it.isNotEmpty() && !obj.isNull("package_name") }
            val appName = obj.optString("app_name").takeIf { it.isNotEmpty() && !obj.isNull("app_name") }
            val savedUid = obj.optInt("uid", -1)
            // Re-resolve current UID by package name so restored entries work across reinstalls/devices
            val resolvedUid = if (pkg != null) {
                runCatching {
                    context.packageManager.getApplicationInfoCompat(pkg, 0).uid
                }.getOrDefault(savedUid)
            } else {
                savedUid
            }
            if (resolvedUid > 0) {
                restored.add(BlockedApp(resolvedUid, pkg, appName))
            }
        }
        runBlocking {
            val dao = AppBlocklistDatabase.getDatabase(context, CoroutineScope(SupervisorJob()))
                .appBlocklistDao()
            if (!dirty) {
                dao.deleteAll()
            }
            if (restored.isNotEmpty()) {
                dao.insertAll(*restored.toTypedArray())
            }
        }
        Timber.i("Restored ${restored.size} blocked app(s) from backup")
    }

    private fun restoreAllowedApps(jsonFile: File, dirty: Boolean) {
        val jsonArray = JSONArray(jsonFile.readText())
        val restored = ArrayList<AllowedApp>(jsonArray.length())
        for (i in 0 until jsonArray.length()) {
            val obj = jsonArray.optJSONObject(i) ?: continue
            val pkg = obj.optString("package_name").takeIf { it.isNotEmpty() && !obj.isNull("package_name") }
            val appName = obj.optString("app_name").takeIf { it.isNotEmpty() && !obj.isNull("app_name") }
            val savedUid = obj.optInt("uid", -1)
            val resolvedUid = if (pkg != null) {
                runCatching {
                    context.packageManager.getApplicationInfoCompat(pkg, 0).uid
                }.getOrDefault(savedUid)
            } else {
                savedUid
            }
            if (resolvedUid > 0) {
                restored.add(AllowedApp(resolvedUid, pkg, appName))
            }
        }
        runBlocking {
            val dao = AppBlocklistDatabase.getDatabase(context, CoroutineScope(SupervisorJob()))
                .appBlocklistDao()
            if (!dirty) {
                dao.deleteAllAllowed()
            }
            if (restored.isNotEmpty()) {
                dao.insertAllAllowed(*restored.toTypedArray())
            }
        }
        Timber.i("Restored ${restored.size} allowed app(s) from backup")
    }

    companion object {
        private const val META_MIN_VERSION_CODE = "min_version_code"
        private const val META_FLAVOR = "flavor"
        private const val META_HAS_DEVICE_PROFILES = "has_device_profiles"
        private const val META_HAS_BLOCKED_APPS = "has_blocked_apps"
        private const val META_HAS_ALLOWED_APPS = "has_allowed_apps"
        const val META_IS_BACKUP = "is_backup"
        const val BLOCKED_APPS_FILENAME = "blocked_apps.json"
        const val ALLOWED_APPS_FILENAME = "allowed_apps.json"

        /**
         * Strict allowlist matching the layout [createBackup] produces:
         * `shared_prefs/dsp_*.xml` (flat), any path under `profiles/`,
         * `blocked_apps.json`, `allowed_apps.json`, and `<LibraryDir>/<file with known extension>` (flat).
         * Everything else — including `profiles/../../…`-style names — is rejected
         * here and by the canonical-path check in [Tar.Reader.extract].
         */
        internal fun isKnownFile(name: String): Boolean {
            val normalized = name.replace('\\', '/')
            if (normalized.isEmpty() || normalized.startsWith("/")) return false
            // Never allow parent-directory segments under any backup root;
            // Tar.Reader re-checks this, but the allowlist must be exact too.
            if (normalized.split('/').any { it == ".." }) return false

            if (normalized == BLOCKED_APPS_FILENAME || normalized == ALLOWED_APPS_FILENAME) {
                return true
            }

            if (normalized.startsWith("shared_prefs/")) {
                val fileName = normalized.removePrefix("shared_prefs/")
                return fileName.startsWith("dsp_") && fileName.endsWith(".xml") &&
                        !fileName.contains('/')
            }

            if (normalized == "profiles" || normalized.startsWith("profiles/")) {
                return normalized.removePrefix("profiles/").isNotEmpty()
            }

            return FileLibraryPreference.types.any { (dir, extensions) ->
                if (normalized == dir) return@any false
                if (!normalized.startsWith("$dir/")) return@any false
                val fileName = normalized.removePrefix("$dir/")
                !fileName.contains('/') && extensions.any { fileName.endsWith(it) }
            }
        }

        fun getBackupFilename(): String {
            val date = SimpleDateFormat("yyyy-MM-dd_HH-mm", Locale.getDefault()).format(Date())
            return "jamesdsp_backup_$date.tar.gz"
        }
    }
}
