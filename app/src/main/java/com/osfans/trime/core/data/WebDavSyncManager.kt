/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.core.data

import android.os.SystemClock
import android.util.Base64
import com.osfans.trime.TrimeApplication
import com.osfans.trime.data.prefs.AppPrefs
import com.osfans.trime.util.FileUtils
import com.osfans.trime.util.appContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlin.math.abs

/**
 * Shared exclusion rules for mirroring the Trime user data directory through a file-level sync
 * provider (WebDAV or a cloud desktop client). Applied to both local and remote paths so excluded
 * paths are never uploaded, downloaded, or treated as deletions.
 */
object WebDavSyncFilter {
    private val EXCLUDED_TOP_DIRS = setOf("build", "fonts")
    private val EXCLUDED_TOP_FILES = setOf(
        "installation.yaml",
        "user.yaml",
        "default.custom.yaml",
        "weasel.yaml",
        "weasel.custom.yaml",
        "trime.yaml",
        "trime.custom.yaml",
    )
    private val EXCLUDED_NAME_SUFFIXES = listOf(".gram", ".trime.yaml", ".trime.custom.yaml")

    fun isExcluded(relativePath: String): Boolean {
        val normalized = relativePath.replace('\\', '/').trim('/')
        if (normalized.isEmpty()) return false
        val parts = normalized.split('/')
        if (parts.first() in EXCLUDED_TOP_DIRS) return true
        if (parts.first() in EXCLUDED_TOP_FILES) return true
        if (parts.any { it.endsWith(".userdb") }) return true
        val name = parts.last()
        return EXCLUDED_NAME_SUFFIXES.any { name.endsWith(it) }
    }
}

/**
 * Mirrors the Trime user data tree with a WebDAV server (tested against Nutstore / 坚果云).
 *
 * The user data directory is upload/download-mirrored file by file, while Rime's own sync
 * snapshots (files under `sync/<installation_id>/`) travel as ordinary files. Actual dictionary
 * merging still happens in [UserDataManager.sync] -> native `syncUserData` on each device; this
 * manager only moves files in and out before and after that native merge.
 */
object WebDavSyncManager {
    private const val DEFAULT_ROOT = "RIME"
    private const val LEGACY_DEFAULT_ROOT = "RimeSync"
    private const val NUTSTORE_HOST = "jianguoyun.com"
    private const val SYNC_MANIFEST_NAME = ".webdav-sync-manifest.json"
    private const val SYNC_TARGET_NAME = ".webdav-sync-target.txt"
    private const val MTIME_TOLERANCE = 2000L
    private const val HASH_BUFFER_SIZE = 32 * 1024
    private const val ROOT_CACHE_TTL_MS = 2 * 60 * 1000L

    private val lock = Mutex()
    private val json by lazy { Json }

    @Volatile private var rootCacheKey: String? = null

    @Volatile private var rootCacheTime: Long = 0L

    private val dataDir: File = appContext.createDeviceProtectedStorageContext().dataDir

    private val profile get() = AppPrefs.defaultInstance().profile
    private val isDirectBootMode get() = TrimeApplication.getInstance().isDirectBootMode

    /** Last user-presentable sync error, cleared when a sync starts and succeeds. */
    @Volatile var lastError: String? = null
        private set

    fun isEnabled(): Boolean = profile.webdavEnabled.getValue()

    fun isConfigured(): Boolean {
        val p = profile
        return isEnabled() &&
            p.webdavUrl.getValue().isNotBlank() &&
            p.webdavAccount.getValue().isNotBlank() &&
            p.webdavPassword.getValue().isNotBlank()
    }

    /** Drops recorded mirror state so changing the remote target cannot turn old entries into deletions. */
    fun invalidateManifest() {
        runCatching { File(dataDir, SYNC_MANIFEST_NAME).delete() }
        runCatching { File(dataDir, SYNC_TARGET_NAME).delete() }
        rootCacheKey = null
        rootCacheTime = 0L
    }

    private fun normalizeRoot(url: String, rawRoot: String): String {
        val cleaned = rawRoot.trim().trim('/')
        if (cleaned.isEmpty()) return DEFAULT_ROOT
        if (cleaned.equals(LEGACY_DEFAULT_ROOT, ignoreCase = true) &&
            url.contains(NUTSTORE_HOST, ignoreCase = true)
        ) {
            return DEFAULT_ROOT
        }
        return cleaned
    }

