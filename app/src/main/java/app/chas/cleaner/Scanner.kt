package app.chas.cleaner

import android.content.res.Resources
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.text.NumberFormat

/** A long-running background task that can report its progress. */
interface Job {
    fun status(r: Resources): String
    fun cancel()
}

/** Saved scans keep these flags: raise ScanStore.FORMAT when they change. */
object Classifier {
    private val IMG = setOf("jpg", "jpeg", "png", "webp", "heic", "heif", "bmp")
    private val VID = setOf("mp4", "3gp", "mkv", "mov", "webm", "avi", "m4v")
    private val AUD = setOf("mp3", "m4a", "aac", "ogg", "opus", "wav", "amr", "flac")
    private val DOC = setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "odt", "ods", "csv", "rtf", "epub")
    private val APK = setOf("apk", "xapk", "apks", "apkm")
    private val ARC = setOf("zip", "rar", "7z", "tar", "gz", "tgz")

    /** File type by extension, plus the DOTFILE bit for hidden files. */
    fun fileFlags(name: String): Int {
        val dot = name.lastIndexOf('.')
        val ext = if (dot >= 0 && dot < name.length - 1) name.substring(dot + 1).lowercase() else ""
        val kind = when {
            ext == "gif" -> F.K_GIF
            ext in IMG -> F.K_IMAGE
            ext in VID -> F.K_VIDEO
            ext in AUD -> F.K_AUDIO
            ext in DOC -> F.K_DOC
            ext in APK -> F.K_APK
            ext in ARC -> F.K_ARCHIVE
            else -> F.K_OTHER
        }
        if (name.startsWith(".trashed-")) return kind or F.DOTFILE or F.SYS_TRASH
        return if (name.startsWith(".")) kind or F.DOTFILE else kind
    }

    /** Classifies a folder once; all its files inherit these flags. */
    fun dirFlags(path: String, isAndroidRoot: Boolean, parent: Int): Int {
        var f = parent
        val slash = path.lastIndexOf('/')
        val n = path.substring(slash + 1).lowercase()
        if (isAndroidRoot) f = f or F.APPDIR
        if (n.startsWith(".")) f = f or F.HIDDEN_DIR
        if (n == ".thumbnails") f = f or F.THUMB_CACHE
        if (n == "whatsapp" || n == "whatsapp business") f = f or F.WA
        if (f and F.WA != 0) {
            f = f or when {
                n.endsWith(" images") -> F.WA_IMAGES
                n.endsWith("video notes") -> F.WA_VNOTES
                n.endsWith(" video") -> F.WA_VIDEO
                n.endsWith("voice notes") -> F.WA_VOICE
                n.endsWith(" audio") -> F.WA_AUDIO
                n.endsWith(" documents") -> F.WA_DOCS
                n.endsWith(" stickers") -> F.WA_STICKERS
                n.endsWith("animated gifs") -> F.WA_GIFS
                n == ".statuses" -> F.WA_STATUS
                n == "sent" -> F.WA_SENT
                else -> 0
            }
        }
        if (n == "screenshots" || n == "screen recordings") f = f or F.SCREENSHOT
        if (n == "download" || n == "downloads") f = f or F.DOWNLOAD
        // Legacy /Telegram, or Telegram's own media folder under /Android/media (never other apps' data)
        if (n == "telegram" && (f and F.APPDIR == 0 || path.lowercase().contains("/android/media/org.telegram.messenger")))
            f = f or F.TELEGRAM
        if (n == "camera" && path.lowercase().endsWith("/dcim/camera")) f = f or F.CAMERA
        return f
    }
}

/**
 * Walks storage as a stream (never loading whole directory listings),
 * keeping only the essentials in a compact FileIndex.
 */
class Scanner(private val roots: List<String>) : Job {
    @Volatile var cancelled = false
    @Volatile private var files = 0
    @Volatile private var bytes = 0L
    @Volatile private var current = ""

    override fun cancel() { cancelled = true }

    override fun status(r: Resources): String {
        val nf = NumberFormat.getIntegerInstance()
        return r.getString(R.string.status_scanning, nf.format(files), Fmt.size(bytes)) + "\n" + Fmt.shortDir(current)
    }

    fun run(): FileIndex {
        val idx = FileIndex()
        for (root in roots) {
            if (cancelled) break
            val skip = setOf("$root/Android/data", "$root/Android/obb") + Dust.skipDirs(root)
            val androidRoot = "$root/Android"
            val stack = ArrayDeque<Int>()
            try {
                Files.walkFileTree(Paths.get(root), object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (cancelled) return FileVisitResult.TERMINATE
                        val p = dir.toString()
                        if (p in skip) return FileVisitResult.SKIP_SUBTREE
                        val parent = if (stack.isEmpty()) 0 else idx.dirFlags(stack.last())
                        stack.addLast(idx.addDir(p, Classifier.dirFlags(p, p == androidRoot, parent)))
                        current = p
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (attrs.isRegularFile && stack.isNotEmpty()) {
                            val name = file.fileName.toString()
                            val d = stack.last()
                            val size = attrs.size()
                            idx.add(d, name, size, attrs.lastModifiedTime().toMillis(),
                                idx.dirFlags(d) or Classifier.fileFlags(name))
                            files++
                            bytes += size
                        }
                        return if (cancelled) FileVisitResult.TERMINATE else FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult =
                        FileVisitResult.CONTINUE

                    override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                        if (stack.isNotEmpty()) stack.removeLast()
                        return FileVisitResult.CONTINUE
                    }
                })
            } catch (e: Exception) {
                // An unreadable volume must not stop the rest
            }
        }
        idx.seal()
        return idx
    }
}
