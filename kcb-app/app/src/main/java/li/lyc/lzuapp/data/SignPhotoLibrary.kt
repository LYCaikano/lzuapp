package li.lyc.lzuapp.data

import android.content.ContentResolver
import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import li.lyc.lzuapp.util.PhotoCodec
import li.lyc.lzuapp.util.PhotoDisturb
import java.io.File

/**
 * 一键签到照片库：用户预先放入若干张签到照片，一键签到时随机取一张，
 * 经 [PhotoDisturb] 扰动重编码后上传（每次上传的像素级内容都不同，防查重）。
 * 存储在应用私有目录 filesDir/sign_library/（退出登录时随个人数据一并清除）。
 */
class SignPhotoLibrary(context: Context) {

    private val dir = File(context.filesDir, "sign_library")

    /** 照片库文件列表（按文件名排序 = 按添加时间排序） */
    fun list(): List<File> =
        dir.listFiles()?.filter { it.isFile && it.length() > 0 }?.sortedBy { it.name } ?: emptyList()

    /** 添加一张照片（解码 + 长边 ≤1280 + JPEG 85 落库；重复内容按时间戳区分） */
    fun add(resolver: ContentResolver, uri: Uri): Boolean {
        dir.mkdirs()
        val bmp = PhotoCodec.decodeSampled(resolver, uri) ?: return false
        val bytes = try {
            PhotoCodec.compressJpeg(bmp, quality = 85)
        } finally {
            bmp.recycle()
        }
        val f = File(dir, "lib_${System.currentTimeMillis()}_${(0..999).random()}.jpg")
        return runCatching { f.writeBytes(bytes) }.isSuccess
    }

    fun remove(file: File) {
        val canonicalDir = runCatching { dir.canonicalFile }.getOrNull() ?: return
        val canonicalParent = runCatching { file.parentFile?.canonicalFile }.getOrNull() ?: return
        if (canonicalParent == canonicalDir) {
            file.delete()
        }
    }

    /** 退出登录时清除照片库内所有用户照片。 */
    fun clearAll() {
        dir.listFiles()?.forEach { runCatching { it.delete() } }
    }

    /** 随机取一张并扰动重编码；库为空或解码失败返回 null */
    fun randomDisturbed(): ByteArray? {
        val files = list()
        if (files.isEmpty()) return null
        val bmp = BitmapFactory.decodeFile(files.random().absolutePath) ?: return null
        return try {
            PhotoDisturb.process(bmp)
        } finally {
            bmp.recycle()
        }
    }
}