    /** Migrates the old Nutstore default (`RimeSync`, also persisted by preference UI) to `RIME`. */
    fun migrateLegacyDefaults() {
        val p = profile
        val url = p.webdavUrl.getValue().trim()
        val raw = p.webdavRoot.getValue()
        val normalized = normalizeRoot(url, raw)
        if (normalized != raw.trim().trim('/')) {
            p.webdavRoot.setValue(normalized)
            invalidateManifest()
        }
    }

    private fun targetIdentity(url: String, root: String, account: String): String = listOf(url.trim().trimEnd('/'), root, account.trim())
        .joinToString("\n")

    private fun describeHttpError(e: WebDavHttpException): String = when (e.statusCode) {
        401 -> "坚果云认证失败（HTTP 401）：请确认密码填的是「第三方应用密码」，不是登录密码"
        403 -> "坚果云拒绝访问（HTTP 403）：请检查账号权限或第三方应用密码"
        404 -> "远程目录不存在（HTTP 404）：请检查 WebDAV 地址和远程根目录"
        409 -> "远程目录创建失败（HTTP 409）：请先在坚果云创建远程根目录，并检查目录名称是否正确"
        429, 503 -> "坚果云请求受限或服务暂不可用（HTTP ${e.statusCode}），请稍后重试"
        in 500..599 -> "坚果云服务器错误（HTTP ${e.statusCode}），请稍后重试"
        else -> "WebDAV 请求失败（HTTP ${e.statusCode}）：${e.method} ${e.path}"
    }

    suspend fun sync(afterMerge: Boolean = false): Boolean = lock.withLock {
        if (!isEnabled()) {
            lastError = null
            return@withLock true
        }
        if (isDirectBootMode) return@withLock true
        migrateLegacyDefaults()
        val p = profile
        val url = p.webdavUrl.getValue().trim()
        val account = p.webdavAccount.getValue().trim()
        val password = p.webdavPassword.getValue()
        val root = normalizeRoot(url, p.webdavRoot.getValue())
        if (url.isEmpty() || account.isEmpty() || password.isEmpty()) {
            lastError = "WebDAV 未配置完整：请填写地址、账号和坚果云第三方应用密码"
            Timber.w("WebDAV sync is enabled but not fully configured")
            return@withLock false
        }
        lastError = null
        try {
            val completed =
                withContext(Dispatchers.IO) {
                    val client = WebDavClient(url, root, account, password)
                    val targetKey = targetIdentity(url, root, account)
                    if (afterMerge) {
                        // Rime's native sync usually only adds/updates files under sync/<id>/.
                        // Push those local changes directly instead of scanning the whole remote tree.
                        val pushed = pushLocalChanges(client, targetKey)
                        if (pushed != null) return@withContext pushed
                    }
                    doSync(client, targetKey)
                }
            if (!completed) {
                if (lastError == null) lastError = "部分文件同步失败，详情见日志"
                return@withLock false
            }
            Timber.d("WebDAV sync done (afterMerge=%s)", afterMerge)
            true
        } catch (e: WebDavHttpException) {
            lastError = describeHttpError(e)
            Timber.w(e, "WebDAV sync failed")
            false
        } catch (e: IOException) {
            lastError = "网络或连接失败：${e.message ?: "无法连接 WebDAV 服务器"}"
            Timber.w(e, "WebDAV sync failed")
            false
        } catch (e: Exception) {
            lastError = "同步失败：${e.message ?: e.javaClass.simpleName}"
            Timber.w(e, "WebDAV sync failed")
            false
        }
    }

    private fun createManifest(files: Map<String, SyncManifest.Entry>) = SyncManifest(
        sha256(files),
        files,
    )

    private fun sha256(files: Map<String, SyncManifest.Entry>): String {
        val hashes = files.entries
            .sortedBy { it.key }
            .mapNotNull { it.value.hash?.takeIf { hash -> hash.isNotEmpty() } }
        if (hashes.isEmpty()) return ""
        return MessageDigest.getInstance("SHA-256")
            .digest(hashes.joinToString("").encodeToByteArray())
            .let { Base64.encodeToString(it, 0).trim() }
    }

