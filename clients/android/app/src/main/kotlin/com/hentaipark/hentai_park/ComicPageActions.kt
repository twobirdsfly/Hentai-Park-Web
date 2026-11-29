package com.hentaipark.hentai_park

import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.IOException
import java.util.UUID

/** 在持有图片租约期间复制实际显示的文件，接收方不直接访问下载目录。 */
internal fun exportReaderPage(context: Context, original: File, work: String, index: Int, share: Boolean): Intent? {
    val info = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(original.path, info)
    val mime = info.outMimeType ?: throw IOException()
    val extension = when (mime) {
        "image/jpeg" -> "jpg"
        "image/png" -> "png"
        "image/webp" -> "webp"
        "image/gif" -> "gif"
        "image/avif" -> "avif"
        else -> throw IOException()
    }
    val stem = work.replace(Regex("[^\\p{L}\\p{N}._-]"), "_").take(72)
    val name = "hentaipark_${stem}_${index + 1}.$extension"
    if (share) {
        val root = File(context.cacheDir, "shared-pages")
        // 已发出的读取授权有效一天，期间保留独立副本。
        root.listFiles()?.filter { it.lastModified() < System.currentTimeMillis() - 86_400_000L }
            ?.forEach { it.deleteRecursively() }
        val dir = File(root, UUID.randomUUID().toString())
        if (!dir.mkdirs()) throw IOException()
        val file = File(dir, name)
        try {
            original.copyTo(file)
            val uri = ExportFileProvider.grant(context, file)
            return Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).apply {
                    clipData = ClipData.newRawUri(name, uri)
                }
        } catch (e: Exception) {
            file.delete()
            dir.delete()
            throw e
        }
    }
    val resolver = context.contentResolver
    var legacyFile: File? = null
    val columns = ContentValues().apply {
        put(MediaStore.Images.Media.DISPLAY_NAME, name)
        put(MediaStore.Images.Media.MIME_TYPE, mime)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/HentaiPark")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        } else {
            @Suppress("DEPRECATION")
            val album = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "HentaiPark")
            if (!album.isDirectory && !album.mkdirs()) throw IOException()
            val target = File.createTempFile(name.substringBeforeLast('.') + "_", ".$extension", album)
            legacyFile = target
            @Suppress("DEPRECATION")
            put(MediaStore.Images.Media.DATA, target.path)
        }
    }
    val uri = try {
        resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, columns) ?: throw IOException()
    } catch (e: Exception) {
        legacyFile?.delete()
        throw e
    }
    try {
        val output = resolver.openOutputStream(uri) ?: throw IOException()
        output.use { sink -> original.inputStream().use { it.copyTo(sink) } }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null) != 1)
                throw IOException()
        }
    } catch (e: Exception) {
        resolver.delete(uri, null, null)
        throw e
    }
    return null
}
