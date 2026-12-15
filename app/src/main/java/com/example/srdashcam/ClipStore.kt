package com.example.srdashcam

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.provider.MediaStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 片段文件管理：循环保留、锁定、保存到相册。锁定片段文件名以 lock_ 开头。 */
class ClipStore(private val context: Context) {

    val clipsDir: File = File(context.filesDir, "clips").apply { mkdirs() }

    fun newSegmentFile(): File {
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        return File(clipsDir, "seg_$ts.mp4")
    }

    fun listClips(): List<Clip> =
        (clipsDir.listFiles { f -> f.extension == "mp4" } ?: emptyArray())
            .sortedByDescending { it.lastModified() }
            .map {
                Clip(
                    fileName = it.name,
                    locked = it.name.startsWith("lock_"),
                    sizeBytes = it.length(),
                    lastModified = it.lastModified()
                )
            }

    /** 把当前片段改为锁定（改名），返回新文件；失败返回原文件。 */
    fun lockFile(file: File): File {
        if (file.name.startsWith("lock_")) return file
        val target = File(clipsDir, "lock_" + file.name.removePrefix("seg_"))
        return if (file.renameTo(target)) target else file
    }

    /** 循环清理：未锁定片段只保留最近 [keep] 段，其余删除（含水印元数据）。 */
    fun pruneUnlocked(keep: Int = 6) {
        val unlocked = (clipsDir.listFiles { f ->
            f.extension == "mp4" && !f.name.startsWith("lock_")
        } ?: emptyArray()).sortedByDescending { it.lastModified() }
        unlocked.drop(keep).forEach { f ->
            f.delete()
            File(clipsDir, f.nameWithoutExtension + ".txt").delete()
        }
    }

    /** 写水印元数据（时间/车速/坐标），与片段同名 .txt。 */
    fun writeMetadata(videoFile: File, text: String) {
        try {
            File(clipsDir, videoFile.nameWithoutExtension + ".txt").writeText(text)
        } catch (_: Exception) {
        }
    }

    /** 保存到系统相册（Movies/SR行车记录仪），成功返回 true。 */
    fun saveToGallery(file: File): Boolean {
        return try {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, file.name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/SR行车记录仪")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
            }
            val uri = context.contentResolver.insert(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values
            ) ?: return false
            context.contentResolver.openOutputStream(uri)?.use { out ->
                file.inputStream().use { it.copyTo(out) }
            } ?: return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.Video.Media.IS_PENDING, 0)
                context.contentResolver.update(uri, values, null, null)
            }
            true
        } catch (_: Exception) {
            false
        }
    }
}
