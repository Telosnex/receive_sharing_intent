package com.kasem.receive_sharing_intent

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import android.webkit.MimeTypeMap
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.URLConnection
import java.util.Locale
import java.util.UUID

internal class ShareLimits(context: Context) {
    private val metadata = context.packageManager
        .getApplicationInfo(context.packageName, PackageManager.GET_META_DATA).metaData
    private val limits = listOf("photo", "pdf", "document").associateWith { kind ->
        metadata?.getInt("receive_sharing_intent.${kind}_limit_mib")
            ?.takeIf { it > 0 }?.times(1024L * 1024) ?: Long.MAX_VALUE
    }
    val reportItemFailures = limits.values.any { it != Long.MAX_VALUE }

    fun kind(name: String, mime: String?): String {
        val extension = name.lowercase(Locale.ROOT).substringAfterLast('.', "")
        return when (extension) {
            "png", "jpg", "jpeg", "webp", "avif" -> "photo"
            "pdf" -> "pdf"
            "docx", "xlsx", "txt", "md" -> "document"
            else -> {
                val photoMime = mime?.lowercase(Locale.ROOT)
                when {
                    extension != "svg" && photoMime?.startsWith("image/") == true &&
                        photoMime != "image/svg+xml" -> "photo"
                    mime == "application/pdf" -> "pdf"
                    else -> "document"
                }
            }
        }
    }

    fun bytes(kind: String): Long = limits.getValue(kind)
}

internal data class SharedSource(
    val path: String?,
    val mime: String?,
    val staged: Boolean = false,
    val oversized: String? = null,
)

/** A namespace only this plugin writes to. Keep its session lock for the process lifetime. */
internal class ShareStaging private constructor(private val directory: File, @Suppress("unused") private val lease: RandomAccessFile) {
    private val owned = mutableMapOf<String, File>()

    fun copy(context: Context, uri: Uri, hint: String?, limits: ShareLimits): SharedSource {
        val resolver = context.contentResolver
        val suppliedName = try {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0 && cursor.moveToFirst()) cursor.getString(index) else null
            }
        } catch (error: Exception) {
            Log.w("ShareStaging", "Could not query shared media", error)
            null
        }
        val providerMime = if (hint == null || hint.endsWith("/*") || hint == "application/octet-stream") {
            try { resolver.getType(uri) } catch (_: Exception) { null }
        } else null
        val mime = providerMime?.takeUnless { it == "application/octet-stream" } ?: hint
        val name = suppliedName?.let { File(it).name }
            ?.takeUnless { it.isEmpty() || it == "." || it == ".." || '\u0000' in it }
            ?: "shared" + (MimeTypeMap.getSingleton().getExtensionFromMimeType(mime ?: "")?.let { ".$it" } ?: "")
        val effectiveMime = mime ?: URLConnection.guessContentTypeFromName(name)
        val kind = limits.kind(name, effectiveMime)
        val max = limits.bytes(kind)
        val folder = File(directory, "item-${UUID.randomUUID()}")
        if (!folder.mkdir()) throw IOException("Cannot create share staging directory")
        val target = File(folder, name)
        var keep = false
        try {
            val input = resolver.openInputStream(uri) ?: throw IOException("Cannot open shared file")
            input.use {
                target.outputStream().use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var remaining = max
                    while (true) {
                        // Read at most one byte beyond the limit to distinguish exact-size files.
                        val requested = if (remaining >= buffer.size) buffer.size else remaining.toInt() + 1
                        val count = input.read(buffer, 0, requested)
                        if (count < 0) break
                        if (count > remaining) return SharedSource(null, effectiveMime, oversized = kind)
                        output.write(buffer, 0, count)
                        remaining -= count
                    }
                }
            }
            synchronized(owned) { owned[target.path] = target }
            keep = true
            return SharedSource(target.path, effectiveMime, staged = true)
        } finally {
            if (!keep) {
                target.delete()
                folder.delete()
            }
        }
    }

    fun release(paths: List<String>) {
        for (path in paths) {
            val target = synchronized(owned) { owned.remove(path) } ?: continue
            target.parentFile?.let(::removeTree)
        }
    }

    companion object {
        private var instance: ShareStaging? = null

        @Synchronized
        fun open(context: Context): ShareStaging {
            instance?.let { return it }
            val root = File(context.cacheDir.canonicalFile, "receive-sharing-intent")
            if ((!root.mkdir() && !root.isDirectory) || root.canonicalFile != root) {
                throw IOException("Cannot create share staging root")
            }
            // Lock creation and sweeping against each other, including across app processes.
            RandomAccessFile(File(root, ".sweep"), "rw").use { control ->
                control.channel.lock().use {
                    root.listFiles()?.filter { it.name.startsWith("session-") && it.isDirectory &&
                        it.canonicalFile == it }?.forEach { stale ->
                        val marker = File(stale, ".lease")
                        if (marker.canonicalFile == marker) {
                            RandomAccessFile(marker, "rw").use { file ->
                                file.channel.tryLock()?.use {
                                    removeTree(stale)
                                }
                            }
                        }
                    }
                    val folder = File(root, "session-${UUID.randomUUID()}")
                    if (!folder.mkdir()) throw IOException("Cannot create share staging session")
                    val lease = RandomAccessFile(File(folder, ".lease"), "rw")
                    try {
                        lease.channel.lock()
                    } catch (error: Exception) {
                        lease.close()
                        throw error
                    }
                    return ShareStaging(folder, lease).also { instance = it }
                }
            }
        }

        private fun removeTree(file: File) {
            // Do not walk a symlink, even inside the plugin's own directory.
            if (file.isDirectory && file.canonicalFile == file) file.listFiles()?.forEach(::removeTree)
            file.delete()
        }
    }
}
