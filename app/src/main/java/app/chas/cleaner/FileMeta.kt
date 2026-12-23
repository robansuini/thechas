package app.chas.cleaner

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.webkit.MimeTypeMap
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.attribute.BasicFileAttributes
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.Year
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/** Parsed date/time from EXIF or media metadata. */
sealed class MetaDate {
    /** Full wall-clock date and time, with optional original timezone offset (e.g. "+02:00"). */
    data class DateTime(val value: LocalDateTime, val offset: String? = null) : MetaDate()
    /** Calendar date only (no time component). */
    data class DateOnly(val value: LocalDate) : MetaDate()
    /** Year only (some media metadata only records the year). */
    data class YearOnly(val value: Int) : MetaDate()

    fun format(zone: ZoneId = ZoneId.systemDefault()): String = when (this) {
        is DateTime -> {
            val fmt = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM)
                .withLocale(Locale.getDefault())
                .format(value)
            if (offset.isNullOrEmpty()) fmt else "$fmt ($offset)"
        }
        is DateOnly -> DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)
            .withLocale(Locale.getDefault())
            .format(value)
        is YearOnly -> value.toString()
    }
}

private val EXIF_FMT = DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss", Locale.ROOT)
private val EXIF_DASH_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT)
private val MEDIA_COMPACT_MS_Z = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss.SSSX", Locale.ROOT)
private val MEDIA_COMPACT_Z = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmssX", Locale.ROOT)
private val MEDIA_COMPACT_LOCAL = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss", Locale.ROOT)
private val MEDIA_ISO_LOCAL = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss", Locale.ROOT)
private val MEDIA_ISO_MS_LOCAL = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS", Locale.ROOT)

private fun normalizeOffset(raw: String?): String? {
    val s = raw?.trim().orEmpty()
    if (s.isEmpty()) return null
    val candidate = when {
        s.equals("Z", ignoreCase = true) -> "Z"
        Regex("^[+-]\\d{4}$").matches(s) -> s.substring(0, 3) + ":" + s.substring(3)
        else -> s
    }
    return try {
        ZoneOffset.of(candidate).id
    } catch (_: Exception) {
        null
    }
}

/** Parses EXIF date tags like "2024:05:12 18:30:45" with optional offset like "+02:00". */
fun parseExifDate(raw: String?, offset: String? = null): MetaDate? {
    val s = raw?.trim()?.replace('\u0000', ' ')?.trim().orEmpty()
    if (s.length < 19 || s.startsWith("0000:00:00") || s.startsWith("0000-00-00")) return null
    val part = s.substring(0, 19)
    val dt = try {
        LocalDateTime.parse(part, EXIF_FMT)
    } catch (_: Exception) {
        try { LocalDateTime.parse(part, EXIF_DASH_FMT) } catch (_: Exception) { null }
    } ?: return null
    if (dt.year < 1970) return null
    return MetaDate.DateTime(dt, normalizeOffset(offset))
}

/**
 * Parses media metadata date strings such as MP4's "20240512T183045.000Z" (converted to [zone]),
 * ISO-8601 timestamps, or bare dates/years. Rejects sentinel dates before 1970 (e.g. 1904-01-01).
 */