    private fun hashStream(input: java.io.InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(HASH_BUFFER_SIZE)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
        return Base64.encodeToString(digest.digest(), 0).trim()
    }

    private fun localHash(file: File): String? = runCatching {
        file.inputStream().buffered(HASH_BUFFER_SIZE).use { hashStream(it) }
    }.getOrNull()

    private fun ensureRoot(client: WebDavClient, targetKey: String) {
        val now = SystemClock.elapsedRealtime()
        if (rootCacheKey == targetKey && now - rootCacheTime < ROOT_CACHE_TTL_MS) return
        client.ensureRoot()
        rootCacheKey = targetKey
        rootCacheTime = now
    }

    /**
     * Uploads files created or modified locally after Rime's native sync (typically new
     * `sync/<installation_id>/<schema>.userdb.txt` snapshots) without listing the remote tree again.
     * Returns null when the local state cannot be reconciled incrementally, so the caller falls
     * back to a full [doSync].
     */
    private fun pushLocalChanges(client: WebDavClient, targetKey: String): Boolean? {
        val manifestFile = File(dataDir, SYNC_MANIFEST_NAME)
        val targetFile = File(dataDir, SYNC_TARGET_NAME)
        if (!manifestFile.exists() || !targetFile.exists()) return null
        val previousTarget = runCatching { targetFile.readText().trim() }.getOrNull() ?: return null
        if (previousTarget != targetKey) return null
        val oldManifest = manifestFile
            .runCatching { json.decodeFromString<SyncManifest>(bufferedReader().use { it.readText() }) }
            .getOrNull() ?: return null

        val localMap = walkLocal(UserDataManager.userDataDir)
        val newMap = oldManifest.files.toMutableMap()
        var modified = false
        var hadErrors = false

        ensureRoot(client, targetKey)
        client.trustExistingDirs(newMap.filterValues { it.isDir }.keys)

        for ((path, local) in localMap) {
            val existing = newMap[path]
            if (local.isDirectory) {
                if (existing?.isDir == true) continue
                if (existing != null) return null
                try {
                    client.mkdir(path)
                    newMap[path] = SyncManifest.Entry(0L, 0L, 0L, true, null)
                    modified = true
                } catch (e: IOException) {
                    throw e
                } catch (e: SecurityException) {
                    throw e
                } catch (e: Exception) {
                    hadErrors = true
                    Timber.w(e, "WebDAV sync failed for %s", path)
                }
                continue
            }
            if (existing?.isDir == true) return null
            val localMtime = local.lastModified()
            val localSize = local.length()
            val unchanged = existing != null &&
                existing.length == localSize &&
                abs(localMtime - existing.localMtime) <= MTIME_TOLERANCE
            if (unchanged) continue
            try {
                val uploadedMtime = client.upload(path, local)
                newMap[path] = SyncManifest.Entry(
                    localMtime,
                    uploadedMtime,
                    localSize,
                    false,
                    localHash(local),
                )
                modified = true
            } catch (e: IOException) {
                throw e
            } catch (e: SecurityException) {
                throw e
            } catch (e: Exception) {
                hadErrors = true
                Timber.w(e, "WebDAV sync failed for %s", path)
            }
        }

        if (modified) {
            manifestFile.bufferedWriter().use {
                it.write(json.encodeToString(createManifest(newMap)))
            }
            targetFile.writeText(targetKey)
        }
        return !hadErrors
    }

