package com.github.manager

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.util.LruCache
import android.widget.Toast
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile

data class SkyFile(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val size: Long = 0L,
    val isArchiveEntry: Boolean = false,
    val archivePath: String? = null,
    val internalPath: String = ""
) {
    private val lower get() = name.lowercase()

    val isAppPackage: Boolean
        get() = !isDirectory && !isArchiveEntry && (
            lower.endsWith(".apk") || lower.endsWith(".apks") ||
            lower.endsWith(".xapk") || lower.endsWith(".apkm")
        )

    val isArchiveContainer: Boolean
        get() = isAppPackage || (!isDirectory && !isArchiveEntry && (
            lower.endsWith(".zip") || lower.endsWith(".jar")
        ))

    val isImage: Boolean
        get() = !isDirectory && (
            lower.endsWith(".png") || lower.endsWith(".jpg") ||
            lower.endsWith(".jpeg") || lower.endsWith(".webp") ||
            lower.endsWith(".gif") || lower.endsWith(".bmp")
        )

    val isAudio: Boolean
        get() = !isDirectory && (
            lower.endsWith(".mp3") || lower.endsWith(".opus") ||
            lower.endsWith(".wav") || lower.endsWith(".ogg") ||
            lower.endsWith(".flac") || lower.endsWith(".m4a") ||
            lower.endsWith(".aac") || lower.endsWith(".amr") ||
            lower.endsWith(".wma")
        )

    val isVideo: Boolean
        get() = !isDirectory && (
            lower.endsWith(".mp4") || lower.endsWith(".mkv") ||
            lower.endsWith(".webm") || lower.endsWith(".3gp") ||
            lower.endsWith(".avi")
        )
}

object SkyFileSystem {

    private val apkIconCache = LruCache<String, ImageBitmap>(60)

    val rootStoragePath: String
        get() = Environment.getExternalStorageDirectory().absolutePath

