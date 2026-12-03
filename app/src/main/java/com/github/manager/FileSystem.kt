package com.github.manager

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.core.content.ContextCompat
import android.content.pm.PackageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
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
    val isArchiveContainer: Boolean
        get() = !isDirectory && !isArchiveEntry && (
            name.endsWith(".apk", true) ||
            name.endsWith(".apks", true) ||
            name.endsWith(".zip", true) ||
            name.endsWith(".jar", true)
        )
}

object SkyFileSystem {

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

    suspend fun copyOrMove(
        items: List<SkyFile>,
        destDirPath: String,
        move: Boolean
    ): Boolean = withContext(Dispatchers.IO) {
        val destDir = File(destDirPath)
        if (!destDir.exists() || !destDir.isDirectory) return@withContext false
        var allOk = true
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
                } else {
                    val src = File(item.path)
                    val dst = File(destDir, item.name)
                    if (src.absolutePath == dst.absolutePath) continue
                    src.copyRecursively(dst, overwrite = true)
                    if (move) src.deleteRecursively()
                }
            } catch (e: Exception) {
                e.printStackTrace()
                allOk = false
            }
        }
        allOk
    }

    suspend fun deleteItems(items: List<SkyFile>): Boolean = withContext(Dispatchers.IO) {
        var allOk = true
        for (item in items) {
            if (item.isArchiveEntry) continue
            try {
                if (!File(item.path).deleteRecursively()) allOk = false
            } catch (e: Exception) {
                allOk = false
            }
        }
        allOk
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