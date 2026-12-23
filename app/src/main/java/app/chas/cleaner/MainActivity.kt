package app.chas.cleaner

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.media.MediaPlayer
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.StatFs
import android.os.SystemClock
import android.os.storage.StorageManager
import android.provider.Settings
import android.text.TextUtils
import android.text.format.DateUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.lang.ref.WeakReference
import java.text.NumberFormat
import java.util.BitSet

class MainActivity : Activity() {

    private companion object {
        const val SORT_SIZE_DESC = 0
        const val SORT_SIZE_ASC = 1
        const val SORT_DATE_NEW = 2
        const val SORT_DATE_OLD = 3
        const val SORT_NAME = 4
        const val SORT_TYPE = 5
        val SORT_LABELS = intArrayOf(R.string.sort_size, R.string.sort_small, R.string.sort_new,
            R.string.sort_date, R.string.sort_name, R.string.sort_type)
        const val MEMES_SURE = 0
        const val MEMES_MAYBE = 1
        const val PERM = -1
        const val HOME = 0
        const val LIST = 1
        const val DUST = 2
        const val SETTINGS = 3
        const val DUST_BATCH = 4
        const val KEY_SCREEN = "screen"
        const val FX_NONE = 0
        const val FX_SNAP = 1
        const val FX_REVERSE = 2
        const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
        val AGE_DAYS = intArrayOf(0, 30, 90, 180, 365)
        val AGE_LABELS = intArrayOf(R.string.age_all, R.string.age_1m, R.string.age_3m, R.string.age_6m, R.string.age_1y)
        const val SWEEP_EVERY = 3_600_000L
        const val SOURCE_URL = "https://github.com/robansuini/thechas"
        const val REQ_NOTIF = 1001
        const val PREF_NOTIF_ASKED = "notif_asked"
        /** Main-thread handler no activity owns: job results survive the activity being recreated. */
        val UI = Handler(Looper.getMainLooper())
        const val RETRY = 1000L

        // From here on, nothing holds an activity: these outlive the one that started them.

        fun onScreen(): MainActivity? = Store.ui?.get()?.takeUnless { it.isDestroyed }

        /** Shows the loaded scan [s], and then checks it against the files in storage. */
        fun showSaved(s: SavedScan, dir: File) {
            if (!Store.restore(s)) {
                // With no newer scan, only a job was in the way: an undo right after opening, say.
                if (Store.index == null) UI.postDelayed({ showSaved(s, dir) }, RETRY)
                return
            }
            onScreen()?.let { if (it.screen == HOME) it.showHome() }
            checkMissing(s.index, dir)
        }

        /**
         * Takes files that no longer exist off the lists of the scan [idx], and returns those that
         * exist again. A check that overlaps a job is worthless, and is made again.
         */
        fun checkMissing(idx: FileIndex, dir: File) {
            if (idx !== Store.index) return
            if (Store.job != null) { UI.postDelayed({ checkMissing(idx, dir) }, RETRY); return }
            val before = idx.gone.clone() as BitSet
            val jobs = Store.jobsStarted
            Thread {
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                val missing = idx.missing()
                UI.post {
                    // Jobs are counted because a snap and its undo leave the same files gone as before,
                    // but the check may have looked in between.
                    if (jobs != Store.jobsStarted || !Store.applyMissing(idx, before, missing)) {
                        UI.postDelayed({ checkMissing(idx, dir) }, RETRY)
                    } else if (missing != before) {
                        onScreen()?.goneChanged()
                        Store.save(dir)
                    }
                }
            }.start()
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val nf: NumberFormat = NumberFormat.getIntegerInstance()
    /**
     * Where the scan and the fingerprints are kept. They hold file names, and allowBackup="false"
     * doesn't stop transfers to another phone since Android 12: only this folder is never copied.
     */
    private val scanDir: File get() = noBackupFilesDir
    private lateinit var thumbs: Thumbs
    /** Whole window: holds the screen and, during a snap, the dust layer above it. */
    private lateinit var root: FrameLayout
    /** The current screen, kept clear of the system bars. */
    private lateinit var frame: FrameLayout
    private var backCb: Any? = null
    private var previewDialog: AlertDialog? = null
    private var homeScroll: ScrollView? = null

    private var screen = HOME
    private var ageIdx = 0
    private var ageScroll: HorizontalScrollView? = null
    /** When the automatic sweep last ran here, by [SystemClock.elapsedRealtime]. */
    private var sweptAt = 0L
    private var progressTv: TextView? = null
    private var dust: DustView? = null
    private var loadingBatches = false
    /** Goes up when the dust changes: a list of snaps that was being read by then is read again. */
    private var batchesVersion = 0
    private var dustBatch: SnapBatch? = null
    private var dustItems: List<DustItem>? = null
    private var loadingDustItems = false
    private var snack: View? = null

    // List screen state
    private var listTitle = ""
    /** The scan [listIds] and [selected] belong to: they are positions in it, and mean other files in any other. */
    private var listIndex: FileIndex? = null
    private var listIds = IntArray(0)
    private var dupMode = false
    /** The age filter of the duplicates list: files from then on aren't offered. */
    private var dupCutoff = Long.MAX_VALUE
    private var gridMode = false
    private var memesMode = false
    private var similarMode = false
    private var similarCutoff = Long.MAX_VALUE
    private var memeTier = MEMES_SURE
    private var memesCutoff = Long.MAX_VALUE
    private var sortMode = SORT_SIZE_DESC
    private val selected = BitSet()
    private var selInfo: TextView? = null
    private var warnTv: TextView? = null
    private var snapBtn: HoldButton? = null
    private var adapter: FileAdapter? = null

    // ================================================================ lifecycle

    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(Lang.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Store.ui = WeakReference(this)
        if (savedInstanceState?.getInt(KEY_SCREEN, HOME) == SETTINGS) screen = SETTINGS
        thumbs = Thumbs(dp(110))
        root = FrameLayout(this)
        frame = FrameLayout(this)
        root.addView(frame, FrameLayout.LayoutParams(MATCH, MATCH))
        setContentView(root)
        // Edge-to-edge on every version (Android 15+ forces it), with light bar icons on the dark background.
        @Suppress("DEPRECATION")   // only needed before Android 15, which is always edge-to-edge
        if (Build.VERSION.SDK_INT < 35) window.setDecorFitsSystemWindows(false)
        window.insetsController?.setSystemBarsAppearance(0,
            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS)
    }

    /** Sweeps old dust in the background, when the app is opened or comes back after a while. */
    private fun autoSweep() {
        val t = SystemClock.elapsedRealtime()
        if (sweptAt != 0L && t - sweptAt < SWEEP_EVERY) return
        sweptAt = t
        val vols = volumes()
        val now = now()
        Thread {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            try { Dust.migrate(vols) } catch (e: Exception) { }
            val (n, b) = try { Dust.sweepOld(vols, now) } catch (e: Exception) { 0 to 0L }
            onMain {
                if (n > 0) toast(getString(R.string.dust_auto_swept, Fmt.size(b)))
                dustChanged()
                if (screen == HOME || screen == DUST) refresh()
            }
        }.start()
    }

    /** Brings back the scan of the last session. */
    private fun loadScan() {
        if (Store.loadAsked || Store.index != null || Store.job != null) return
        Store.loadAsked = true
        val dir = scanDir
        Thread {
            val saved = ScanStore.load(dir)
            if (saved != null) UI.post { showSaved(saved, dir) }
        }.start()
    }

    override fun onDestroy() {
        if (Store.ui?.get() === this) Store.ui = null
        main.removeCallbacksAndMessages(null)
        thumbs.shutdown()
        previewDialog?.dismiss()
        previewDialog = null
        val cb = backCb
        if (cb != null && Build.VERSION.SDK_INT >= 33) BackApi33.unregister(this, cb)
        backCb = null
        super.onDestroy()
    }

    /** Runs [r] on the main thread, unless this activity is gone by then. */
    private fun onMain(r: () -> Unit) {
        main.post { if (!isDestroyed) r() }
    }

    override fun onResume() {
        super.onResume()
        // Android can stack two of these: jobs report to the one on screen, also after the other closes.
        Store.ui = WeakReference(this)
        Store.uiVisible = true
        ScanService.cancelDoneNotification(this)
        val allowed = Environment.isExternalStorageManager()
        if (allowed) { autoSweep(); loadScan() }
        if (!allowed) showPermission()
        else if (screen == PERM || screen == HOME) showHome()
        else if (screen == SETTINGS) showSettings()
        else if (screen == LIST) {
            if (listIndex !== Store.index) showHome() else if (dropGoneRows()) showList()
        }
        // A job that finished while no activity was alive
        Store.pendingDone?.let { Store.pendingDone = null; it(this) }
        if (Store.job != null) main.post(ticker)
        else if (dust != null && dust?.onFinished == null) endJob()   // our job reported to the other one
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (screen == SETTINGS) outState.putInt(KEY_SCREEN, SETTINGS)
    }

    override fun onPause() {
        if (Store.ui?.get() === this) Store.uiVisible = false
        super.onPause()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_NOTIF) launchScanService()
    }

    /** Back on Android 11 and 12. From Android 13 on, BackApi33 handles it (predictive back). */
    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (!handleBack()) super.onBackPressed()
    }

    /** Returns true if the app handled back itself. */
    private fun handleBack(): Boolean {
        if (dust != null) return true                       // a snap is running: ignore
        if (screen == DUST_BATCH) { showDust(); return true }
        if (screen == LIST || screen == DUST || screen == SETTINGS) { showHome(); return true }
        return false
    }

    /**
     * Only intercept back when the app has somewhere to go back to, so on the home
     * screen the system plays its predictive "back to home" animation.
     */
    private fun syncBack() {
        if (Build.VERSION.SDK_INT >= 33) {
            val want = dust != null || screen == LIST || screen == DUST || screen == DUST_BATCH || screen == SETTINGS
            val cb = backCb
            if (want && cb == null) backCb = BackApi33.register(this) { handleBack() }
            else if (!want && cb != null) { BackApi33.unregister(this, cb); backCb = null }
        }
    }

    // ================================================================ UI helpers

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun dpf(v: Float) = v * resources.displayMetrics.density
    private fun str(id: Int, vararg a: Any): String = getString(id, *a)
    /** A text about [n] things, which comes first in it. */
    private fun many(id: Int, n: Int, vararg a: Any): String = resources.getQuantityString(id, n, nf.format(n), *a)
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
    private fun cs(n: Int, b: Long) = str(R.string.items, nf.format(n), Fmt.size(b))
    private fun lp(w: Int, h: Int, weight: Float = 0f) = LinearLayout.LayoutParams(w, h, weight)
    private fun lpm(w: Int, h: Int, t: Int = 0, b: Int = 0, weight: Float = 0f) =
        LinearLayout.LayoutParams(w, h, weight).apply { topMargin = t; bottomMargin = b }