fun parseMediaDate(raw: String?, zone: ZoneId = ZoneId.systemDefault()): MetaDate? {
    val s = raw?.trim().orEmpty()
    if (s.isEmpty()) return null

    // UTC / offset compact formats (common in MP4 / 3GP / MOV)
    for (fmt in arrayOf(MEDIA_COMPACT_MS_Z, MEDIA_COMPACT_Z)) {
        try {
            val instant = OffsetDateTime.parse(s, fmt).toInstant()
            val local = LocalDateTime.ofInstant(instant, zone)
            return if (local.year < 1970) null else MetaDate.DateTime(local)
        } catch (_: Exception) { }
    }
    // Standard ISO-8601 instant or offset date-time
    try {
        val instant = Instant.parse(s)
        val local = LocalDateTime.ofInstant(instant, zone)
        return if (local.year < 1970) null else MetaDate.DateTime(local)
    } catch (_: Exception) { }
    try {
        val instant = OffsetDateTime.parse(s).toInstant()
        val local = LocalDateTime.ofInstant(instant, zone)
        return if (local.year < 1970) null else MetaDate.DateTime(local)
    } catch (_: Exception) { }
    // Local date-time formats without timezone
    for (fmt in arrayOf(EXIF_FMT, EXIF_DASH_FMT, MEDIA_COMPACT_LOCAL, MEDIA_ISO_MS_LOCAL, MEDIA_ISO_LOCAL)) {
        try {
            val dt = LocalDateTime.parse(s, fmt)
            return if (dt.year < 1970) null else MetaDate.DateTime(dt)
        } catch (_: Exception) { }
    }
    // Date only
    try {
        val d = LocalDate.parse(s, DateTimeFormatter.ISO_LOCAL_DATE)
        return if (d.year < 1970) null else MetaDate.DateOnly(d)
    } catch (_: Exception) { }
    // Year only
    if (Regex("^\\d{4}$").matches(s)) {
        val y = try { Year.parse(s).value } catch (_: Exception) { return null }
        return if (y < 1970) null else MetaDate.YearOnly(y)
    }
    return null
}

/** Formats milliseconds as "m:ss" or "h:mm:ss". */
fun formatDuration(durationMs: Long): String {
    if (durationMs <= 0L) return "0:00"
    val totalSec = durationMs / 1000L
    val h = totalSec / 3600L
    val m = (totalSec % 3600L) / 60L
    val s = totalSec % 60L
    return if (h > 0) "%d:%02d:%02d".format(Locale.ROOT, h, m, s)
    else "%d:%02d".format(Locale.ROOT, m, s)
}

/**
 * Picks evenly spread timestamps inside a video (avoiding the very start and very end, which are
 * often black frames). Returns strictly increasing timestamps in microseconds.
 */
fun videoFrameTimesUs(durationMs: Long, count: Int = 5): LongArray {
    if (durationMs <= 0L) return longArrayOf(0L)
    if (durationMs < 1_500L) return longArrayOf(durationMs * 500L)
    val n = if (durationMs < 4_000L) minOf(count, 3) else count.coerceAtLeast(1)
    val out = LongArray(n)
    var len = 0
    for (k in 0 until n) {
        val us = (durationMs * (2L * k + 1L) / (2L * n)) * 1000L
        if (len == 0 || us > out[len - 1]) out[len++] = us
    }
    return out.copyOf(len)
}

/** Target bounds fitting raw video dimensions inside [maxDim] x [maxDim] while keeping aspect ratio. */
fun videoTargetSize(rawW: Int, rawH: Int, maxDim: Int): Pair<Int, Int> {
    val cap = maxDim.coerceAtLeast(1)
    if (rawW <= 0 || rawH <= 0) return cap to cap
    val longest = maxOf(rawW, rawH)
    val scale = cap.toDouble() / longest.toDouble()
    val w = (rawW * scale).toInt().coerceAtLeast(1)
    val h = (rawH * scale).toInt().coerceAtLeast(1)
    return w to h
}

/**
 * True when a decoded video frame still needs rotation. Some Android versions auto-rotate in
 * getScaledFrameAtTime and others don't; comparing orientation avoids double-rotating.
 */
fun shouldRotateFrame(rawW: Int, rawH: Int, rotation: Int, bmpW: Int, bmpH: Int): Boolean {
    if (rotation != 90 && rotation != 270) return false
    if (rawW <= 0 || rawH <= 0 || bmpW <= 0 || bmpH <= 0 || rawW == rawH) return false
    return (bmpW > bmpH) == (rawW > rawH)
}