    private fun doSync(client: WebDavClient, targetKey: String): Boolean {
        val manifestFile = File(dataDir, SYNC_MANIFEST_NAME)
        val targetFile = File(dataDir, SYNC_TARGET_NAME)
        val previousTarget = if (targetFile.exists()) {
            runCatching { targetFile.readText().trim() }.getOrNull()
        } else {
            null
        }
        // A missing target marker is the upgrade case from the first WebDAV build, where the
        // manifest already belongs to the current target. A different marker means the user
        // switched URL/account/root; start with an empty manifest so local files are uploaded
        // to the new target instead of being treated as remotely deleted.
        val sameTarget = previousTarget == null || previousTarget == targetKey
        val oldManifest = if (sameTarget) {
            manifestFile
                .runCatching { json.decodeFromString<SyncManifest>(bufferedReader().use { it.readText() }) }
                .getOrElse { SyncManifest("", emptyMap()) }
        } else {
            SyncManifest("", emptyMap())
        }

        ensureRoot(client, targetKey)
        val remoteMap = client.listRecursive(WebDavSyncFilter::isExcluded)
        client.trustExistingDirs(remoteMap.values.filter { it.isDir }.map { it.path })
        val localMap = walkLocal(UserDataManager.userDataDir)

        val allPaths = (localMap.keys + remoteMap.keys + oldManifest.files.keys)
            .filterNot { WebDavSyncFilter.isExcluded(it) }
            .sortedBy { it.count { c -> c == '/' } }

        if (allPaths.size == oldManifest.files.size) {
            val preview = buildMap {
                for (p in allPaths) {
                    val entry = oldManifest.files[p]
                    if (entry == null || !isUnchanged(p, localMap, remoteMap, entry)) {
                        return@buildMap
                    }
                    put(p, entry)
                }
            }
            if (preview.size == oldManifest.files.size &&
                createManifest(preview).sha256 == oldManifest.sha256
            ) {
                Timber.d("WebDAV: no changes detected, skipping sync")
                if (previousTarget != targetKey) runCatching { targetFile.writeText(targetKey) }
                return true
            }
        }

        val newMap = mutableMapOf<String, SyncManifest.Entry>()
        val removed = mutableSetOf<String>()
        var hadErrors = false

        for (path in allPaths) {
            if (removed.any { path == it || path.startsWith("$it/") }) continue
            try {
                syncEntry(path, localMap, remoteMap, oldManifest, newMap, removed, client)
            } catch (e: IOException) {
                throw e
            } catch (e: SecurityException) {
                throw e
            } catch (e: Exception) {
                hadErrors = true
                Timber.w(e, "WebDAV sync failed for %s", path)
                oldManifest.files[path]?.let { newMap[path] = it }
            }
        }

        manifestFile.bufferedWriter().use {
            it.write(json.encodeToString(createManifest(newMap)))
        }
        targetFile.writeText(targetKey)
        return !hadErrors
    }