    private fun tv(s: CharSequence, sp: Float = 15f, color: Int = Pal.TEXT, bold: Boolean = false) =
        TextView(this).apply {
            text = s
            textSize = sp
            setTextColor(color)
            if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setLineSpacing(0f, 1.1f)
        }

    private fun ripple(d: Drawable): Drawable = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), d, null)

    private fun vbox() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun hbox() = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private fun pill(s: String, bg: Int, fg: Int = if (bg == Pal.VIOLET) Pal.BG0 else Pal.TEXT, onClick: () -> Unit) = tv(s, 14f, fg, true).apply {
        gravity = Gravity.CENTER
        setPadding(dp(16), dp(10), dp(16), dp(10))
        background = ripple(rounded(bg, dpf(999f)))
        setOnClickListener { onClick() }
    }

    private fun primary(s: String, onClick: () -> Unit) = tv(s, 17f, Pal.BG0, true).apply {
        gravity = Gravity.CENTER
        setPadding(dp(20), dp(17), dp(20), dp(17))
        background = ripple(brandGradient(dpf(999f)))
        setOnClickListener { onClick() }
    }

    private fun card() = vbox().apply {
        background = rounded(Pal.CARD, dpf(22f), Pal.STROKE, dp(1))
        setPadding(dp(16), dp(14), dp(16), dp(14))
    }

    private fun section(parent: LinearLayout, title: String) {
        parent.addView(tv(title, 15f, Pal.MUTED, true).apply {
            setPadding(dp(4), dp(24), 0, dp(10))
        })
    }

    /** [permanent]: what it does can't be undone. */
    private fun hold(label: String, color: Int, permanent: Boolean = false, onDone: () -> Unit) =
        HoldButton(this, Pal.CARD2, color, permanent).apply {
            this.label = label
            onComplete = onDone
            onShortTap = { toast(str(if (permanent) R.string.hold_hint_permanent else R.string.hold_hint)) }
            onCovered = { toast(str(R.string.covered)) }
        }

    /**
     * Switches screens. The dust layer (in [root], over the whole window) stays if a snap is
     * running, and so does an undo notice that is still showing.
     */
    private fun setScreen(content: View) {
        val old = frame
        val keepSnack = snack?.takeIf { it.parent != null }
        frame = FrameLayout(this)
        frame.addView(content, FrameLayout.LayoutParams(MATCH, MATCH))
        old.removeAllViews()
        root.removeView(old)
        // Edge-to-edge: the background reaches behind the system bars, the content stays clear of them.
        frame.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsets.CONSUMED
        }
        root.addView(frame, 0, FrameLayout.LayoutParams(MATCH, MATCH))
        if (keepSnack != null) frame.addView(keepSnack, snackParams()) else snack = null
        frame.requestApplyInsets()
        syncBack()
    }

    private fun now() = Now(System.currentTimeMillis(), SystemClock.elapsedRealtime(),
        Settings.Global.getInt(contentResolver, Settings.Global.BOOT_COUNT, 0),
        Settings.Global.getInt(contentResolver, Settings.Global.AUTO_TIME, 0) == 1)

    private fun volumes(): List<String> {
        val sm = getSystemService(StorageManager::class.java)
        val l = sm.storageVolumes
            .filter { it.state == Environment.MEDIA_MOUNTED }
            .mapNotNull { it.directory?.absolutePath }
        return l.ifEmpty { listOf(Environment.getExternalStorageDirectory().absolutePath) }
    }

    private fun scanMedia(paths: List<String>) {
        if (paths.isEmpty()) return
        paths.chunked(500).forEach {
            MediaScannerConnection.scanFile(applicationContext, it.toTypedArray(), null, null)
        }
    }

    private fun refresh() = when (screen) {
        HOME -> showHome()
        LIST -> showList()
        DUST -> showDust()
        DUST_BATCH -> dustBatch?.let { showDustBatch(it) } ?: showDust()
        SETTINGS -> showSettings()
        else -> Unit
    }

    // ================================================================ background tasks

    private val ticker = object : Runnable {
        override fun run() {
            main.removeCallbacks(this)
            val j = Store.job
            val s = j?.status(resources) ?: ""
            progressTv?.text = s
            dust?.message = s
            if (j != null) main.postDelayed(this, 200)
        }
    }

    /**
     * Runs [work] in the background. [done] runs on the main thread with whichever activity is
     * alive when the job ends (it may have been recreated meanwhile), or with the next one.
     */
    private fun <T> runJob(job: Job, fx: Int, work: () -> T?, done: MainActivity.(T?) -> Unit) {
        if (Store.job != null) { toast(str(R.string.busy)); return }
        Store.job = job
        Store.jobsStarted++
        if (fx != FX_NONE) {
            dust?.let { root.removeView(it) }   // one that is still fading
            val dv = DustView(this, fx == FX_REVERSE)
            dv.message = job.status(resources)
            dust = dv
            root.addView(dv, FrameLayout.LayoutParams(MATCH, MATCH))
            syncBack()
        }
        val t0 = SystemClock.uptimeMillis()
        Thread {
            val r = try { work() } catch (e: Throwable) { null }
            // let the animation breathe for at least a moment
            val wait = 900 - (SystemClock.uptimeMillis() - t0)
            UI.postDelayed({
                Store.job = null
                val complete: MainActivity.() -> Unit = { endJob(); done(this, r) }
                val a = onScreen()
                if (a != null) complete(a) else Store.pendingDone = complete
            }, if (fx != FX_NONE) wait.coerceAtLeast(0) else 0)
        }.start()
        main.post(ticker)
    }

    /** Clears the progress line and lets the dust layer fade out. */
    private fun endJob() {
        progressTv?.text = ""
        val dv = dust ?: return
        dv.message = ""
        dv.onFinished = {
            (dv.parent as? ViewGroup)?.removeView(dv)
            if (dust === dv) dust = null
            syncBack()
        }
        dv.finish()
    }

    /** Forgets the list of snaps, because the dust on disk has changed. */
    private fun dustChanged() {
        Store.batches = null
        batchesVersion++
    }

    private fun loadBatches() {
        if (loadingBatches) return
        loadingBatches = true
        val version = batchesVersion
        val vols = volumes()
        Thread {
            val b = try { Dust.batches(vols) } catch (e: Exception) { emptyList() }
            onMain {
                loadingBatches = false
                if (version != batchesVersion) { loadBatches(); return@onMain }
                Store.batches = b
                if (screen == HOME || screen == DUST) refresh()
            }
        }.start()
    }

    /** Full chained analysis (files → duplicates → memes) running inside [ScanService]. */
    private fun startScan() {
        if (Store.job != null) { toast(str(R.string.busy)); return }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            val prefs = getPreferences(MODE_PRIVATE)
            if (!prefs.getBoolean(PREF_NOTIF_ASKED, false)) {
                prefs.edit().putBoolean(PREF_NOTIF_ASKED, true).apply()
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
                return
            }
        }
        launchScanService()
    }

    private fun launchScanService() {
        if (Store.job != null) { toast(str(R.string.busy)); return }
        val b = windowManager.currentWindowMetrics.bounds
        val screenRatio = maxOf(b.width(), b.height()).toDouble() / maxOf(1, minOf(b.width(), b.height()))
        ScanService.start(this, screenRatio)
    }

    internal fun onScanStarted() {
        main.post(ticker)
        if (screen == HOME) showHome()
    }

    internal fun onNewScanReady() {
        thumbs.clear()
        if (screen == LIST) {   // it lists the previous scan
            previewDialog?.dismiss()
            toast(str(R.string.list_outdated))
            showHome()
        } else if (screen == HOME) showHome()
    }

    internal fun onScanProgressChanged() {
        if (screen == HOME) showHome()
    }

    internal fun onScanFinished() {
        progressTv?.text = ""
        if (screen == HOME) showHome()
    }

    // ================================================================ snap and reverse snap

    /**
     * Snaps the files at positions [ids] of [idx], which must still be the current scan.
     * [survivor]: see [Snapper]; for duplicates, it keeps one copy of each group on disk.
     */
    private fun snap(idx: FileIndex, ids: IntArray, label: String, survivor: ((Int) -> Int)? = null) {
        if (ids.isEmpty()) return
        if (idx !== Store.index) { toast(str(R.string.list_outdated)); showHome(); return }
        val job = Snapper(idx, ids, volumes(), label, now(), survivor)
        runJob(job, FX_SNAP, { job.run(); job }) { _ ->
            for (i in job.moved) idx.gone.set(i)
            dustChanged()
            scanMedia(job.removedPaths)
            if (screen == LIST) dropGoneRows()
            refresh()
            val lines = ArrayList<String>()
            if (job.failed > 0) lines.add(str(R.string.not_moved, nf.format(job.failed)))
            if (job.changed > 0) lines.add(many(R.plurals.left_changed, job.changed))
            if (job.ok > 0 || lines.isEmpty()) lines.add(0, many(R.plurals.snap_done, job.ok, Fmt.size(job.bytes)))
            val onHome = screen == HOME
            // On Home, the persistent reverseBar() already provides a single Undo button for the latest snap.
            val hasWarning = job.failed > 0 || job.changed > 0
            if (!onHome) {
                val undo = { reverse(SnapBatch(job.batchId, label, job.ok, job.bytes)) }
                showSnack(lines.joinToString("\n"), undo.takeIf { job.ok > 0 })
            } else if (hasWarning) {
                showSnack(lines.joinToString("\n"), null)
            } else {
                dropSnack()
            }
            loadBatches()
            Store.save(scanDir)
        }
    }

    /** Updates the screen after a check changed which files are gone. */
    private fun goneChanged() {
        if (screen == HOME) showHome()
        if (screen != LIST) return
        val hadRows = listIds.isNotEmpty()
        dropGoneRows()
        // The same list view, so that the scroll stays.
        if (hadRows && listIds.isNotEmpty()) { adapter?.notifyDataSetChanged(); updateSelInfo() } else showList()
    }

    /** Takes files that are no longer there off the list. Returns true if the list changed. */
    private fun dropGoneRows(): Boolean {
        val idx = listIndex ?: return false
        val before = listIds
        if (dupMode) Store.dups?.unselectBroken(idx, before, selected)
        listIds = when {
            dupMode -> dupListIds()
            similarMode -> similarListIds()
            else -> listIds.filter { idx.alive(it) }.toIntArray()
        }
        val visible = BitSet(idx.count)
        for (i in listIds) visible.set(i)
        selected.and(visible)
        return !listIds.contentEquals(before)
    }

    private fun reverse(batch: SnapBatch, onlyStored: Set<String>? = null) {
        val job = Reverser(volumes(), batch, onlyStored)
        val expected = onlyStored?.size ?: batch.count
        runJob(job, FX_REVERSE, { job.run() }) { pairs ->
            dropSnack()   // its undo may be for this snap
            val back = pairs ?: emptyList()
            // Back, but the lists of this scan don't have them
            val unlisted = Store.index != null && !Store.putBack(back.mapTo(HashSet()) { it.second }, job.ctimes, batch.id)
            if (unlisted) Store.restoredNeedsRescan = true
            scanMedia(back.map { it.second })
            dustChanged()
            if (screen == DUST_BATCH && onlyStored != null) {
                val remaining = dustItems?.filter { it.storedPath !in onlyStored }
                if (remaining.isNullOrEmpty()) {
                    dustItems = null
                    showDust()
                } else {
                    dustItems = remaining
                    dustBatch = SnapBatch(batch.id, batch.label, remaining.size, remaining.sumOf { it.size })
                    showDustBatch(dustBatch!!)
                }
            } else if (screen == DUST_BATCH) {
                dustItems = null
                showDust()
            } else if (screen == LIST) showHome()
            else refresh()
            val missing = expected - back.size
            toast(many(R.plurals.reversed, back.size) +
                (if (missing > 0) "\n" + str(R.string.not_restored, nf.format(missing)) else "") +
                (if (back.any { it.first != it.second }) "\n" + str(R.string.reversed_renamed) else "") +
                if (unlisted) "\n" + str(R.string.reversed_rescan) else "")
            loadBatches()
            Store.save(scanDir)
        }
    }

    private fun sweepAll() {
        val list = Store.batches ?: return
        if (list.isEmpty()) return
        val job = Sweeper(volumes(), list)
        runJob(job, FX_SNAP, { job.run(); job }) { _ ->
            dropSnack()
            dustChanged()
            toast(str(R.string.dust_swept, Fmt.size(job.bytes)))
            refresh()
            loadBatches()
        }
    }

    private fun emptySysTrash(cutoff: Long) {
        val idx = Store.index ?: return
        val job = SysTrashEmptier(idx, cutoff)
        runJob(job, FX_SNAP, { job.run(); job }) { _ ->
            for (i in job.removed) idx.gone.set(i)
            scanMedia(job.removedPaths)
            refresh()
            val msg = str(R.string.systrash_done, Fmt.size(job.bytes))
            if (job.changed > 0) showSnack(msg + "\n" + many(R.plurals.systrash_changed, job.changed), null) else toast(msg)
            Store.save(scanDir)
        }
    }

    /** Above the snap button on lists, and above the reverse snap bar on home. */
    private fun snackParams() = FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM).apply {
        val bottom = when {
            screen == LIST -> maxOf(dp(84), (snapBtn?.height ?: 0) + dp(28))
            screen == HOME && !Store.batches.isNullOrEmpty() -> dp(100)
            else -> dp(16)
        }
        setMargins(dp(12), 0, dp(12), bottom)
    }

    private fun dropSnack() {
        snack?.let { (it.parent as? ViewGroup)?.removeView(it) }
        snack = null
    }

    /**
     * Bottom notice, which hides itself, with undo if [onUndo] is given. It survives screen
     * refreshes while showing. For texts longer than the two lines Android 12+ leaves in a toast.
     */
    private fun showSnack(msg: String, onUndo: (() -> Unit)?) {
        dropSnack()
        val bar = hbox().apply {
            background = rounded(Pal.CARD2, dpf(18f), Pal.STROKE, dp(1))
            setPadding(dp(16), dp(12), if (onUndo != null) dp(10) else dp(16), dp(12))
            elevation = dpf(12f)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE   // read aloud, as a toast is
        }
        bar.addView(tv(msg, 14f), lp(0, WRAP, 1f))
        if (onUndo != null) bar.addView(pill(str(R.string.undo), Pal.VIOLET) {
            (bar.parent as? ViewGroup)?.removeView(bar)
            onUndo()
        })
        frame.addView(bar, snackParams())
        snack = bar
        bar.alpha = 0f
        bar.translationY = dpf(30f)
        bar.animate().alpha(1f).translationY(0f).setDuration(220).start()
        main.postDelayed({
            if (bar.parent != null) bar.animate().alpha(0f).setDuration(300)
                .withEndAction { (bar.parent as? ViewGroup)?.removeView(bar) }.start()
        }, 7000)
    }

    // ================================================================ permission

    private fun showPermission() {
        screen = PERM
        val root = vbox().apply {
            setPadding(dp(28), dp(64), dp(28), dp(28))
            gravity = Gravity.CENTER_HORIZONTAL
        }
        root.addView(ImageView(this).apply { setImageResource(R.drawable.snap_mark) }, lp(dp(120), dp(132)))
        root.addView(tv(str(R.string.perm_title), 24f, bold = true).apply { gravity = Gravity.CENTER }, lpm(MATCH, WRAP, t = dp(24)))
        root.addView(tv(str(R.string.perm_body), 15f, Pal.MUTED).apply { gravity = Gravity.CENTER }, lpm(MATCH, WRAP, t = dp(12), b = dp(28)))
        root.addView(primary(str(R.string.perm_button)) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
            } catch (e: Exception) {
                try { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
                catch (e: Exception) { toast(str(R.string.perm_by_hand)) }
            }
        }, lp(MATCH, WRAP))
        setScreen(ScrollView(this).apply { addView(root) })
    }

    // ================================================================ home

    private fun showHome() {
        val keepY = homeScroll?.scrollY ?: 0
        val keepAgeX = ageScroll?.scrollX ?: 0
        screen = HOME
        adapter = null
        val idx = Store.index
        val job = Store.job
        val col = vbox().apply { setPadding(dp(18), dp(22), dp(18), dp(130)) }

        // Header
        val head = hbox()
        head.addView(ImageView(this).apply { setImageResource(R.drawable.snap_mark) }, lp(dp(46), dp(50)).apply { marginEnd = dp(12) })
        head.addView(tv(str(R.string.app_name), 27f, bold = true), lp(0, WRAP, 1f))
        head.addView(tv("⚙", 22f, Pal.MUTED).apply {
            contentDescription = str(R.string.settings_title)
            gravity = Gravity.CENTER
            minWidth = dp(48)
            minHeight = dp(48)
            background = ripple(rounded(Pal.CARD, dpf(999f), Pal.STROKE, dp(1)))
            setOnClickListener { showSettings() }
        }, lp(dp(48), dp(48)))
        col.addView(head)

        // Storage
        col.addView(storageCard(idx), lpm(MATCH, WRAP, t = dp(18)))

        // Main action
        val analyzing = job is Scanner || job is DupFinder || job is MemeFinder || job is SimilarFinder
        if (analyzing) col.addView(pill(str(R.string.cancel), Pal.CARD2) { Store.job?.cancel() }, lpm(MATCH, WRAP, t = dp(16)))
        else col.addView(primary(str(if (idx == null) R.string.scan else R.string.rescan)) { startScan() }, lpm(MATCH, WRAP, t = dp(16)))
        progressTv = tv(job?.status(resources) ?: "", 13f, Pal.MUTED).apply { setPadding(dp(6), dp(8), dp(6), 0) }
        col.addView(progressTv)

        if (idx != null) {
            var alive = 0
            var bytes = 0L
            for (i in 0 until idx.count) if (idx.alive(i)) { alive++; bytes += idx.sizes[i] }
            val summary = if (Store.fromDisk) str(R.string.scanned_summary_ago, nf.format(alive), Fmt.size(bytes),
                DateUtils.getRelativeTimeSpanString(Store.scannedAt, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS))
            else str(R.string.scanned_summary, nf.format(alive), Fmt.size(bytes), "%.1f".format(Store.scanMillis / 1000.0))
            if (!analyzing) col.addView(tv(summary, 12f, Pal.MUTED).apply { setPadding(dp(6), 0, dp(6), 0) })
            if (Store.restoredNeedsRescan) col.addView(tv(str(R.string.reversed_rescan), 13f, Pal.DUST).apply { setPadding(dp(6), dp(6), dp(6), 0) })

            val ages = ageChips()
            ageScroll = ages
            keepScroll(ages, keepAgeX, 0)
            col.addView(ages, lpm(MATCH, WRAP, t = dp(14)))
            val cutoff = Categories.cutoff(AGE_DAYS[ageIdx])

            section(col, str(R.string.sec_quick))
            col.addView(dupsCard(idx, job, cutoff), lpm(MATCH, WRAP, b = dp(10)))
            col.addView(similarCard(idx, job, cutoff), lpm(MATCH, WRAP, b = dp(10)))
            col.addView(memesCard(idx, job, cutoff), lpm(MATCH, WRAP, b = dp(10)))
            val sys = SysTrashEmptier.stats(idx, cutoff)
            if (sys.first > 0) col.addView(sysTrashCard(sys, cutoff), lpm(MATCH, WRAP, b = dp(10)))

            val st = Categories.stats(idx, cutoff)
            for ((group, label) in listOf(Categories.G_WA to R.string.sec_whatsapp, Categories.G_GEN to R.string.sec_more)) {
                section(col, str(label))
                val tiles = ArrayList<View>()
                Categories.all.forEachIndexed { c, cat ->
                    if (cat.group == group && st[0][c] > 0) {
                        tiles.add(tile(cat.emoji, str(cat.title), cs(st[0][c].toInt(), st[1][c])) {
                            openList(str(cat.title), Categories.ids(idx, cat, cutoff), dups = false, memes = false)
                        })
                    }
                }
                if (tiles.isEmpty()) col.addView(tv(str(R.string.nothing_here), 14f, Pal.MUTED).apply { setPadding(dp(6), 0, 0, 0) })
                else col.addView(grid2(tiles))
            }
        }

        col.addView(dustCard(), lpm(MATCH, WRAP, t = dp(24)))

        // WhatsApp by chat
        val wa = card()
        wa.addView(tv(str(R.string.wa_note_title), 15f, bold = true))
        wa.addView(tv(str(R.string.wa_note), 13f, Pal.MUTED), lpm(MATCH, WRAP, t = dp(6)))
        val waIntent = packageManager.getLaunchIntentForPackage("com.whatsapp")
            ?: packageManager.getLaunchIntentForPackage("com.whatsapp.w4b")
        if (waIntent != null) wa.addView(pill(str(R.string.open_whatsapp), Pal.CARD2) { startActivity(waIntent) }, lpm(WRAP, WRAP, t = dp(12)))
        col.addView(wa, lpm(MATCH, WRAP, t = dp(24)))

        // Footer
        col.addView(tv(str(R.string.footer), 12f, Pal.MUTED).apply { gravity = Gravity.CENTER }, lpm(MATCH, WRAP, t = dp(24)))
        col.addView(tv(str(R.string.view_source), 12f, Pal.DUST, true).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(8))
            setOnClickListener {
                try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(SOURCE_URL))) } catch (e: Exception) { }
            }
        }, lp(MATCH, WRAP))

        val scroll = ScrollView(this).apply { addView(col); isVerticalScrollBarEnabled = false }
        homeScroll = scroll
        keepScroll(scroll, 0, keepY)
        setScreen(scroll)
        reverseBar()
        if (Store.batches == null) loadBatches()
    }

    /** Refreshes keep the scroll position (it can only be set once the content is laid out). */
    private fun keepScroll(scroll: View, x: Int, y: Int) {
        if (x > 0 || y > 0) scroll.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
            override fun onLayoutChange(v: View, l: Int, t: Int, r: Int, b: Int, ol: Int, ot: Int, orr: Int, ob: Int) {
                v.removeOnLayoutChangeListener(this)
                v.scrollTo(x, y)
            }
        })
    }

    private fun storageCard(idx: FileIndex?): View {
        val c = card()
        // Every mounted volume, like the scan and the dust: the numbers then describe the same storage.
        var total = 0L
        var avail = 0L
        for (v in volumes()) {
            try { val sf = StatFs(v); total += sf.totalBytes; avail += sf.availableBytes } catch (e: Exception) { }
        }
        val used = (total - avail).coerceAtLeast(0L)
        var freeable = 0L
        if (idx != null) {
            for (i in dupCopies(Long.MAX_VALUE)) freeable += idx.sizes[i]
            freeable += SysTrashEmptier.stats(idx, Long.MAX_VALUE).second
        }
        freeable += Store.batches?.sumOf { it.bytes } ?: 0L
        freeable = freeable.coerceAtMost(used)
        val top = hbox()
        top.addView(tv(str(R.string.storage_used, Fmt.size(used), Fmt.size(total)), 14f, bold = true), lp(0, WRAP, 1f))
        if (freeable > 0) top.addView(tv(str(R.string.storage_freeable, Fmt.size(freeable)), 13f, Pal.DUST, true))
        c.addView(top)
        val bar = StorageBar(this)
        if (total > 0) {
            bar.used = used.toFloat() / total
            bar.freeable = freeable.toFloat() / total
        }
        c.addView(bar, lpm(MATCH, WRAP, t = dp(12)))
        val free = if (freeable > 0) str(R.string.storage_free_after, Fmt.size(avail), Fmt.size(avail + freeable))
        else str(R.string.storage_free, Fmt.size(avail))
        c.addView(tv(free, 13f, Pal.MUTED), lpm(MATCH, WRAP, t = dp(8)))
        return c
    }

    private fun ageChips(): HorizontalScrollView {
        val row = hbox()
        AGE_LABELS.forEachIndexed { k, res ->
            val on = k == ageIdx
            row.addView(pill(str(res), if (on) Pal.VIOLET else Pal.CARD, if (on) Pal.BG0 else Pal.MUTED) {
                if (ageIdx != k) { ageIdx = k; showHome() }
            }.apply { isSelected = on; textSize = 13f; setPadding(dp(14), dp(8), dp(14), dp(8)) },
                lp(WRAP, WRAP).apply { marginEnd = dp(8) })
        }
        return HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(row)
        }
    }

    private fun quickHead(c: LinearLayout, emoji: String, title: String, sub: String, onReview: (() -> Unit)?) {
        val h = hbox()
        h.addView(tv(emoji, 26f), lp(dp(44), WRAP))
        val t = vbox()
        t.addView(tv(title, 16f, bold = true))
        t.addView(tv(sub, 13f, Pal.MUTED))
        h.addView(t, lp(0, WRAP, 1f))
        if (onReview != null) h.addView(pill(str(R.string.review), Pal.CARD2, onClick = onReview))
        c.addView(h)
    }

    private fun dupsCard(idx: FileIndex, job: Job?, cutoff: Long): View {
        val c = card()
        val d = Store.dups
        if (d == null) {
            quickHead(c, "👯", str(R.string.card_dups), if (job is DupFinder || job is Scanner) str(R.string.analyzing) else "–", null)
            return c
        }
        val ids = dupCopies(cutoff)
        var b = 0L
        for (i in ids) b += idx.sizes[i]
        if (ids.isEmpty()) {
            val none = if (dupCopies(Long.MAX_VALUE).isEmpty()) R.string.card_dups_none else R.string.card_dups_none_old
            quickHead(c, "👯", str(R.string.card_dups), str(none), null)
            return c
        }
        quickHead(c, "👯", str(R.string.card_dups), many(R.plurals.card_dups_sub, ids.size, Fmt.size(b))) { openDups(cutoff) }
        c.addView(hold(many(R.plurals.card_dups_hold, ids.size, Fmt.size(b)), Pal.EMBER) {
            val fresh = dupCopies(cutoff)
            if (fresh.isEmpty()) toast(str(R.string.no_copies)) else snap(idx, fresh, str(R.string.card_dups), d.survivors(idx, fresh))
        }, lpm(MATCH, WRAP, t = dp(12)))
        c.addView(tv(str(R.string.card_dups_rule), 12f, Pal.MUTED), lpm(MATCH, WRAP, t = dp(8)))
        return c
    }

    private fun similarCard(idx: FileIndex, job: Job?, cutoff: Long): View {
        val c = card()
        val s = Store.similar
        if (s == null) {
            val analyzing = job is Scanner || job is DupFinder || job is MemeFinder || job is SimilarFinder
            if (analyzing) {
                quickHead(c, "🪞", str(R.string.card_similar), str(R.string.analyzing), null)
            } else {
                quickHead(c, "🪞", str(R.string.card_similar), str(R.string.card_similar_missing), null)
                c.addView(pill(str(R.string.card_similar_run), Pal.VIOLET) {
                    if (Store.job != null) toast(str(R.string.busy))
                    else ScanService.startSimilar(this)
                }, lpm(WRAP, WRAP, t = dp(10)))
            }
            return c
        }
        val ids = similarCopies(cutoff)
        var b = 0L
        for (i in ids) b += idx.sizes[i]
        if (ids.isEmpty()) {
            quickHead(c, "🪞", str(R.string.card_similar), str(R.string.card_similar_none), null)
            return c
        }
        quickHead(c, "🪞", str(R.string.card_similar), many(R.plurals.card_similar_sub, ids.size, Fmt.size(b))) {
            openSimilar(cutoff)
        }
        return c
    }

    private fun memesCard(idx: FileIndex, job: Job?, cutoff: Long): View {
        val c = card()
        val m = Store.memes
        if (m == null) {
            val analyzing = job is Scanner || job is DupFinder || job is MemeFinder
            quickHead(c, "😂", str(R.string.card_memes), if (analyzing) str(R.string.analyzing) else "–", null)
            return c
        }
        val sureIds = Categories.ids(idx, m.sure, cutoff)
        val maybeIds = Categories.ids(idx, m.maybe, cutoff)
        var b = 0L
        for (i in sureIds) b += idx.sizes[i]
        for (i in maybeIds) b += idx.sizes[i]
        val sub = when {
            sureIds.isEmpty() && maybeIds.isEmpty() -> str(R.string.memes_none)
            sureIds.isNotEmpty() && maybeIds.isNotEmpty() ->
                str(R.string.memes_sub_both, nf.format(sureIds.size), nf.format(maybeIds.size), Fmt.size(b))
            sureIds.isNotEmpty() -> str(R.string.memes_sub_sure, nf.format(sureIds.size), Fmt.size(b))
            else -> str(R.string.memes_sub_maybe, nf.format(maybeIds.size), Fmt.size(b))
        }
        quickHead(c, "😂", str(R.string.card_memes), sub, null)
        if (sureIds.isNotEmpty() || maybeIds.isNotEmpty()) {
            val row = hbox()
            if (sureIds.isNotEmpty()) {
                row.addView(
                    pill(str(R.string.memes_sure_chip, nf.format(sureIds.size)), Pal.VIOLET) {
                        openMemes(MEMES_SURE, cutoff)
                    },
                    lp(0, WRAP, 1f).apply { if (maybeIds.isNotEmpty()) marginEnd = dp(8) }
                )
            }
            if (maybeIds.isNotEmpty()) {
                row.addView(
                    pill(str(R.string.memes_maybe_chip, nf.format(maybeIds.size)), Pal.CARD2) {
                        openMemes(MEMES_MAYBE, cutoff)
                    },
                    lp(0, WRAP, 1f)
                )
            }
            c.addView(row, lpm(MATCH, WRAP, t = dp(12)))
        }
        return c
    }

    private fun sysTrashCard(sys: Pair<Int, Long>, cutoff: Long): View {
        val c = card()
        quickHead(c, "🗑️", str(R.string.card_systrash), str(R.string.card_systrash_sub), null)
        c.addView(hold(str(R.string.card_systrash_hold, cs(sys.first, sys.second)), Pal.DANGER, permanent = true) { emptySysTrash(cutoff) },
            lpm(MATCH, WRAP, t = dp(12)))
        return c
    }

    private fun tile(emoji: String, title: String, sub: String, onClick: () -> Unit): View {
        val c = vbox().apply {
            background = ripple(rounded(Pal.CARD, dpf(20f), Pal.STROKE, dp(1)))
            setPadding(dp(14), dp(12), dp(14), dp(12))
            setOnClickListener { onClick() }
        }
        c.addView(tv(emoji, 22f))
        c.addView(tv(title, 14f, bold = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }, lpm(MATCH, WRAP, t = dp(6)))
        c.addView(tv(sub, 12f, Pal.MUTED).apply { maxLines = 1 })
        return c
    }

    private fun grid2(tiles: List<View>): View {
        val col = vbox()
        var k = 0
        while (k < tiles.size) {
            val row = hbox().apply { gravity = Gravity.TOP }
            row.addView(tiles[k], lp(0, WRAP, 1f).apply { marginEnd = dp(5) })
            if (k + 1 < tiles.size) row.addView(tiles[k + 1], lp(0, WRAP, 1f).apply { marginStart = dp(5) })
            else row.addView(View(this), lp(0, 1, 1f).apply { marginStart = dp(5) })
            col.addView(row, lpm(MATCH, WRAP, b = dp(10)))
            k += 2
        }
        return col
    }

    private fun dustCard(): View {
        val c = card()
        val list = Store.batches
        if (list == null) {
            c.addView(tv("…", 14f, Pal.MUTED))
            return c
        }
        if (list.isEmpty()) {
            quickHead(c, "✨", str(R.string.dust_title), str(R.string.dust_empty, Dust.KEEP_DAYS), null)
            return c
        }
        val n = list.sumOf { it.count }
        val b = list.sumOf { it.bytes }
        quickHead(c, "✨", str(R.string.dust_title), many(R.plurals.dust_summary, n, Fmt.size(b))) { showDust() }
        c.addView(tv(str(R.string.dust_auto, Dust.KEEP_DAYS), 12f, Pal.MUTED), lpm(MATCH, WRAP, t = dp(8)))
        c.addView(hold(str(R.string.dust_sweep_hold, Fmt.size(b)), Pal.EMBER, permanent = true) { sweepAll() }, lpm(MATCH, WRAP, t = dp(12)))
        return c
    }

    /** Fixed reverse snap bar for the latest snap still in the dust. */
    private fun reverseBar() {
        val last = Store.batches?.firstOrNull() ?: return
        val bar = hbox().apply {
            background = ripple(rounded(Pal.CARD2, dpf(22f), Pal.VIOLET, dp(1)))
            setPadding(dp(16), dp(12), dp(12), dp(12))
            elevation = dpf(10f)
            setOnClickListener { reverse(last) }
        }
        bar.addView(tv("↺", 24f, Pal.VIOLET, true), lp(dp(36), WRAP))
        val t = vbox()
        t.addView(tv(str(R.string.reverse_snap), 15f, bold = true))
        val ago = DateUtils.getRelativeTimeSpanString(last.id, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
        t.addView(tv(many(R.plurals.reverse_sub, last.count, Fmt.size(last.bytes), ago), 12f, Pal.MUTED).apply {
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        })
        bar.addView(t, lp(0, WRAP, 1f))
        bar.addView(pill(str(R.string.undo), Pal.VIOLET) { reverse(last) })
        frame.addView(bar, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM).apply { setMargins(dp(14), 0, dp(14), dp(16)) })
    }

    // ================================================================ dust history

    private fun showDust() {
        screen = DUST
        val list = Store.batches
        val col = vbox().apply { setPadding(dp(18), dp(12), dp(18), dp(40)) }
        col.addView(topBar(str(R.string.dust_history), null))
        if (list == null) {
            col.addView(tv("…", 14f, Pal.MUTED))
            loadBatches()
        } else if (list.isEmpty()) {
            col.addView(tv(str(R.string.dust_empty, Dust.KEEP_DAYS), 14f, Pal.MUTED), lpm(MATCH, WRAP, t = dp(12)))
        } else {
            col.addView(hold(str(R.string.dust_sweep_hold, Fmt.size(list.sumOf { it.bytes })), Pal.EMBER, permanent = true) { sweepAll() },
                lpm(MATCH, WRAP, t = dp(8), b = dp(6)))
            col.addView(tv(str(R.string.dust_auto, Dust.KEEP_DAYS), 12f, Pal.MUTED).apply { setPadding(dp(4), 0, 0, dp(8)) })
            for (b in list) {
                val c = card().apply {
                    background = ripple(rounded(Pal.CARD, dpf(22f), Pal.STROKE, dp(1)))
                    setOnClickListener { openDustBatch(b) }
                }
                val h = hbox()
                val t = vbox()
                val title = when {
                    b.label.isNotEmpty() -> b.label
                    else -> str(R.string.app_name)
                }
                t.addView(tv(title, 15f, bold = true))
                val whenTxt = " · " + DateUtils.getRelativeTimeSpanString(b.id, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
                t.addView(tv(many(R.plurals.batch_line, b.count, Fmt.size(b.bytes)) + whenTxt, 12f, Pal.MUTED))
                t.addView(tv(str(R.string.dust_batch_hint), 11f, Pal.DUST), lpm(WRAP, WRAP, t = dp(3)))
                h.addView(t, lp(0, WRAP, 1f).apply { marginEnd = dp(10) })
                h.addView(pill("↺ " + str(R.string.bring_back), Pal.VIOLET) { reverse(b) })
                c.addView(h)
                col.addView(c, lpm(MATCH, WRAP, t = dp(10)))
            }
        }
        setScreen(ScrollView(this).apply { addView(col) })
    }

    private fun openDustBatch(batch: SnapBatch) {
        dustBatch = batch
        dustItems = null
        showDustBatch(batch)
    }

    private fun showDustBatch(batch: SnapBatch) {
        screen = DUST_BATCH
        val title = batch.label.ifEmpty { str(R.string.app_name) }
        val items = dustItems
        val rootBox = vbox().apply { setPadding(0, dp(12), 0, 0) }
        val whenTxt = " · " + DateUtils.getRelativeTimeSpanString(batch.id, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
        val count = items?.size ?: batch.count
        val bytes = items?.sumOf { it.size } ?: batch.bytes
        val sub = tv(many(R.plurals.batch_line, count, Fmt.size(bytes)) + whenTxt, 12f, Pal.MUTED)
        val top = hbox().apply { setPadding(dp(18), dp(6), dp(18), dp(6)) }
        top.addView(tv("‹", 34f).apply {
            contentDescription = str(R.string.back)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(16), dp(4))
            minWidth = dp(48)
            minHeight = dp(48)
            setOnClickListener { showDust() }
        })
        val titleCol = vbox()
        titleCol.addView(tv(title, 21f, bold = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
        titleCol.addView(sub)
        top.addView(titleCol, lp(0, WRAP, 1f))
        rootBox.addView(top)

        if (items == null) {
            rootBox.addView(tv("…", 15f, Pal.MUTED).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(40), 0, 0)
            }, lp(MATCH, 0, 1f))
            if (!loadingDustItems) {
                loadingDustItems = true
                val vols = volumes()
                val targetId = batch.id
                Thread {
                    val loaded = try { Dust.items(vols, batch) } catch (_: Exception) { emptyList() }
                    onMain {
                        loadingDustItems = false
                        if (dustBatch?.id == targetId) {
                            dustItems = loaded
                            if (screen == DUST_BATCH) showDustBatch(batch)
                        }
                    }
                }.start()
            }
        } else if (items.isEmpty()) {
            rootBox.addView(tv(str(R.string.dust_empty_batch), 15f, Pal.MUTED).apply {
                gravity = Gravity.CENTER
                setPadding(dp(24), dp(40), dp(24), 0)
            }, lp(MATCH, 0, 1f))
        } else {
            if (items.size > 1) {
                val actions = hbox().apply { setPadding(dp(18), dp(4), dp(18), dp(10)) }
                actions.addView(pill("↺ " + str(R.string.dust_restore_all), Pal.VIOLET) { reverse(batch) })
                rootBox.addView(actions)
            }
            val lv = ListView(this).apply {
                divider = null
                setPadding(0, 0, 0, dp(24))
                clipToPadding = false
            }
            lv.adapter = object : BaseAdapter() {
                override fun getCount() = items.size
                override fun getItem(pos: Int): Any = items[pos]
                override fun getItemId(pos: Int) = pos.toLong()
                override fun getView(pos: Int, convertView: View?, parent: ViewGroup?): View {
                    val item = items[pos]
                    val row = hbox().apply {
                        setPadding(dp(16), dp(8), dp(16), dp(8))
                        background = ripple(rounded(0, 0f))
                        setOnClickListener {
                            previewFile(
                                path = item.storedPath,
                                name = item.name,
                                dir = item.dir,
                                flags = item.flags,
                                size = item.size,
                                mtime = item.mtime,
                                onRestore = { reverse(batch, setOf(item.storedPath)) }
                            )
                        }
                    }
                    val box = FrameLayout(this@MainActivity).apply {
                        background = rounded(Pal.CARD, dpf(12f))
                        clipToOutline = true
                    }
                    val thumb = ImageView(this@MainActivity).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
                    val ext = tv("", 11f, Pal.MUTED, true).apply { gravity = Gravity.CENTER }
                    box.addView(thumb, FrameLayout.LayoutParams(MATCH, MATCH))
                    box.addView(ext, FrameLayout.LayoutParams(MATCH, MATCH))
                    if (F.isVisual(item.flags)) {
                        thumbs.load(thumb, item.storedPath, item.mtime, F.kind(item.flags))
                    } else {
                        val dot = item.name.lastIndexOf('.')
                        ext.text = if (dot >= 0) item.name.substring(dot + 1).take(4).uppercase() else "?"
                    }
                    row.addView(box, lp(dp(52), dp(52)).apply { marginEnd = dp(12) })
                    val texts = vbox()
                    texts.addView(tv(item.name, 14f).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE })
                    texts.addView(tv("${Fmt.size(item.size)} · ${Fmt.shortDir(item.dir)}", 12f, Pal.MUTED).apply {
                        maxLines = 1; ellipsize = TextUtils.TruncateAt.END
                    })
                    row.addView(texts, lp(0, WRAP, 1f).apply { marginEnd = dp(8) })
                    row.addView(pill("↺", Pal.VIOLET) {
                        reverse(batch, setOf(item.storedPath))
                    }.apply {
                        contentDescription = str(R.string.bring_back)
                        setPadding(dp(12), dp(8), dp(12), dp(8))
                    })
                    return row
                }
            }
            rootBox.addView(lv, lp(MATCH, 0, 1f))
        }
        setScreen(rootBox)
    }

    // ================================================================ settings

    private fun showSettings() {
        screen = SETTINGS
        val col = vbox().apply { setPadding(dp(18), dp(12), dp(18), dp(40)) }
        col.addView(topBar(str(R.string.settings_title), null))

        // Language selector card
        val langCard = card()
        langCard.addView(tv(str(R.string.settings_language), 16f, bold = true))
        langCard.addView(tv(str(R.string.settings_language_desc), 13f, Pal.MUTED), lpm(MATCH, WRAP, t = dp(4), b = dp(12)))
        val current = Lang.current(this)
        val options = listOf(
            Lang.SYSTEM to str(R.string.lang_system),
            Lang.EN to str(R.string.lang_en),
            Lang.ES to str(R.string.lang_es),
        )
        options.forEachIndexed { idx, (tag, label) ->
            val selected = current == tag
            val row = hbox().apply {
                setPadding(dp(14), dp(13), dp(14), dp(13))
                background = ripple(
                    rounded(
                        if (selected) Pal.VIOLET else Pal.CARD2,
                        dpf(14f),
                        if (selected) Pal.VIOLET else Pal.STROKE,
                        dp(1)
                    )
                )
                isSelected = selected
                setOnClickListener {
                    if (Lang.apply(this@MainActivity, tag)) recreate()
                }
            }
            row.addView(tv(label, 15f, if (selected) Pal.BG0 else Pal.TEXT, selected), lp(0, WRAP, 1f))
            if (selected) row.addView(tv("✓", 16f, Pal.BG0, true))
            langCard.addView(row, lpm(MATCH, WRAP, t = if (idx == 0) 0 else dp(8)))
        }
        col.addView(langCard, lpm(MATCH, WRAP, t = dp(12)))

        // About card
        val about = card()
        about.addView(tv(str(R.string.settings_about), 16f, bold = true))
        val versionName = try {
            packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
        } catch (_: Exception) { "" }
        if (versionName.isNotEmpty()) {
            about.addView(tv(str(R.string.settings_version, versionName), 13f, Pal.MUTED), lpm(MATCH, WRAP, t = dp(6)))
        }
        about.addView(tv(str(R.string.footer), 13f, Pal.MUTED), lpm(MATCH, WRAP, t = dp(4)))
        about.addView(pill(str(R.string.view_source), Pal.CARD2) {
            try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(SOURCE_URL))) } catch (_: Exception) { }
        }, lpm(WRAP, WRAP, t = dp(12)))
        col.addView(about, lpm(MATCH, WRAP, t = dp(14)))

        setScreen(ScrollView(this).apply { addView(col) })
    }

    private fun topBar(title: String, sub: TextView?): View {
        val top = hbox().apply { setPadding(0, dp(6), 0, dp(6)) }
        top.addView(tv("‹", 34f).apply {
            contentDescription = str(R.string.back)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(16), dp(4))
            minWidth = dp(48)
            minHeight = dp(48)
            setOnClickListener { showHome() }
        })
        val t = vbox()
        t.addView(tv(title, 21f, bold = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
        if (sub != null) t.addView(sub)
        top.addView(t, lp(0, WRAP, 1f))
        return top
    }

    // ================================================================ lists

    /**
     * Copies to snap older than [cutoff]: all but the original of each group whose original is still in the index.
     * Memory only (this runs on every home redraw): that the original is really still on disk
     * is checked off the main thread, right before each copy moves (DupResult.survivorCheck).
     */
    private fun dupCopies(cutoff: Long): IntArray {
        val d = Store.dups ?: return IntArray(0)
        val idx = Store.index ?: return IntArray(0)
        val out = ArrayList<Int>()
        for (g in 0 until d.groups) {
            var keptOne = false
            for (k in d.starts[g] until d.starts[g + 1]) {
                val i = d.order[k]
                if (!idx.alive(i)) continue
                if (!keptOne) { keptOne = true; continue }
                if (idx.mtimes[i] < cutoff) out.add(i)
            }
        }
        return out.toIntArray()
    }

    /**
     * Members of the groups that still have at least two copies (a lone original isn't a
     * duplicate), one of them older than the list's age filter.
     */
    private fun dupListIds(): IntArray {
        val d = Store.dups ?: return IntArray(0)
        val idx = Store.index ?: return IntArray(0)
        val out = ArrayList<Int>()
        for (g in 0 until d.groups) {
            var alive = 0
            for (k in d.starts[g] until d.starts[g + 1]) if (idx.alive(d.order[k])) alive++
            if (alive < 2) continue
            if ((d.starts[g] + 1 until d.starts[g + 1]).none { idx.alive(d.order[it]) && idx.mtimes[d.order[it]] < dupCutoff }) continue
            for (k in d.starts[g] until d.starts[g + 1]) {
                val i = d.order[k]
                if (idx.alive(i)) out.add(i)
            }
        }
        return out.toIntArray()
    }

    private fun similarCopies(cutoff: Long): IntArray {
        val s = Store.similar ?: return IntArray(0)
        val idx = Store.index ?: return IntArray(0)
        val out = ArrayList<Int>()
        for (g in 0 until s.groups) {
            var keptOne = false
            for (k in s.starts[g] until s.starts[g + 1]) {
                val i = s.order[k]
                if (!idx.alive(i)) continue
                if (!keptOne) { keptOne = true; continue }
                if (idx.mtimes[i] < cutoff) out.add(i)
            }
        }
        return out.toIntArray()
    }

    private fun similarListIds(): IntArray {
        val s = Store.similar ?: return IntArray(0)
        val idx = Store.index ?: return IntArray(0)
        val out = ArrayList<Int>()
        for (g in 0 until s.groups) {
            var alive = 0
            for (k in s.starts[g] until s.starts[g + 1]) if (idx.alive(s.order[k])) alive++
            if (alive < 2) continue
            if ((s.starts[g] until s.starts[g + 1]).none { idx.alive(s.order[it]) && idx.mtimes[s.order[it]] < similarCutoff }) continue
            for (k in s.starts[g] until s.starts[g + 1]) {
                val i = s.order[k]
                if (idx.alive(i)) out.add(i)
            }
        }
        return out.toIntArray()
    }

    private fun openSimilar(cutoff: Long) {
        if (Store.similar == null || Store.index == null) return
        listIndex = Store.index
        listTitle = str(R.string.card_similar)
        dupMode = false
        similarMode = true
        similarCutoff = cutoff
        memesMode = false
        gridMode = false
        sortMode = SORT_SIZE_DESC
        listIds = similarListIds()
        selected.clear()
        showList()
    }

    private fun openDups(cutoff: Long) {
        if (Store.dups == null || Store.index == null) return
        listIndex = Store.index
        listTitle = str(R.string.card_dups)
        dupMode = true
        similarMode = false
        dupCutoff = cutoff
        memesMode = false
        gridMode = false
        sortMode = SORT_SIZE_DESC
        listIds = dupListIds()
        selected.clear()
        for (i in dupCopies(cutoff)) selected.set(i)
        showList()
    }

    private fun openMemes(tier: Int, cutoff: Long) {
        val idx = Store.index ?: return
        val m = Store.memes ?: return
        listIndex = idx
        listTitle = str(R.string.card_memes)
        dupMode = false
        similarMode = false
        memesMode = true
        memeTier = tier
        memesCutoff = cutoff
        sortMode = SORT_SIZE_DESC
        selected.clear()
        val raw = Categories.ids(idx, if (tier == MEMES_SURE) m.sure else m.maybe, cutoff)
        listIds = sortList(idx, raw, sortMode)
        gridMode = true
        showList()
    }

    private fun openList(title: String, ids: IntArray, dups: Boolean, memes: Boolean) {
        val idx = Store.index ?: return
        listIndex = idx
        listTitle = title
        dupMode = dups
        similarMode = false
        memesMode = memes
        sortMode = SORT_SIZE_DESC
        selected.clear()
        listIds = sortIds(ids, true) { idx.sizes[it] }
        var visual = 0
        for (i in listIds) if (F.isVisual(idx.flags[i])) visual++
        gridMode = listIds.isNotEmpty() && visual * 10 >= listIds.size * 8
        showList()
    }

    private fun showList() {
        val idx = listIndex ?: return showHome()
        screen = LIST
        val root = vbox().apply { setPadding(0, dp(12), 0, 0) }
        selInfo = tv("", 13f, Pal.MUTED)
        root.addView(topBar(listTitle, selInfo).apply { setPadding(dp(18), dp(6), dp(18), dp(6)) })

        if (memesMode) {
            val m = Store.memes
            if (m != null) {
                val sureCount = Categories.ids(idx, m.sure, memesCutoff).size
                val maybeCount = Categories.ids(idx, m.maybe, memesCutoff).size
                val tierRow = hbox().apply { setPadding(dp(16), 0, dp(16), dp(8)) }
                val onSure = memeTier == MEMES_SURE
                tierRow.addView(
                    pill(
                        str(R.string.memes_sure_chip, nf.format(sureCount)),
                        if (onSure) Pal.VIOLET else Pal.CARD,
                        if (onSure) Pal.BG0 else Pal.MUTED
                    ) {
                        if (memeTier != MEMES_SURE) openMemes(MEMES_SURE, memesCutoff)
                    }.apply { isSelected = onSure; textSize = 13f; setPadding(dp(14), dp(8), dp(14), dp(8)) },
                    lp(WRAP, WRAP).apply { marginEnd = dp(8) }
                )
                val onMaybe = memeTier == MEMES_MAYBE
                tierRow.addView(
                    pill(
                        str(R.string.memes_maybe_chip, nf.format(maybeCount)),
                        if (onMaybe) Pal.VIOLET else Pal.CARD,
                        if (onMaybe) Pal.BG0 else Pal.MUTED
                    ) {
                        if (memeTier != MEMES_MAYBE) openMemes(MEMES_MAYBE, memesCutoff)
                    }.apply { isSelected = onMaybe; textSize = 13f; setPadding(dp(14), dp(8), dp(14), dp(8)) },
                    lp(WRAP, WRAP)
                )
                root.addView(tierRow)
            }
        }

        val tip = when {
            dupMode -> R.string.tip_dups
            similarMode -> R.string.tip_similar
            memesMode && memeTier == MEMES_SURE -> R.string.tip_memes_sure
            memesMode -> R.string.tip_memes_maybe
            else -> R.string.tip_default
        }
        root.addView(tv(str(tip), 12f, Pal.MUTED).apply { setPadding(dp(20), 0, dp(20), dp(8)) })

        val chips = hbox().apply { setPadding(dp(16), 0, dp(16), dp(10)) }
        chips.addView(pill(str(R.string.sel_all), Pal.CARD) { selectAll(true) }, lp(WRAP, WRAP).apply { marginEnd = dp(8) })
        chips.addView(pill(str(R.string.sel_none), Pal.CARD) { selectAll(false) }, lp(WRAP, WRAP).apply { marginEnd = dp(8) })
        if (!dupMode && !similarMode) {
            lateinit var sortChip: View
            sortChip = pill(str(R.string.sort_label, str(SORT_LABELS[sortMode])), Pal.CARD) { pickSort(sortChip) }
            chips.addView(sortChip)
        }
        root.addView(chips)

        warnTv = tv("", 12f, Pal.DANGER, true).apply { setPadding(dp(20), 0, dp(20), dp(6)); visibility = View.GONE }
        root.addView(warnTv)

        var files: AbsListView? = null
        if (listIds.isEmpty()) {
            root.addView(tv(str(R.string.nothing_here), 15f, Pal.MUTED).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(40), 0, 0)
            }, lp(MATCH, 0, 1f))
        } else {
            val lv: AbsListView = if (gridMode) GridView(this).apply {
                numColumns = 3
                horizontalSpacing = dp(3)
                verticalSpacing = dp(3)
                stretchMode = GridView.STRETCH_COLUMN_WIDTH
                setPadding(dp(3), 0, dp(3), dp(90))
                clipToPadding = false
            } else ListView(this).apply {
                divider = null
                setPadding(0, 0, 0, dp(90))
                clipToPadding = false
            }
            // No fast scroller: it takes every tap near the right edge, where the checks are.
            lv.selector = focusRing()
            lv.isDrawSelectorOnTop = true
            val ad = FileAdapter(idx)
            adapter = ad
            lv.adapter = ad
            lv.setOnItemClickListener { _, view, pos, _ ->
                val i = listIds[pos]
                if (selected.get(i)) selected.clear(i) else selected.set(i)
                (view.tag as? Holder)?.bindCheck(selected.get(i))
                updateSelInfo()
            }
            lv.setOnItemLongClickListener { _, _, pos, _ -> preview(listIds[pos]); true }
            root.addView(lv, lp(MATCH, 0, 1f))
            files = lv
        }

        val content = FrameLayout(this)
        content.addView(root, FrameLayout.LayoutParams(MATCH, MATCH))
        val btn = hold("", Pal.EMBER) {
            val ids = selectedIds()
            val d = Store.dups
            if (ids.isNotEmpty()) snap(idx, ids, listTitle, if (dupMode && d != null) d.survivors(idx, ids) else null)
        }
        snapBtn = btn
        content.addView(btn, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM).apply { setMargins(dp(16), 0, dp(16), dp(16)) })
        btn.elevation = dpf(10f)
        // The last row scrolls clear of the button, which grows with the font size.
        files?.let { lv ->
            btn.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
                val room = bottom - top + dp(34)
                if (lv.paddingBottom != room) lv.post { lv.setPadding(lv.paddingLeft, 0, lv.paddingRight, room) }
            }
        }
        setScreen(content)
        updateSelInfo()
    }

    /** Shows which row a keyboard is on, and nothing for touches. */
    private fun focusRing() = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_pressed), rounded(0, 0f))
        addState(intArrayOf(android.R.attr.state_focused), rounded(0, dpf(6f), Pal.TEXT, dp(2)))
        addState(intArrayOf(), rounded(0, 0f))
    }

    private fun selectedIds(): IntArray {
        val out = IntArray(selected.cardinality())
        var k = 0
        var i = selected.nextSetBit(0)
        while (i >= 0 && k < out.size) { out[k++] = i; i = selected.nextSetBit(i + 1) }
        return out
    }

    private fun selectAll(on: Boolean) {
        selected.clear()
        if (on) for (i in listIds) selected.set(i)
        adapter?.notifyDataSetChanged()
        updateSelInfo()
    }

    /** Sorts a list of file ids for the list screen. Number keys use the packed sort; names compare once each. */
    private fun sortList(idx: FileIndex, ids: IntArray, mode: Int): IntArray = when (mode) {
        SORT_SIZE_ASC -> sortIds(ids, false) { idx.sizes[it] }
        SORT_DATE_NEW -> sortIds(ids, true) { idx.mtimes[it] / 1000 }
        SORT_DATE_OLD -> sortIds(ids, false) { idx.mtimes[it] / 1000 }
        SORT_NAME, SORT_TYPE -> {
            val col = java.text.Collator.getInstance().apply { strength = java.text.Collator.PRIMARY }
            val keys = arrayOfNulls<java.text.CollationKey>(ids.size)
            val ext = arrayOfNulls<String>(ids.size)
            for (k in ids.indices) {
                val n = idx.name(ids[k])
                if (mode == SORT_NAME) keys[k] = col.getCollationKey(n)
                if (mode == SORT_TYPE) ext[k] = n.substringAfterLast('.', "").lowercase()
            }
            val order = (ids.indices).toMutableList()
            if (mode == SORT_NAME) order.sortWith { a, b -> keys[a]!!.compareTo(keys[b]!!) }
            else order.sortWith(compareBy<Int>({ F.kind(idx.flags[ids[it]]) }, { ext[it] }).thenByDescending { idx.sizes[ids[it]] })
            IntArray(ids.size) { ids[order[it]] }
        }
        else -> sortIds(ids, true) { idx.sizes[it] }
    }

    private fun pickSort(anchor: View) {
        val menu = PopupMenu(this, anchor)
        SORT_LABELS.forEachIndexed { k, res -> menu.menu.add(0, k, k, str(res)) }
        menu.setOnMenuItemClickListener { item ->
            val idx = listIndex
            // The list may have closed under the menu, if a scan ended
            if (screen == LIST && idx != null && item.itemId != sortMode) {
                sortMode = item.itemId
                listIds = sortList(idx, listIds, sortMode)
                showList()
            }
            true
        }
        menu.show()
    }

    private fun updateSelInfo() {
        val idx = listIndex ?: return
        var n = 0
        var b = 0L
        var i = selected.nextSetBit(0)
        while (i >= 0) { n++; b += idx.sizes[i]; i = selected.nextSetBit(i + 1) }
        selInfo?.text = str(R.string.sel_info, nf.format(n), nf.format(listIds.size), Fmt.size(b))
        snapBtn?.apply {
            armed = n > 0
            label = if (n > 0) str(R.string.snap_hold, nf.format(n), Fmt.size(b)) else str(R.string.snap_hold_none)
        }
        // Warn if every copy of some duplicate group is selected
        val d = Store.dups
        val w = warnTv ?: return
        if (dupMode && d != null) {
            val members = IntArray(d.groups)
            val marked = IntArray(d.groups)
            for (x in listIds) {
                val g = d.groupOf[x]
                if (g >= 0) { members[g]++; if (selected.get(x)) marked[g]++ }
            }
            var all = 0
            for (g in 0 until d.groups) if (members[g] > 0 && members[g] == marked[g]) all++
            w.visibility = if (all > 0) View.VISIBLE else View.GONE
            if (all > 0) w.text = many(R.plurals.warn_full_groups, all)
        } else w.visibility = View.GONE
    }

    // ================================================================ preview

    private fun openExternal(path: String, kind: Int) {
        val file = File(path)
        Thread {
            if (!file.isFile) {
                onMain { toast(str(R.string.file_missing)) }
                return@Thread
            }
            val resolved = FileShareProvider.resolveOpenUri(applicationContext, file, kind)
            onMain {
                if (resolved == null) { toast(str(R.string.cant_open)); return@onMain }
                val (uri, mime) = resolved
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, mime)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                try { startActivity(intent) }
                catch (_: Exception) { toast(str(R.string.cant_open)) }
            }
        }.start()
    }

    private fun detailRow(label: String, value: String): View = hbox().apply {
        gravity = Gravity.TOP
        setPadding(0, dp(3), 0, dp(3))
        addView(tv(label, 12f, Pal.MUTED).apply {
            setPadding(0, 0, dp(10), 0)
        }, lp(dp(112), WRAP))
        addView(tv(value, 12f, Pal.TEXT).apply {
            setTextIsSelectable(true)
        }, lp(0, WRAP, 1f))
    }

    private fun populateDetails(container: LinearLayout, kind: Int, dir: String, d: FileDetails) {
        container.removeAllViews()
        container.addView(tv(str(R.string.details_title), 12f, Pal.MUTED, true).apply {
            setPadding(0, 0, 0, dp(4))
        })
        if (kind == F.K_IMAGE || kind == F.K_GIF) {
            d.exifOriginal?.let { container.addView(detailRow(str(R.string.details_exif_original), it.format())) }
            d.exifDigitized?.let { container.addView(detailRow(str(R.string.details_exif_digitized), it.format())) }
            d.exifModified?.let { container.addView(detailRow(str(R.string.details_exif_modified), it.format())) }
            if (d.exifChecked && !d.hasExifDates) {
                container.addView(tv(str(R.string.details_exif_none), 12f, Pal.MUTED).apply {
                    setPadding(0, dp(2), 0, dp(4))
                })
            }
            d.camera?.let { container.addView(detailRow(str(R.string.details_camera), it)) }
        }
        if (kind == F.K_VIDEO || kind == F.K_AUDIO) {
            if (d.durationMs > 0L) container.addView(detailRow(str(R.string.details_duration), formatDuration(d.durationMs)))
            d.mediaDate?.let { container.addView(detailRow(str(R.string.details_media_date), it.format())) }
            d.mediaTitle?.let { container.addView(detailRow(str(R.string.details_media_title), it)) }
            d.mediaArtist?.let { container.addView(detailRow(str(R.string.details_media_artist), it)) }
            d.mediaAlbum?.let { container.addView(detailRow(str(R.string.details_media_album), it)) }
        }
        if (d.width > 0 && d.height > 0) {
            container.addView(detailRow(str(R.string.details_dimensions), "${nf.format(d.width)} × ${nf.format(d.height)} px"))
        }
        d.fileCreatedMs?.let { container.addView(detailRow(str(R.string.details_file_created), Fmt.dateTime(it))) }
        d.fileModifiedMs?.let { container.addView(detailRow(str(R.string.details_file_modified), Fmt.dateTime(it))) }
        container.addView(detailRow(str(R.string.details_size), str(R.string.details_size_bytes, Fmt.size(d.sizeBytes), nf.format(d.sizeBytes))))
        container.addView(detailRow(str(R.string.details_type), d.mimeType))
        container.addView(detailRow(str(R.string.details_folder), dir))
    }

    private fun preview(i: Int) {
        val idx = listIndex ?: return
        previewFile(idx.path(i), idx.name(i), idx.dir(i), idx.flags[i], idx.sizes[i], idx.mtimes[i])
    }

    private fun previewFile(
        path: String,
        name: String,
        dir: String,
        flags: Int,
        size: Long,
        mtime: Long,
        onRestore: (() -> Unit)? = null,
    ) {
        val kind = F.kind(flags)
        val visual = F.isVisual(flags)

        val box = vbox().apply { setPadding(dp(18), dp(18), dp(18), dp(8)) }
        val iv = ImageView(this).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            maxHeight = dp(340)
            if (visual) {
                contentDescription = str(R.string.open_gallery)
                isClickable = true
                setOnClickListener { openExternal(path, kind) }
            }
        }
        box.addView(iv, lp(MATCH, WRAP))

        // Video stills strip (populated progressively when previewing a video)
        val stillsLabel = tv(str(R.string.video_stills_loading), 12f, Pal.MUTED, true).apply {
            setPadding(0, dp(10), 0, dp(6))
            visibility = if (kind == F.K_VIDEO) View.VISIBLE else View.GONE
        }
        val stillsRow = hbox()
        val stillsScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            addView(stillsRow)
        }
        if (kind == F.K_VIDEO) {
            box.addView(stillsLabel)
            box.addView(stillsScroll, lp(MATCH, WRAP))
        }

        // File name and concise subtitle
        box.addView(tv(name, 15f, Pal.TEXT, true).apply {
            setPadding(0, dp(12), 0, 0)
            setTextIsSelectable(true)
        })
        box.addView(tv("${Fmt.size(size)} · ${Fmt.shortDir(dir)}", 12f, Pal.MUTED).apply {
            setPadding(0, dp(2), 0, dp(10))
            setTextIsSelectable(true)
        })

        // Detailed metadata card (EXIF / media / filesystem dates)
        val detailsCard = vbox().apply {
            background = rounded(Pal.BG1, dpf(14f), Pal.STROKE, dp(1))
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        populateDetails(
            detailsCard, kind, dir,
            FileDetails(
                sizeBytes = size,
                fileCreatedMs = null,
                fileModifiedMs = mtime.takeIf { it > 0L },
                mimeType = mimeTypeFor(name, kind)
            )
        )
        box.addView(detailsCard, lp(MATCH, WRAP))

        val scroll = ScrollView(this).apply { addView(box); background = rounded(Pal.CARD, dpf(24f)) }

        var player: MediaPlayer? = null
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val openLabel = str(if (visual) R.string.open_gallery else R.string.open_file)
        val builder = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setView(scroll)
            .setPositiveButton(str(R.string.close), null)
        when {
            onRestore != null -> {
                builder.setNeutralButton(openLabel, null)
                builder.setNegativeButton(str(R.string.bring_back)) { _, _ -> onRestore() }
            }
            kind == F.K_AUDIO -> {
                builder.setNeutralButton(str(R.string.play), null)
                builder.setNegativeButton(openLabel, null)
            }
            else -> builder.setNeutralButton(openLabel, null)
        }
        val dialog = builder.create()
        dialog.setOnDismissListener {
            cancelled.set(true)
            player?.release(); player = null
            if (previewDialog === dialog) previewDialog = null
        }
        previewDialog?.dismiss()
        previewDialog = dialog
        dialog.show()

        // Override click listeners so opening an external app keeps the preview dialog underneath.
        val openBtn = dialog.getButton(if (onRestore == null && kind == F.K_AUDIO) AlertDialog.BUTTON_NEGATIVE else AlertDialog.BUTTON_NEUTRAL)
        openBtn?.setOnClickListener { openExternal(path, kind) }

        if (kind == F.K_AUDIO && onRestore == null) {
            val b = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
            // Only touch the player that is current: a released one may still deliver a late callback.
            fun stopped(mp: MediaPlayer, failed: Boolean) {
                if (player !== mp) return
                player = null
                mp.release()
                b.text = str(R.string.play)
                if (failed) toast(str(R.string.cant_play))
            }
            b.setOnClickListener {
                val p = player
                if (p != null) {
                    player = null; p.release(); b.text = str(R.string.play)
                    return@setOnClickListener
                }
                val mp = MediaPlayer()
                player = mp
                b.text = str(R.string.stop)
                mp.setOnPreparedListener { if (player === mp && dialog.isShowing) mp.start() }
                mp.setOnCompletionListener { stopped(mp, false) }
                mp.setOnErrorListener { _, _, _ -> stopped(mp, true); true }
                try {
                    mp.setDataSource(path)
                    mp.prepareAsync()   // never blocks the main thread on slow storage
                } catch (e: Exception) { stopped(mp, true) }
            }
        }

        // Load detailed filesystem, EXIF, and media metadata off the main thread.
        val dupIdx = if (onRestore == null) listIndex else null
        val dupRes = if (onRestore == null) Store.dups else null
        Thread {
            val details = readFileDetails(path, name, kind, size, mtime)
            val dupStatus = if (dupIdx != null && dupRes != null) {
                val match = (0 until dupIdx.count).firstOrNull { dupIdx.path(it) == path }
                if (match != null) {
                    val g = if (match < dupRes.groupOf.size) dupRes.groupOf[match] else -1
                    if (g >= 0) {
                        if (dupRes.keep.get(match)) str(R.string.dup_status_original, g + 1)
                        else str(R.string.dup_status_copy, g + 1)
                    } else null
                } else null
            } else null
            onMain {
                if (!cancelled.get() && dialog.isShowing) {
                    populateDetails(detailsCard, kind, dir, details)
                    if (dupStatus != null) detailsCard.addView(detailRow(str(R.string.card_dups), dupStatus))
                }
            }
        }.start()

        if (kind == F.K_VIDEO) {
            val mainMax = minOf(resources.displayMetrics.widthPixels, 720)
            val stillCards = ArrayList<FrameLayout>()
            var selectedStill = -1
            fun selectStill(pos: Int, still: VideoStill) {
                if (selectedStill in stillCards.indices) {
                    stillCards[selectedStill].foreground = null
                }
                selectedStill = pos
                stillCards[pos].foreground = rounded(0, dpf(8f), Pal.DUST, dp(2))
                iv.setImageBitmap(still.bitmap)
            }
            Thread {
                var gotAny = false
                loadVideoStills(
                    path = path,
                    count = 5,
                    maxDim = mainMax,
                    cancelled = { cancelled.get() }
                ) { still ->
                    gotAny = true
                    onMain {
                        if (cancelled.get() || !dialog.isShowing) return@onMain
                        val pos = stillCards.size
                        val card = FrameLayout(this).apply {
                            background = rounded(Pal.BG1, dpf(8f))
                            clipToOutline = true
                        }
                        val thumbIv = ImageView(this).apply {
                            scaleType = ImageView.ScaleType.CENTER_CROP
                            setImageBitmap(still.bitmap)
                        }
                        card.addView(thumbIv, FrameLayout.LayoutParams(MATCH, MATCH))
                        val timeTv = tv(formatDuration(still.timeMs), 10f, Pal.TEXT, true).apply {
                            setPadding(dp(5), dp(1), dp(5), dp(2))
                            background = rounded(0x99000000.toInt(), dpf(4f))
                        }
                        card.addView(timeTv, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.BOTTOM or Gravity.END).apply {
                            setMargins(0, 0, dp(3), dp(3))
                        })
                        card.contentDescription = formatDuration(still.timeMs)
                        card.setOnClickListener { selectStill(pos, still) }
                        stillCards.add(card)
                        stillsRow.addView(card, lp(dp(84), dp(56)).apply { marginEnd = dp(6) })
                        if (pos == 0) {
                            stillsLabel.text = str(R.string.video_stills)
                            stillsScroll.visibility = View.VISIBLE
                            selectStill(0, still)
                        }
                    }
                }
                if (!gotAny) {
                    onMain {
                        if (!cancelled.get() && dialog.isShowing) stillsLabel.visibility = View.GONE
                    }
                }
            }.start()
        } else if (visual) {
            val max = resources.displayMetrics.widthPixels
            Thread {
                val bmp = thumbnail(path, kind, max)
                if (bmp != null) onMain { if (!cancelled.get() && dialog.isShowing) iv.setImageBitmap(bmp) }
            }.start()
        }
    }

    // ================================================================ adapter (list and grid)

    private inner class Holder(val grid: Boolean) {
        val root: ViewGroup
        val thumb = ImageView(this@MainActivity).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        val ext = tv("", 11f, Pal.MUTED, true).apply { gravity = Gravity.CENTER }
        val check = tv("", 13f, Pal.BG0, true).apply { gravity = Gravity.CENTER }
        val name = tv("", 14f).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE }
        val meta = tv("", 12f, Pal.MUTED).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        val badge = tv("", 11f, Pal.MUTED, true)
        private val shade = View(this@MainActivity)

        init {
            if (grid) {
                val sq = SquareFrame(this@MainActivity)
                sq.background = rounded(Pal.CARD, dpf(6f))
                sq.clipToOutline = true
                sq.addView(thumb, FrameLayout.LayoutParams(MATCH, MATCH))
                sq.addView(ext, FrameLayout.LayoutParams(MATCH, MATCH))
                sq.addView(shade, FrameLayout.LayoutParams(MATCH, MATCH))
                meta.setTextColor(Pal.TEXT)
                meta.textSize = 11f
                meta.setShadowLayer(4f, 0f, 1f, 0xCC000000.toInt())
                meta.setPadding(dp(6), 0, dp(6), dp(4))
                sq.addView(meta, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM))
                sq.addView(check, FrameLayout.LayoutParams(dp(24), dp(24), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(6), dp(6), 0) })
                root = sq
            } else {
                val row = hbox().apply { setPadding(dp(16), dp(8), dp(16), dp(8)) }
                val box = FrameLayout(this@MainActivity).apply {
                    background = rounded(Pal.CARD, dpf(12f))
                    clipToOutline = true
                }
                box.addView(thumb, FrameLayout.LayoutParams(MATCH, MATCH))
                box.addView(ext, FrameLayout.LayoutParams(MATCH, MATCH))
                box.addView(shade, FrameLayout.LayoutParams(MATCH, MATCH))
                row.addView(box, lp(dp(56), dp(56)).apply { marginEnd = dp(12) })
                val texts = vbox()
                texts.addView(name)
                texts.addView(meta)
                texts.addView(badge)
                row.addView(texts, lp(0, WRAP, 1f))
                row.addView(check, lp(dp(26), dp(26)).apply { marginStart = dp(10) })
                root = row
            }
            root.tag = this
            // Said as the state of the whole cell instead
            check.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            ext.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        fun bindCheck(on: Boolean) {
            check.text = if (on) "✓" else ""
            check.background = if (on) rounded(Pal.DUST, dpf(999f))
            else rounded(0x33000000, dpf(999f), Pal.TEXT, dp(2))
            shade.setBackgroundColor(if (on) 0x55FFB547 else 0)
            root.stateDescription = str(if (on) R.string.selected else R.string.not_selected)
        }
    }

    private inner class FileAdapter(private val idx: FileIndex) : BaseAdapter() {
        override fun getCount() = listIds.size
        override fun getItem(position: Int): Any = listIds[position]
        override fun getItemId(position: Int) = listIds[position].toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val h = (convertView?.tag as? Holder)?.takeIf { it.grid == gridMode } ?: Holder(gridMode)
            val i = listIds[position]
            val f = idx.flags[i]
            val name = idx.name(i)
            h.bindCheck(selected.get(i))
            if (gridMode) {
                h.meta.text = Fmt.size(idx.sizes[i])
                h.root.contentDescription = "$name, ${Fmt.size(idx.sizes[i])}, ${Fmt.date(idx.mtimes[i])}"
            } else {
                h.name.text = name
                h.meta.text = "${Fmt.size(idx.sizes[i])} · ${Fmt.date(idx.mtimes[i])} · ${Fmt.shortDir(idx.dir(i))}"
                val d = Store.dups
                val sim = Store.similar
                when {
                    dupMode && d != null -> {
                        val keep = d.keep.get(i)
                        h.badge.visibility = View.VISIBLE
                        h.badge.text = str(if (keep) R.string.group_original else R.string.group_copy, d.groupOf[i] + 1)
                        h.badge.setTextColor(if (keep) Pal.GOOD else Pal.EMBER)
                    }
                    similarMode && sim != null -> {
                        val keep = sim.keep.get(i)
                        h.badge.visibility = View.VISIBLE
                        h.badge.text = str(if (keep) R.string.group_similar_keep else R.string.group_similar_copy, sim.groupOf[i] + 1)
                        h.badge.setTextColor(if (keep) Pal.GOOD else Pal.EMBER)
                    }
                    else -> h.badge.visibility = View.GONE
                }
            }
            if (F.isVisual(f)) {
                h.ext.text = ""
                thumbs.load(h.thumb, idx.path(i), idx.mtimes[i], F.kind(f))
            } else {
                h.thumb.tag = null
                h.thumb.setImageDrawable(null)
                val dot = name.lastIndexOf('.')
                h.ext.text = if (dot >= 0) name.substring(dot + 1).take(4).uppercase() else "?"
            }
            return h.root
        }
    }
}
