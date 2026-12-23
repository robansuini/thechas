package app.chas.cleaner

import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.storage.StorageManager
import android.provider.MediaStore
import android.provider.OpenableColumns
import java.io.File

/**
 * Minimal read-only ContentProvider used as a fallback to open files that aren't indexed in
 * MediaStore (for example, inside .nomedia folders such as WhatsApp Sent or .statuses).
 * Strictly limited to mounted shared storage outside Android/data and Android/obb.
 */
class FileShareProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? {
        val file = resolve(uri) ?: return null
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val cursor = MatrixCursor(cols, 1)
        val row = cursor.newRow()
        for (col in cols) {
            when (col) {
                OpenableColumns.DISPLAY_NAME -> row.add(file.name)
                OpenableColumns.SIZE -> row.add(file.length())
                MediaStore.MediaColumns.MIME_TYPE -> row.add(getType(uri))
                else -> row.add(null)
            }
        }
        return cursor
    }

    override fun getType(uri: Uri): String {
        val name = uri.lastPathSegment ?: return "*/*"
        val kind = F.kind(Classifier.fileFlags(name))
        return mimeTypeFor(name, kind)
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("Read-only provider")
        val file = resolve(uri) ?: throw java.io.FileNotFoundException(uri.toString())
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()

    private fun resolve(uri: Uri): File? {
        val ctx = context ?: return null
        val segs = uri.pathSegments
        if (segs.size < 3 || segs[0] != "v") return null
        val volIdx = segs[1].toIntOrNull() ?: return null
        val rel = segs.subList(2, segs.size)
        val f = resolveAllowedFile(mountedVolumes(ctx), volIdx, rel) ?: return null
        return if (f.isFile && f.canRead()) f else null
    }

    companion object {
        fun authority(ctx: Context) = "${ctx.packageName}.files"

        fun mountedVolumes(ctx: Context): List<String> {
            val sm = ctx.getSystemService(StorageManager::class.java)
            val list = sm?.storageVolumes
                ?.filter { it.state == Environment.MEDIA_MOUNTED }
                ?.mapNotNull { it.directory?.absolutePath }
                .orEmpty()
            return list.ifEmpty { listOf(Environment.getExternalStorageDirectory().absolutePath) }
        }

        /**
         * Resolves [relSegments] under [volumes]`[volIndex]`, rejecting traversal, symlinks escaping
         * the volume root, and Android/data or Android/obb subtrees.
         */
        internal fun resolveAllowedFile(volumes: List<String>, volIndex: Int, relSegments: List<String>): File? {
            if (volIndex !in volumes.indices || relSegments.isEmpty()) return null
            for (s in relSegments) {
                if (s.isEmpty() || s == "." || s == ".." || s.contains('/')) return null
            }
            return try {
                val root = File(volumes[volIndex]).canonicalFile
                val rootPrefix = root.path.trimEnd(File.separatorChar) + File.separator
                var target = root
                for (s in relSegments) target = File(target, s)
                val canonical = target.canonicalFile
                if (!canonical.path.startsWith(rootPrefix)) return null
                val relPath = canonical.path.substring(rootPrefix.length).lowercase()
                if (relPath == "android/data" || relPath.startsWith("android/data/") ||
                    relPath == "android/obb" || relPath.startsWith("android/obb/")
                ) return null
                canonical
            } catch (_: Exception) {
                null
            }
        }

        /** Splits an absolute [canonicalPath] into `(volumeIndex, relativeSegments)` if allowed. */
        internal fun splitVolumePath(volumes: List<String>, canonicalPath: String): Pair<Int, List<String>>? {
            for (i in volumes.indices) {
                val root = try { File(volumes[i]).canonicalFile } catch (_: Exception) { continue }
                val rootPrefix = root.path.trimEnd(File.separatorChar) + File.separator
                if (!canonicalPath.startsWith(rootPrefix)) continue
                val rel = canonicalPath.substring(rootPrefix.length)
                val relLower = rel.lowercase()
                if (relLower == "android/data" || relLower.startsWith("android/data/") ||
                    relLower == "android/obb" || relLower.startsWith("android/obb/")
                ) return null
                val segs = rel.split('/').filter { it.isNotEmpty() }
                if (segs.isNotEmpty()) return i to segs
            }
            return null
        }

        /** Builds a content:// URI served by [FileShareProvider] for [file], or null if outside shared storage. */
        fun uriFor(ctx: Context, file: File): Uri? {
            val canonical = try { file.canonicalFile.path } catch (_: Exception) { return null }
            val (volIdx, segs) = splitVolumePath(mountedVolumes(ctx), canonical) ?: return null
            val builder = Uri.Builder()
                .scheme("content")
                .authority(authority(ctx))
                .appendPath("v")
                .appendPath(volIdx.toString())
            for (s in segs) builder.appendPath(s)
            return builder.build()
        }

        /**
         * Prefers the file's MediaStore content URI so gallery apps can open it with full swipe
         * navigation. Falls back to [FileShareProvider] for unindexed files (e.g. .nomedia folders).
         * Querying MediaStore touches disk: call off the main thread.
         */
        fun resolveOpenUri(ctx: Context, file: File, kind: Int): Pair<Uri, String>? {
            val mimeFallback = mimeTypeFor(file.name, kind)
            val fromStore = queryMediaStore(ctx, file.absolutePath, mimeFallback)
            if (fromStore != null) return fromStore
            val fallback = uriFor(ctx, file) ?: return null
            return fallback to mimeFallback
        }

        private fun queryMediaStore(ctx: Context, path: String, fallbackMime: String): Pair<Uri, String>? {
            val filesUri = MediaStore.Files.getContentUri("external")
            val proj = arrayOf(
                MediaStore.Files.FileColumns._ID,
                MediaStore.Files.FileColumns.MIME_TYPE,
                MediaStore.Files.FileColumns.MEDIA_TYPE
            )
            return try {
                ctx.contentResolver.query(
                    filesUri,
                    proj,
                    "${MediaStore.MediaColumns.DATA} = ?",
                    arrayOf(path),
                    null
                )?.use { c ->
                    if (!c.moveToFirst()) return null
                    val id = c.getLong(0)
                    val mime = c.getString(1)?.takeIf { it.isNotEmpty() } ?: fallbackMime
                    val mediaType = c.getInt(2)
                    val base = when (mediaType) {
                        MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                        MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                        MediaStore.Files.FileColumns.MEDIA_TYPE_AUDIO -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                        else -> filesUri
                    }
                    ContentUris.withAppendedId(base, id) to mime
                }
            } catch (_: Throwable) {
                null
            }
        }
    }
}