    fun hasStoragePermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(
                context, android.Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    fun requestStoragePermission(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                    data = Uri.parse("package:${context.packageName}")
                }
                context.startActivity(intent)
            } catch (e: Exception) {
                context.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        }
    }

    suspend fun getApkIcon(context: Context, apkPath: String): ImageBitmap? {
        apkIconCache.get(apkPath)?.let { return it }
        return withContext(Dispatchers.IO) {
            try {
                val pm = context.packageManager
                val info = pm.getPackageArchiveInfo(apkPath, 0) ?: return@withContext null
                val appInfo = info.applicationInfo ?: return@withContext null
                appInfo.sourceDir = apkPath
                appInfo.publicSourceDir = apkPath
                val drawable = appInfo.loadIcon(pm)
                val size = 96
                val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bitmap)
                drawable.setBounds(0, 0, size, size)
                drawable.draw(canvas)
                val img = bitmap.asImageBitmap()
                apkIconCache.put(apkPath, img)
                img
            } catch (_: Exception) {
                null
            }
        }
    }

    suspend fun extractEntryToCache(context: Context, item: SkyFile): File? = withContext(Dispatchers.IO) {
        if (!item.isArchiveEntry || item.archivePath == null) return@withContext File(item.path)
        try {
            val outFile = File(context.cacheDir, "preview_${item.name.replace("/", "_")}")
            ZipFile(File(item.archivePath)).use { zip ->
                val entry = zip.getEntry(item.internalPath) ?: return@withContext null
                zip.getInputStream(entry).use { input ->
                    outFile.outputStream().use { output -> input.copyTo(output) }
                }
            }
            outFile
        } catch (e: Exception) {
            null
        }
    }

    suspend fun installPackage(context: Context, skyFile: SkyFile) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
            withContext(Dispatchers.Main) {
                Toast.makeText(context, "Activa 'Instalar apps desconocidas' para SKY Manager", Toast.LENGTH_LONG).show()
                val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                    data = Uri.parse("package:${context.packageName}")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            }
            return
        }

        withContext(Dispatchers.IO) {
            try {
                val file = File(skyFile.path)
                val packageInstaller = context.packageManager.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                val sessionId = packageInstaller.createSession(params)
                val session = packageInstaller.openSession(sessionId)

                if (skyFile.name.endsWith(".apk", true)) {
                    session.openWrite("base.apk", 0, file.length()).use { out ->
                        file.inputStream().use { input -> input.copyTo(out) }
                        session.fsync(out)
                    }
                } else {
                    ZipFile(file).use { zip ->
                        val entries = zip.entries()
                        var count = 0
                        while (entries.hasMoreElements()) {
                            val entry = entries.nextElement()
                            if (!entry.isDirectory && entry.name.endsWith(".apk", true)) {
                                val safeName = entry.name.replace("/", "_")
                                val size = if (entry.size > 0) entry.size else -1L
                                session.openWrite(safeName, 0, size).use { out ->
                                    zip.getInputStream(entry).use { input -> input.copyTo(out) }
                                    session.fsync(out)
                                }
                                count++
                            }
                        }
                        if (count == 0) throw Exception("No se encontraron APKs dentro del paquete")
                    }
                }

                val action = "com.github.manager.INSTALL_STATUS_${System.currentTimeMillis()}"
                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(ctx: Context, intent: Intent) {
                        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -1)
                        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                            @Suppress("DEPRECATION")
                            val confirmIntent = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                            if (confirmIntent != null) {
                                confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                ctx.startActivity(confirmIntent)
                            }
                        } else {
                            if (status == PackageInstaller.STATUS_SUCCESS) {
                                Toast.makeText(ctx, "Instalación completada", Toast.LENGTH_SHORT).show()
                            } else if (status != PackageInstaller.STATUS_FAILURE_ABORTED) {
                                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "Error al instalar"
                                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
                            }
                            try { ctx.unregisterReceiver(this) } catch (_: Exception) {}
                        }
                    }
                }

                ContextCompat.registerReceiver(
                    context,
                    receiver,
                    IntentFilter(action),
                    ContextCompat.RECEIVER_NOT_EXPORTED
                )

                val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                } else {
                    PendingIntent.FLAG_UPDATE_CURRENT
                }
                val pendingIntent = PendingIntent.getBroadcast(context, sessionId, Intent(action), flags)
                session.commit(pendingIntent.intentSender)
                session.close()
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, "Error: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    suspend fun listFiles(
        currentPath: String,
        archivePath: String? = null,
        internalPrefix: String = ""
    ): List<SkyFile> = withContext(Dispatchers.IO) {
        if (archivePath != null) {
            return@withContext listArchiveEntries(archivePath, internalPrefix)
        }
        val dir = File(currentPath)
        val raw = dir.listFiles() ?: return@withContext emptyList()
        raw.map { file ->
            SkyFile(
                name = file.name,
                path = file.absolutePath,
                isDirectory = file.isDirectory,
                size = if (file.isDirectory) 0L else file.length()
            )
        }.sortedWith(compareByDescending<SkyFile> { it.isDirectory }.thenBy { it.name.lowercase() })
    }

    private fun listArchiveEntries(archivePath: String, prefix: String): List<SkyFile> {
        val folders = mutableSetOf<String>()
        val files = mutableListOf<SkyFile>()
        try {
            ZipFile(File(archivePath)).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    val name = entry.name
                    if (!name.startsWith(prefix) || name == prefix) continue
                    val relative = name.removePrefix(prefix)
                    if (relative.contains("/")) {
                        val folderName = relative.substringBefore("/")
                        if (folderName.isNotEmpty()) folders.add(folderName)
                    } else if (relative.isNotEmpty()) {
                        files.add(
                            SkyFile(
                                name = relative,
                                path = "$archivePath!/$name",
                                isDirectory = false,
                                size = entry.size.coerceAtLeast(0L),
                                isArchiveEntry = true,
                                archivePath = archivePath,
                                internalPath = name
                            )
                        )
                    }
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        val folderList = folders.map { folderName ->
            SkyFile(
                name = folderName,
                path = "$archivePath!/$prefix$folderName/",
                isDirectory = true,
                isArchiveEntry = true,
                archivePath = archivePath,
                internalPath = "$prefix$folderName/"
            )
        }.sortedBy { it.name.lowercase() }

        return folderList + files.sortedBy { it.name.lowercase() }
    }

    private fun copyStreamSafe(src: File, dst: File) {
        if (src.isDirectory) {
            if (!dst.exists()) dst.mkdirs()
            src.listFiles()?.forEach { child ->
                copyStreamSafe(child, File(dst, child.name))
            }
        } else {
            dst.parentFile?.mkdirs()
            src.inputStream().use { input ->
                dst.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
        }
    }

    suspend fun copyOrMove(
        context: Context,
        items: List<SkyFile>,
        destDirPath: String,
        move: Boolean
    ): Boolean = withContext(Dispatchers.IO) {
        val destDir = File(destDirPath)
        if (!destDir.exists() || !destDir.isDirectory) {
            withContext(Dispatchers.Main) {
                Toast.makeText(context, "La carpeta destino no existe", Toast.LENGTH_SHORT).show()
            }
            return@withContext false
        }
        var processed = 0
        var skippedSame = 0
        var errorMsg: String? = null

        for (item in items) {
            try {
                if (item.isArchiveEntry && item.archivePath != null) {
                    ZipFile(File(item.archivePath)).use { zip ->
                        if (item.isDirectory) {
                            val entries = zip.entries()
                            while (entries.hasMoreElements()) {
                                val entry = entries.nextElement()
                                if (entry.name.startsWith(item.internalPath) && !entry.isDirectory) {
                                    val rel = entry.name.removePrefix(item.internalPath)
                                    val outFile = File(destDir, "${item.name}/$rel")
                                    outFile.parentFile?.mkdirs()
                                    zip.getInputStream(entry).use { input ->
                                        outFile.outputStream().use { output -> input.copyTo(output) }
                                    }
                                }
                            }
                        } else {
                            val entry = zip.getEntry(item.internalPath)
                            if (entry != null) {
                                val outFile = File(destDir, item.name)
                                zip.getInputStream(entry).use { input ->
                                    outFile.outputStream().use { output -> input.copyTo(output) }
                                }
                            }
                        }
                    }
                    processed++
                } else {
                    val src = File(item.path)
                    val dst = File(destDir, item.name)
                    if (src.canonicalPath == dst.canonicalPath) {
                        skippedSame++
                        continue
                    }
                    if (src.isDirectory && dst.canonicalPath.startsWith(src.canonicalPath + File.separator)) {
                        errorMsg = "No puedes copiar una carpeta dentro de sí misma"
                        continue
                    }
                    if (move && src.renameTo(dst)) {
                        processed++
                    } else {
                        copyStreamSafe(src, dst)
                        if (move) src.deleteRecursively()
                        processed++
                    }
                }
            } catch (e: Exception) {
                errorMsg = e.message ?: "Error desconocido"
            }
        }

        withContext(Dispatchers.Main) {
            val msg = when {
                errorMsg != null -> "Error: $errorMsg"
                processed > 0 -> if (move) "Movido(s) $processed elemento(s)" else "Copiado(s) $processed elemento(s)"
                skippedSame > 0 -> "El origen y destino son la misma carpeta"
                else -> "No se realizaron cambios"
            }
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
        }
        errorMsg == null
    }

    suspend fun renameItem(context: Context, item: SkyFile, newName: String): Boolean = withContext(Dispatchers.IO) {
        if (item.isArchiveEntry || newName.isBlank()) return@withContext false
        try {
            val src = File(item.path)
            val dst = File(src.parentFile, newName.trim())
            val ok = src.renameTo(dst)
            withContext(Dispatchers.Main) {
                Toast.makeText(context, if (ok) "Renombrado" else "No se pudo renombrar", Toast.LENGTH_SHORT).show()
            }
            ok
        } catch (e: Exception) {
            withContext(Dispatchers.Main) {
                Toast.makeText(context, "Error: ${e.message}", Toast.LENGTH_SHORT).show()
            }
            false
        }
    }

    suspend fun calculateSha256(filePath: String): String = withContext(Dispatchers.IO) {
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(8192)
            File(filePath).inputStream().use { input ->
                var read = input.read(buffer)
                while (read > 0) {
                    digest.update(buffer, 0, read)
                    read = input.read(buffer)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        } catch (_: Exception) {
            "No disponible"
        }
    }

    suspend fun deleteItems(context: Context, items: List<SkyFile>): Boolean = withContext(Dispatchers.IO) {
        var count = 0
        for (item in items) {
            if (item.isArchiveEntry) continue
            try {
                if (File(item.path).deleteRecursively()) count++
            } catch (_: Exception) {}
        }
        withContext(Dispatchers.Main) {
            Toast.makeText(context, "Eliminado(s) $count elemento(s)", Toast.LENGTH_SHORT).show()
        }
        count > 0
    }

    suspend fun createFolder(parentPath: String, name: String): Boolean = withContext(Dispatchers.IO) {
        try {
            File(parentPath, name.trim()).mkdirs()
        } catch (e: Exception) {
            false
        }
    }

    fun formatSize(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return String.format("%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024) return String.format("%.1f MB", mb)
        return String.format("%.2f GB", mb / 1024.0)
    }
}