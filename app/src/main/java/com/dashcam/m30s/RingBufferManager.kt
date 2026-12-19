package com.dashcam.m30s

import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class RingBufferManager(private val context: Context) {

    val videosDir: File
    val photosDir: File
    val isPublicStorage: Boolean

    private val timeFormat = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
    private val photoTimeFormat = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US)

    init {
        val canUsePublic = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            true
        }

        if (canUsePublic) {
            @Suppress("DEPRECATION")
            val movies = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                "M30sDashcam"
            )
            @Suppress("DEPRECATION")
            val pictures = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                "M30sDashcam"
            )
            val okVideos = movies.exists() || movies.mkdirs()
            val okPhotos = pictures.exists() || pictures.mkdirs()
            if (okVideos && okPhotos && movies.canWrite() && pictures.canWrite()) {
                videosDir = movies
                photosDir = pictures
                isPublicStorage = true
            } else {
                val fallback = File(context.getExternalFilesDir(null), "Dashcam")
                videosDir = File(fallback, "videos").apply { mkdirs() }
                photosDir = File(fallback, "photos").apply { mkdirs() }
                isPublicStorage = false
            }
        } else {
            val fallback = File(context.getExternalFilesDir(null), "Dashcam")
            videosDir = File(fallback, "videos").apply { mkdirs() }
            photosDir = File(fallback, "photos").apply { mkdirs() }
            isPublicStorage = false
        }
        Log.i(TAG, "Storage initialized (public=$isPublicStorage): videos=$videosDir photos=$photosDir")
    }

    /**
     * Allocates a new MP4 file path and deletes oldest MP4 files beforehand
     * so total video files stay within [maxFiles] (e.g., 3 × 500 MB).
     */
    @Synchronized
    fun allocateNextVideoFile(maxFiles: Int, protectedFiles: Set<String> = emptySet()): File {
        videosDir.mkdirs()
        pruneVideos(maxFiles = (maxFiles - 1).coerceAtLeast(0), protectedFiles = protectedFiles)
        val stamp = timeFormat.format(Date())
        var file = File(videosDir, "vid_$stamp.mp4")
        var suffix = 1
        while (file.exists()) {
            file = File(videosDir, "vid_${stamp}_$suffix.mp4")
            suffix++
        }
        return file
    }

    @Synchronized
    fun pruneVideos(maxFiles: Int, protectedFiles: Set<String> = emptySet()) {
        val files = listVideoFiles()
        for (file in files) {
            if (file.length() == 0L && file.absolutePath !in protectedFiles) {
                Log.i(TAG, "Removing empty video: ${file.name}")
                deleteAndUnindex(file)
            }
        }
        val remaining = listVideoFiles()
        var excess = remaining.size - maxFiles
        for (file in remaining) {
            if (excess <= 0) break
            if (file.absolutePath in protectedFiles) continue
            if (deleteAndUnindex(file)) {
                Log.i(TAG, "Rotated out old video: ${file.name}")
                excess--
            }
        }
    }

    @Synchronized
    fun savePhotoBytes(bytes: ByteArray, maxPhotos: Int): File {
        photosDir.mkdirs()
        val file = File(photosDir, "img_${photoTimeFormat.format(Date())}.jpg")
        file.outputStream().use { out ->
            out.write(bytes)
            out.flush()
        }
        notifyMediaScanner(file)
        prunePhotos(maxPhotos)
        return file
    }

    @Synchronized
    fun prunePhotos(maxPhotos: Int) {
        val files = listPhotoFiles()
        val excess = files.size - maxPhotos.coerceAtLeast(1)
        if (excess <= 0) return
        for (i in 0 until excess) {
            val file = files[i]
            if (deleteAndUnindex(file)) {
                Log.i(TAG, "Rotated out old photo: ${file.name}")
            }
        }
    }

    fun notifyMediaScanner(file: File?) {
        if (file == null || !file.exists()) return
        try {
            MediaScannerConnection.scanFile(
                context,
                arrayOf(file.absolutePath),
                null,
                null
            )
        } catch (e: Exception) {
            Log.w(TAG, "MediaScanner failed: ${e.message}")
        }
    }

    private fun deleteAndUnindex(file: File): Boolean {
        val deleted = file.delete()
        if (deleted) {
            try {
                MediaScannerConnection.scanFile(
                    context,
                    arrayOf(file.absolutePath),
                    null,
                    null
                )
            } catch (_: Exception) {
            }
        }
        return deleted
    }

    /** Oldest first. */
    @Synchronized
    fun listVideoFiles(): List<File> {
        return videosDir.listFiles { f -> f.isFile && f.name.endsWith(".mp4", ignoreCase = true) }
            ?.sortedBy { it.name }
            ?: emptyList()
    }

    /** Oldest first. */
    @Synchronized
    fun listPhotoFiles(): List<File> {
        return photosDir.listFiles { f -> f.isFile && f.name.endsWith(".jpg", ignoreCase = true) }
            ?.sortedBy { it.name }
            ?: emptyList()
    }

    fun getStorageSummary(): String {
        return if (isPublicStorage) {
            "Movies/M30sDashcam  &  Pictures/M30sDashcam (visible in Gallery / My Files)"
        } else {
            "${videosDir.parentFile?.absolutePath ?: videosDir.absolutePath} (hidden app folder)"
        }
    }

    companion object {
        private const val TAG = "RingBufferManager"
    }
}