    private fun syncEntry(
        path: String,
        localMap: Map<String, File>,
        remoteMap: Map<String, WebDavRemoteFile>,
        oldManifest: SyncManifest,
        newMap: MutableMap<String, SyncManifest.Entry>,
        removed: MutableSet<String>,
        client: WebDavClient,
    ) {
        var local = localMap[path]?.takeIf { it.exists() }
        val remote = remoteMap[path]
        val inManifest = oldManifest.files[path]
        var localIsDir = local?.isDirectory == true
        val remoteIsDir = remote?.isDir == true

        // Deletion handling: a manifest-tracked entry missing on one side was deleted there.
        if (inManifest != null && local == null && remote != null) {
            Timber.d("WebDAV: deleting remote %s (local deletion detected)", path)
            client.delete(remote.path, remote.isDir)
            if (remoteIsDir) removed += path
            return
        }
        if (inManifest != null && local != null && remote == null) {
            Timber.d("WebDAV: deleting local %s (remote deletion detected)", path)
            FileUtils.delete(local).getOrThrow()
            if (localIsDir) removed += path
            return
        }
        if (inManifest != null && local == null && remote == null) {
            return
        }

        // Type mismatch: prioritize the remote side, matching the SAF mirror behavior.
        if (local != null && remote != null && localIsDir != remoteIsDir) {
            Timber.d("WebDAV: type mismatch for %s, prioritizing remote", path)
            if (localIsDir) {
                FileUtils.delete(local).getOrThrow()
                removed += path
            } else {
                local.delete()
            }
            local = null
            localIsDir = false
        }

        // Directory sync.
        if (localIsDir || remoteIsDir) {
            if (remoteIsDir && !localIsDir) resolveLocal(path).mkdirs()
            if (localIsDir && !remoteIsDir) client.mkdir(path)
            newMap[path] = SyncManifest.Entry(0L, 0L, 0L, true, null)
            return
        }

        // File sync.
        val localMtime = local?.lastModified() ?: 0L
        val localSize = local?.length() ?: 0L
        val remoteMtime = remote?.lastModified ?: 0L
        val remoteSize = remote?.length ?: 0L
        var finalHash = inManifest?.hash

        when {
            local != null && remote != null -> {
                val baseLocalMtime = inManifest?.localMtime ?: 0L
                val baseRemoteMtime = inManifest?.remoteMtime ?: 0L
                var localChanged = inManifest == null ||
                    abs(localMtime - baseLocalMtime) > MTIME_TOLERANCE ||
                    localSize != inManifest.length
                var remoteChanged = inManifest == null ||
                    abs(remoteMtime - baseRemoteMtime) > MTIME_TOLERANCE ||
                    remoteSize != inManifest.length

                var localDigest: String? = null
                var remoteDigest: String? = null
                if ((localChanged || remoteChanged) && localSize == remoteSize) {
                    localDigest = localHash(local)
                    remoteDigest = client.hash(path)
                    if (localDigest != null && localDigest == remoteDigest) {
                        Timber.d("WebDAV: content match for %s, skipping transfer", path)
                        localChanged = false
                        remoteChanged = false
                    }
                    finalHash = localDigest
                }

                var finalLocalMtime = localMtime
                var finalRemoteMtime = remoteMtime
                val takeLocal = when {
                    localChanged && !remoteChanged -> true
                    remoteChanged && !localChanged -> false
                    localChanged && remoteChanged -> localMtime > remoteMtime
                    else -> null
                }
                when (takeLocal) {
                    true -> {
                        val uploadedMtime = client.upload(path, local)
                        finalHash = localDigest ?: localHash(local) ?: finalHash
                        finalLocalMtime = local.lastModified()
                        finalRemoteMtime = uploadedMtime
                    }

                    false -> {
                        client.download(remote, local)
                        finalHash = remoteDigest ?: localHash(local) ?: finalHash
                        finalLocalMtime = local.lastModified()
                        finalRemoteMtime = remote.lastModified
                    }

                    null -> {
                        if (finalHash == null) finalHash = client.hash(path)
                    }
                }
                newMap[path] = SyncManifest.Entry(
                    finalLocalMtime,
                    finalRemoteMtime,
                    local.length(),
                    false,
                    finalHash,
                )
            }

            local != null -> {
                val uploadedMtime = client.upload(path, local)
                newMap[path] = SyncManifest.Entry(
                    local.lastModified(),
                    uploadedMtime,
                    local.length(),
                    false,
                    localHash(local),
                )
            }

            remote != null -> {
                val target = resolveLocal(path)
                client.download(remote, target)
                newMap[path] = SyncManifest.Entry(
                    target.lastModified(),
                    remote.lastModified,
                    target.length(),
                    false,
                    localHash(target),
                )
            }
        }
    }

    private fun walkLocal(root: File): Map<String, File> {
        if (!root.exists()) return emptyMap()
        val result = LinkedHashMap<String, File>()
        root.walkTopDown()
            .onEnter { dir ->
                dir == root || !WebDavSyncFilter.isExcluded(dir.toRelativeString(root))
            }
            .filter { it != root }
            .filterNot { WebDavSyncFilter.isExcluded(it.toRelativeString(root)) }
            .forEach { result[it.toRelativeString(root)] = it }
        return result
    }

    private fun isUnchanged(
        path: String,
        localMap: Map<String, File>,
        remoteMap: Map<String, WebDavRemoteFile>,
        entry: SyncManifest.Entry,
    ): Boolean {
        val local = localMap[path]?.takeIf { it.exists() } ?: return false
        val remote = remoteMap[path] ?: return false
        val localIsDir = local.isDirectory
        if (localIsDir != remote.isDir || localIsDir != entry.isDir) return false
        if (localIsDir) return true
        if (local.length() != entry.length || remote.length != entry.length) return false
        if (abs(local.lastModified() - entry.localMtime) > MTIME_TOLERANCE) return false
        return abs(remote.lastModified - entry.remoteMtime) <= MTIME_TOLERANCE
    }

    private fun resolveLocal(relativePath: String): File {
        val normalized = relativePath.trim().trimStart('/').removePrefix("./")
        require(normalized.isNotEmpty() && normalized.split('/').none { it.isEmpty() || it == ".." }) {
            "Unsafe sync path: $relativePath"
        }
        val root = UserDataManager.userDataDir.canonicalFile
        val resolved = File(root, normalized).canonicalFile
        require(resolved.path.startsWith(root.path + File.separator)) {
            "Sync path escapes root: $relativePath"
        }
        return resolved
    }
}
