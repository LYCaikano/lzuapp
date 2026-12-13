package li.lyc.lzuapp.util

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 签到照片解码、EXIF 旋正、缩放与 JPEG 压缩工具。
 * 供查寝手动拍照/选图及一键签到照片库共用，避免多处重复解码逻辑并及时回收中间位图。
 */
object PhotoCodec {

    private const val DEFAULT_MAX_SIDE = 1280
    private const val DEFAULT_JPEG_QUALITY = 85

    /** 解码相册 Uri（长边 ≤ [maxSide]）；API 28+ 走 ImageDecoder（HEIC/EXIF 自动旋正）。 */
    fun decodeSampled(
        resolver: ContentResolver,
        uri: Uri,
        maxSide: Int = DEFAULT_MAX_SIDE,
    ): Bitmap? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return runCatching {
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val w = info.size.width
                    val h = info.size.height
                    if (w > 0 && h > 0 && max(w, h) > maxSide) {
                        val scale = maxSide.toFloat() / max(w, h)
                        decoder.setTargetSize((w * scale).roundToInt(), (h * scale).roundToInt())
                    }
                }
            }.getOrNull()
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val opened = resolver.openFileDescriptor(uri, "r")?.use { pfd ->
            BitmapFactory.decodeFileDescriptor(pfd.fileDescriptor, null, bounds)
            true
        } ?: false
        if (!opened || bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val orientation = resolver.openFileDescriptor(uri, "r")?.use { pfd ->
            runCatching {
                ExifInterface(pfd.fileDescriptor).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
            }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        } ?: ExifInterface.ORIENTATION_NORMAL

        val raw = resolver.openFileDescriptor(uri, "r")?.use { pfd ->
            BitmapFactory.decodeFileDescriptor(
                pfd.fileDescriptor,
                null,
                BitmapFactory.Options().apply { inSampleSize = computeSampleSize(bounds, maxSide) },
            )
        } ?: return null

        return normalizeOrientationAndSize(raw, orientation, maxSide)
    }

    /** 解码本地相机文件并压缩为 JPEG，返回 (字节, 预览位图)。 */
    fun decodeAndCompress(
        file: File,
        maxSide: Int = DEFAULT_MAX_SIDE,
        quality: Int = DEFAULT_JPEG_QUALITY,
    ): Pair<ByteArray, Bitmap>? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val raw = BitmapFactory.decodeFile(
            file.absolutePath,
            BitmapFactory.Options().apply { inSampleSize = computeSampleSize(bounds, maxSide) },
        ) ?: return null
        val orientation = runCatching {
            ExifInterface(file.absolutePath).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        val normalized = normalizeOrientationAndSize(raw, orientation, maxSide)
        return compressJpeg(normalized, quality) to normalized
    }

    /** 解码相册 Uri 并压缩为 JPEG，返回 (字节, 预览位图)。 */
    fun decodeAndCompress(
        context: Context,
        uri: Uri,
        maxSide: Int = DEFAULT_MAX_SIDE,
        quality: Int = DEFAULT_JPEG_QUALITY,
    ): Pair<ByteArray, Bitmap>? {
        val bmp = decodeSampled(context.contentResolver, uri, maxSide) ?: return null
        return compressJpeg(bmp, quality) to bmp
    }

    /** 解码本地缩略图（仅用于列表预览，避免原图占满内存）。 */
    fun decodeThumbnail(file: File, maxSide: Int = 192): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        BitmapFactory.decodeFile(
            file.absolutePath,
            BitmapFactory.Options().apply { inSampleSize = computeSampleSize(bounds, maxSide) },
        )
    }.getOrNull()

    fun compressJpeg(bmp: Bitmap, quality: Int = DEFAULT_JPEG_QUALITY): ByteArray {
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, quality, out)
        return out.toByteArray()
    }

    private fun computeSampleSize(bounds: BitmapFactory.Options, maxSide: Int): Int {
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return 1
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / sample > maxSide) sample *= 2
        return sample
    }

    private fun normalizeOrientationAndSize(
        bmp: Bitmap,
        orientation: Int,
        maxSide: Int,
    ): Bitmap {
        val rotated = when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90,
            ExifInterface.ORIENTATION_ROTATE_180,
            ExifInterface.ORIENTATION_ROTATE_270,
            -> {
                val deg = when (orientation) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    else -> 270f
                }
                val matrix = Matrix().apply { postRotate(deg) }
                Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, matrix, true).also {
                    if (it !== bmp) bmp.recycle()
                }
            }
            else -> bmp
        }
        return if (max(rotated.width, rotated.height) > maxSide) {
            val scale = maxSide.toFloat() / max(rotated.width, rotated.height)
            Bitmap.createScaledBitmap(
                rotated,
                (rotated.width * scale).roundToInt().coerceAtLeast(1),
                (rotated.height * scale).roundToInt().coerceAtLeast(1),
                true,
            ).also {
                if (it !== rotated) rotated.recycle()
            }
        } else {
            rotated
        }
    }
}
