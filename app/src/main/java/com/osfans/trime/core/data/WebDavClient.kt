/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.core.data

import android.util.Base64
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.w3c.dom.Element
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory

data class WebDavRemoteFile(
    val path: String,
    val isDir: Boolean,
    val length: Long,
    val lastModified: Long,
)

class WebDavHttpException(
    val method: String,
    val path: String,
    val statusCode: Int,
) : IOException("$method '$path' failed: HTTP $statusCode")

/**
 * Minimal WebDAV client for syncing Rime user data with a Nutstore (坚果云) WebDAV folder.
 *
 * Uses OkHttp because [java.net.HttpURLConnection] rejects WebDAV methods such as PROPFIND and
 * MKCOL. Only plain Basic Auth over HTTPS is supported intentionally, since Nutstore requires an
 * app-specific password and there is no reason to fall back to cleartext HTTP.
 */
class WebDavClient(
    baseUrl: String,
    rootPath: String,
    private val account: String,
    password: String,
) {
    private val base: HttpUrl = baseUrl.trim().trimEnd('/').toHttpUrl()
    private val rootSegments: List<String> = rootPath.trim('/').split('/').filter { it.isNotEmpty() }
    private val basePrefix: String = buildString {
        append('/')
        append((base.pathSegments.filter { it.isNotEmpty() } + rootSegments).joinToString("/"))
    }.let { if (it.length > 1) it.trimEnd('/') else it }

    private val basePrefixWithSlash: String = if (basePrefix == "/") "/" else "$basePrefix/"

    private val auth: String = Credentials.basic(account, password, Charsets.UTF_8)

    private val createdDirs = mutableSetOf<String>()
    private val createdRootDirs = mutableSetOf<String>()

    private fun executeWithRetry(request: Request): Response {
        var attempt = 0
        while (true) {
            val response = sharedClient.newCall(request).execute()
            val statusCode = response.code
            if (statusCode !in RETRYABLE_STATUS_CODES || attempt >= MAX_RETRIES) {
                return response
            }
            val waitMs = retryDelayMillis(response.header("Retry-After"), attempt)
            response.close()
            Timber.w(
                "WebDAV %s %s returned HTTP %d, retrying in %d ms (attempt %d/%d)",
                request.method,
                request.url.encodedPath,
                statusCode,
                waitMs,
                attempt + 1,
                MAX_RETRIES,
            )
            if (waitMs > 0) Thread.sleep(waitMs)
            attempt++
        }
    }

    private fun retryDelayMillis(retryAfter: String?, attempt: Int): Long {
        val header = retryAfter?.trim().orEmpty()
        if (header.isNotEmpty()) {
            val seconds = header.toLongOrNull()
            if (seconds != null) return (seconds * 1000L).coerceIn(0L, MAX_RETRY_AFTER_MS)
            val date = parseDate(header)
            if (date > 0L) return (date - System.currentTimeMillis()).coerceIn(0L, MAX_RETRY_AFTER_MS)
        }
        return BASE_RETRY_DELAY_MS shl attempt
    }

    private fun urlOf(relativePath: String, isDir: Boolean = false, fromBase: Boolean = false): HttpUrl {
        val builder = base.newBuilder()
        if (!fromBase) rootSegments.forEach { builder.addPathSegment(it) }
        relativePath.trim('/').split('/').filter { it.isNotEmpty() }.forEach { builder.addPathSegment(it) }
        if (isDir) builder.addPathSegment("")
        return builder.build()
    }

    private fun requestBuilder(relativePath: String, isDir: Boolean = false, fromBase: Boolean = false): Request.Builder = Request.Builder().url(urlOf(relativePath, isDir, fromBase)).header("Authorization", auth)

    private fun relativeFromHref(href: String): String? {
        val rawPath = if (href.startsWith("http://", true) || href.startsWith("https://", true)) {
            runCatching { URI(href).rawPath }.getOrNull() ?: return null
        } else {
            href
        }
        val decoded = runCatching {
            URLDecoder.decode(rawPath.replace("+", "%2B"), "UTF-8")
        }.getOrNull() ?: return null
        val normalized = if (decoded.startsWith("/")) decoded else "/$decoded"
        if (normalized != basePrefix && !normalized.startsWith(basePrefixWithSlash)) return null
        if (normalized == basePrefix) return ""
        return normalized.substring(basePrefixWithSlash.length).trim('/')
    }

    private fun parseDate(raw: String?): Long {
        if (raw.isNullOrBlank()) return 0L
        val patterns = arrayOf(
            "EEE, dd MMM yyyy HH:mm:ss zzz",
            "EEEE, dd-MMM-yy HH:mm:ss zzz",
            "EEE MMM d HH:mm:ss yyyy",
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
        )
        for (pattern in patterns) {
            val parsed = runCatching {
                SimpleDateFormat(pattern, Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("GMT")
                    isLenient = true
                }.parse(raw)
            }.getOrNull()
            if (parsed != null) return parsed.time
        }
        return 0L
    }

    private fun parseMultiStatus(xml: InputStream): List<WebDavRemoteFile> {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        }
        val doc = factory.newDocumentBuilder().parse(xml)
        val responses = doc.getElementsByTagNameNS("*", "response")
        val result = mutableListOf<WebDavRemoteFile>()
        for (i in 0 until responses.length) {
            val response = responses.item(i) as? Element ?: continue
            val href = response.getElementsByTagNameNS("*", "href").item(0)?.textContent?.trim() ?: continue
            val path = relativeFromHref(href) ?: continue
            val isDir = response.getElementsByTagNameNS("*", "collection").length > 0
            val length = response.getElementsByTagNameNS("*", "getcontentlength").item(0)
                ?.textContent?.trim()?.toLongOrNull() ?: 0L
            val modified = response.getElementsByTagNameNS("*", "getlastmodified").item(0)
                ?.textContent?.trim()
            result += WebDavRemoteFile(
                path = path,
                isDir = isDir,
                length = length,
                lastModified = parseDate(modified),
            )
        }
        return result
    }

    private fun propfind(
        relativePath: String,
        isDir: Boolean,
        depth: String = "1",
        fromBase: Boolean = false,
    ): List<WebDavRemoteFile> {
        val body = PROPFIND_BODY.toRequestBody(XML_MEDIA_TYPE)
        val request = requestBuilder(relativePath, isDir, fromBase)
            .header("Depth", depth)
            .method("PROPFIND", body)
            .build()
        executeWithRetry(request).use { response ->
            if (!response.isSuccessful) {
                throw WebDavHttpException("PROPFIND", relativePath, response.code)
            }
            val stream = response.body?.byteStream() ?: return emptyList()
            return stream.use { parseMultiStatus(it) }
        }
    }

    /** Fetches metadata for a single remote resource (Depth: 0), or null when unavailable. */
    private fun stat(relativePath: String): WebDavRemoteFile? {
        val target = relativePath.trim('/')
        val entries = propfind(target, isDir = false, depth = "0")
        return entries.firstOrNull { it.path == target } ?: entries.firstOrNull()
    }

    private fun directoryExists(relativePath: String, fromBase: Boolean = false): Boolean = runCatching {
        propfind(relativePath, isDir = true, depth = "0", fromBase = fromBase).any { it.isDir }
    }.getOrDefault(false)

    private fun mkcol(relativePath: String, fromBase: Boolean = false) {
        if (relativePath.isEmpty()) return
        val request = requestBuilder(relativePath, isDir = true, fromBase = fromBase)
            .method("MKCOL", EMPTY_BODY)
            .build()
        executeWithRetry(request).use { response ->
            when (response.code) {
                200, 201, 204, 405 -> Unit

                // Some WebDAV servers (including Nutstore) return 409 when the collection
                // already exists. Treat it as success only if a follow-up PROPFIND confirms it.
                409 -> if (!directoryExists(relativePath, fromBase)) {
                    throw WebDavHttpException("MKCOL", relativePath, 409)
                }

                else -> throw WebDavHttpException("MKCOL", relativePath, response.code)
            }
        }
    }

    /** Ensures the configured root folder chain exists on the server. */
    fun ensureRoot() {
        var current = ""
        for (segment in rootSegments) {
            current = if (current.isEmpty()) segment else "$current/$segment"
            if (!createdRootDirs.add(current)) continue
            if (directoryExists(current, fromBase = true)) continue
            mkcol(current, fromBase = true)
        }
    }

    private fun ensureParentDirs(relativePath: String) {
        val parent = relativePath.substringBeforeLast('/', "")
        if (parent.isEmpty()) return
        val segments = parent.split('/').filter { it.isNotEmpty() }
        var current = ""
        for (segment in segments) {
            current = if (current.isEmpty()) segment else "$current/$segment"
            if (createdDirs.add(current)) {
                mkcol(current)
            }
        }
    }

    /** Marks directories already known to exist remotely so later uploads skip redundant MKCOLs. */
    fun trustExistingDirs(paths: Collection<String>) {
        for (path in paths) {
            val normalized = path.trim('/')
            if (normalized.isEmpty()) continue
            var current = ""
            for (segment in normalized.split('/').filter { it.isNotEmpty() }) {
                current = if (current.isEmpty()) segment else "$current/$segment"
                createdDirs += current
            }
        }
    }

    /**
     * Recursively lists every file and directory under the configured root folder.
     * Excluded entries are pruned before they are queued, so large remote directories such as
     * `build/` or `*.userdb/` are never traversed.
     */
    fun listRecursive(exclude: (String) -> Boolean = { false }): Map<String, WebDavRemoteFile> {
        val result = LinkedHashMap<String, WebDavRemoteFile>()
        val queue = ArrayDeque<String>()
        val visited = mutableSetOf<String>()
        queue.add("")
        while (queue.isNotEmpty()) {
            val dir = queue.removeFirst()
            if (!visited.add(dir)) continue
            for (entry in propfind(dir, isDir = true)) {
                if (entry.path.isEmpty() || entry.path == dir) continue
                if (result.containsKey(entry.path)) continue
                if (exclude(entry.path)) continue
                result[entry.path] = entry
                if (entry.isDir) queue.add(entry.path)
            }
        }
        return result
    }

    fun download(remote: WebDavRemoteFile, target: File) {
        val request = requestBuilder(remote.path).get().build()
        executeWithRetry(request).use { response ->
            if (!response.isSuccessful) {
                throw WebDavHttpException("GET", remote.path, response.code)
            }
            val body = response.body?.byteStream() ?: throw IOException("Empty response for '${remote.path}'")
            target.parentFile?.mkdirs()
            val temp = File(target.parentFile, target.name + ".webdav.tmp")
            body.use { input ->
                temp.outputStream().use { output -> input.copyTo(output) }
            }
            if (target.exists() && !target.delete()) {
                temp.delete()
                throw IOException("Failed to replace ${target.name}")
            }
            if (!temp.renameTo(target)) {
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }
        }
        if (remote.lastModified > 0) {
            target.setLastModified(remote.lastModified)
        }
    }

    /** Uploads [source] to [relativePath] and returns the server-side modification time if known. */
    fun upload(relativePath: String, source: File): Long {
        ensureParentDirs(relativePath)
        val body = source.asRequestBody(BINARY_MEDIA_TYPE)
        val request = requestBuilder(relativePath).put(body).build()
        val headerMtime =
            executeWithRetry(request).use { response ->
                if (!response.isSuccessful) {
                    throw WebDavHttpException("PUT", relativePath, response.code)
                }
                parseDate(response.header("Last-Modified")).takeIf { it > 0 }
            }
        if (headerMtime != null) return headerMtime
        // Nutstore often omits Last-Modified on PUT; query the real server mtime so the next
        // sync's fast path does not consider the uploaded file changed and re-download it.
        return runCatching { stat(relativePath)?.lastModified?.takeIf { it > 0 } }
            .onFailure { Timber.w(it, "PROPFIND after PUT failed for %s", relativePath) }
            .getOrNull()
            ?: System.currentTimeMillis()
    }

    fun mkdir(relativePath: String) {
        val segments = relativePath.trim('/').split('/').filter { it.isNotEmpty() }
        var current = ""
        for (segment in segments) {
            current = if (current.isEmpty()) segment else "$current/$segment"
            if (createdDirs.add(current)) {
                mkcol(current)
            }
        }
    }

    fun delete(relativePath: String, isDir: Boolean) {
        val request = requestBuilder(relativePath, isDir).delete().build()
        executeWithRetry(request).use { response ->
            when (response.code) {
                200, 204, 404 -> Unit
                else -> throw WebDavHttpException("DELETE", relativePath, response.code)
            }
        }
        if (isDir) {
            createdDirs.removeAll { it == relativePath || it.startsWith("$relativePath/") }
        }
    }

    /** Computes the SHA-256 digest (base64) of a remote file without writing it to disk. */
    fun hash(relativePath: String): String? = runCatching {
        val request = requestBuilder(relativePath).get().build()
        executeWithRetry(request).use { response ->
            if (!response.isSuccessful) {
                throw WebDavHttpException("GET", relativePath, response.code)
            }
            val stream = response.body?.byteStream() ?: return@use null
            val digest = MessageDigest.getInstance("SHA-256")
            stream.use { input ->
                val buffer = ByteArray(HASH_BUFFER_SIZE)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            Base64.encodeToString(digest.digest(), 0).trim()
        }
    }.onFailure { Timber.w(it, "Failed to hash remote %s", relativePath) }.getOrNull()

    companion object {
        private const val HASH_BUFFER_SIZE = 32 * 1024
        private const val MAX_RETRIES = 2
        private const val BASE_RETRY_DELAY_MS = 1000L
        private const val MAX_RETRY_AFTER_MS = 10_000L
        private val RETRYABLE_STATUS_CODES = setOf(429, 503)
        private val XML_MEDIA_TYPE = "application/xml; charset=utf-8".toMediaType()
        private val BINARY_MEDIA_TYPE = "application/octet-stream".toMediaType()
        private val EMPTY_BODY = ByteArray(0).toRequestBody(null)

        /** Shared connection pool and dispatcher across every sync client instance. */
        private val sharedClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .writeTimeout(120, TimeUnit.SECONDS)
                .build()
        }
        private const val PROPFIND_BODY = """<?xml version="1.0" encoding="utf-8"?>
            <d:propfind xmlns:d="DAV:">
              <d:prop>
                <d:resourcetype/>
                <d:getcontentlength/>
                <d:getlastmodified/>
              </d:prop>
            </d:propfind>"""
    }
}