/** Combines camera make and model without duplicating the make prefix. */
fun formatCamera(make: String?, model: String?): String? {
    val mk = make?.trim().orEmpty()
    val md = model?.trim().orEmpty()
    return when {
        mk.isEmpty() && md.isEmpty() -> null
        mk.isEmpty() -> md
        md.isEmpty() -> mk
        md.startsWith(mk, ignoreCase = true) -> md
        else -> "$mk $md"
    }
}

/** Best-effort MIME type from filename and index kind. */
fun mimeTypeFor(name: String, kind: Int): String {
    val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
    if (ext.isNotEmpty()) {
        val fromMap = try { MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) } catch (_: Throwable) { null }
        if (!fromMap.isNullOrEmpty()) return fromMap
    }
    return when (kind) {
        F.K_IMAGE -> "image/*"
        F.K_GIF -> "image/gif"
        F.K_VIDEO -> "video/*"
        F.K_AUDIO -> "audio/*"
        F.K_APK -> "application/vnd.android.package-archive"
        else -> "*/*"
    }
}

class VideoStill(val timeMs: Long, val bitmap: Bitmap)

/**
 * Extracts evenly spaced stills from a video off the main thread. Calls [onFrame] as each still
 * finishes decoding so the preview stays responsive.
 */
fun loadVideoStills(
    path: String,
    count: Int = 5,
    maxDim: Int = 720,
    cancelled: () -> Boolean,
    onFrame: (VideoStill) -> Unit
) {
    try {
        MediaMetadataRetriever().use { mmr ->
            mmr.setDataSource(path)
            val durationMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val rawW = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val rawH = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rotation = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            val (dstW, dstH) = videoTargetSize(rawW, rawH, maxDim)
            val times = videoFrameTimesUs(durationMs, count)

            for (us in times) {
                if (cancelled()) return
                val raw = try {
                    mmr.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, dstW, dstH)
                        ?: mmr.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST, dstW, dstH)
                } catch (_: Throwable) { null } ?: continue
                val bmp = if (shouldRotateFrame(rawW, rawH, rotation, raw.width, raw.height)) {
                    val m = Matrix().apply { postRotate(rotation.toFloat()) }
                    val rotated = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
                    if (rotated !== raw) raw.recycle()
                    rotated
                } else raw
                if (cancelled()) { bmp.recycle(); return }
                onFrame(VideoStill(us / 1000L, bmp))
            }
        }
    } catch (_: Throwable) { }
}

/** Detailed file, EXIF, and media metadata for the preview dialog. */
data class FileDetails(
    val sizeBytes: Long,
    val fileCreatedMs: Long?,
    val fileModifiedMs: Long?,
    val mimeType: String,
    val width: Int = 0,
    val height: Int = 0,
    val durationMs: Long = 0L,
    val camera: String? = null,
    val exifOriginal: MetaDate? = null,
    val exifDigitized: MetaDate? = null,
    val exifModified: MetaDate? = null,
    val mediaDate: MetaDate? = null,
    val mediaTitle: String? = null,
    val mediaArtist: String? = null,
    val mediaAlbum: String? = null,
    val exifChecked: Boolean = false
) {
    val hasExifDates: Boolean get() = exifOriginal != null || exifDigitized != null || exifModified != null
}

