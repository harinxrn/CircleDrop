package com.dropit.tv

import android.os.Environment
import java.io.File

data class LocalTvFile(
    val file: File,
    val name: String,
    val size: Long,
    val mimeType: String,
)

/**
 * Minimal honest D-pad file browser scanning Download/DropIT and common media folders.
 * Does not load file contents into memory.
 */
object TvFileScanner {
    fun listCandidateFiles(): List<LocalTvFile> {
        val roots = listOf(
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "DropIT"),
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM),
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC),
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS),
        )
        val seen = HashSet<String>()
        val out = ArrayList<LocalTvFile>()
        for (root in roots) {
            if (!root.exists() || !root.isDirectory || !root.canRead()) continue
            val files = root.listFiles() ?: continue
            for (f in files.sortedByDescending { it.lastModified() }) {
                if (!f.isFile || !f.canRead() || f.name.startsWith(".") || f.name.endsWith(".dropit-part")) continue
                val key = f.absolutePath
                if (seen.add(key)) {
                    out.add(LocalTvFile(f, f.name, f.length(), guessMime(f.name)))
                }
                if (out.size >= 80) return out
            }
        }
        return out
    }

    private fun guessMime(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        "mp4", "mkv", "mov" -> "video/mp4"
        "mp3", "m4a", "flac" -> "audio/mpeg"
        "pdf" -> "application/pdf"
        "txt" -> "text/plain"
        "apk" -> "application/vnd.android.package-archive"
        else -> "application/octet-stream"
    }
}