/** Reads filesystem attributes plus EXIF/media metadata. Slow: never call on the main thread. */
fun readFileDetails(path: String, name: String, kind: Int, fallbackSize: Long, fallbackMtime: Long): FileDetails {
    var sizeBytes = fallbackSize
    var fileCreatedMs: Long? = null
    var fileModifiedMs: Long? = fallbackMtime.takeIf { it > 0L }
    try {
        val attrs = Files.readAttributes(Paths.get(path), BasicFileAttributes::class.java)
        sizeBytes = attrs.size()
        val mtime = attrs.lastModifiedTime().toMillis()
        if (mtime > 0L) fileModifiedMs = mtime
        val ctime = attrs.creationTime().toMillis()
        if (ctime > 0L) fileCreatedMs = ctime
    } catch (_: Throwable) { }

    var mime = mimeTypeFor(name, kind)
    var w = 0
    var h = 0
    var durationMs = 0L
    var camera: String? = null
    var exifOriginal: MetaDate? = null
    var exifDigitized: MetaDate? = null
    var exifModified: MetaDate? = null
    var mediaDate: MetaDate? = null
    var mediaTitle: String? = null
    var mediaArtist: String? = null
    var mediaAlbum: String? = null
    var exifChecked = false

    if (kind == F.K_IMAGE || kind == F.K_GIF) {
        exifChecked = true
        try {
            val exif = ExifInterface(File(path))
            exifOriginal = parseExifDate(
                exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL),
                exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL)
            )
            exifDigitized = parseExifDate(
                exif.getAttribute(ExifInterface.TAG_DATETIME_DIGITIZED),
                exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_DIGITIZED)
            )
            exifModified = parseExifDate(
                exif.getAttribute(ExifInterface.TAG_DATETIME),
                exif.getAttribute(ExifInterface.TAG_OFFSET_TIME)
            )
            camera = formatCamera(
                exif.getAttribute(ExifInterface.TAG_MAKE),
                exif.getAttribute(ExifInterface.TAG_MODEL)
            )
            val ew = exif.getAttributeInt(ExifInterface.TAG_IMAGE_WIDTH, 0)
            val eh = exif.getAttributeInt(ExifInterface.TAG_IMAGE_LENGTH, 0)
            val ori = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            val swap = ori == ExifInterface.ORIENTATION_ROTATE_90 ||
                ori == ExifInterface.ORIENTATION_ROTATE_270 ||
                ori == ExifInterface.ORIENTATION_TRANSPOSE ||
                ori == ExifInterface.ORIENTATION_TRANSVERSE
            if (ew > 0 && eh > 0) {
                w = if (swap) eh else ew
                h = if (swap) ew else eh
            }
        } catch (_: Throwable) { }
        if (w <= 0 || h <= 0) {
            try {
                val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(path, o)
                if (o.outWidth > 0 && o.outHeight > 0) { w = o.outWidth; h = o.outHeight }
                if (!o.outMimeType.isNullOrEmpty()) mime = o.outMimeType
            } catch (_: Throwable) { }
        }
    } else if (kind == F.K_VIDEO || kind == F.K_AUDIO) {
        try {
            MediaMetadataRetriever().use { mmr ->
                mmr.setDataSource(path)
                durationMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                mediaDate = parseMediaDate(mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE))
                val mmMime = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE)
                if (!mmMime.isNullOrEmpty()) mime = mmMime
                if (kind == F.K_VIDEO) {
                    val rw = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                    val rh = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                    val rot = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                    if (rw > 0 && rh > 0) {
                        val swap = rot == 90 || rot == 270
                        w = if (swap) rh else rw
                        h = if (swap) rw else rh
                    }
                } else {
                    mediaTitle = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.trim()?.ifEmpty { null }
                    mediaArtist = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)?.trim()?.ifEmpty { null }
                    mediaAlbum = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)?.trim()?.ifEmpty { null }
                }
            }
        } catch (_: Throwable) { }
    }

    return FileDetails(
        sizeBytes = sizeBytes,
        fileCreatedMs = fileCreatedMs,
        fileModifiedMs = fileModifiedMs,
        mimeType = mime,
        width = w,
        height = h,
        durationMs = durationMs,
        camera = camera,
        exifOriginal = exifOriginal,
        exifDigitized = exifDigitized,
        exifModified = exifModified,
        mediaDate = mediaDate,
        mediaTitle = mediaTitle,
        mediaArtist = mediaArtist,
        mediaAlbum = mediaAlbum,
        exifChecked = exifChecked
    )
}
