package app.chas.cleaner

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.os.storage.StorageManager
import java.util.concurrent.CountDownLatch

/**
 * Foreground service (`dataSync`) that runs the full analysis pipeline:
 *   Scanner -> DupFinder -> MemeFinder -> Store.save()
 *
 * Keeping the pipeline inside a foreground service lets scans continue reliably when the user
 * switches apps or locks the screen, without stalling when MainActivity is destroyed.
 */
class ScanService : Service() {

    private val ui = Handler(Looper.getMainLooper())
    private var running = false
    @Volatile private var cancelRequested = false
    private var lastText = ""

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(Lang.wrap(newBase))
    }

    private val ticker = object : Runnable {
        override fun run() {
            if (!running) return
            val status = Store.job?.status(resources).orEmpty()
            if (status != lastText) {
                lastText = status
                notifySafely(NOTIF_ID, buildProgressNotification(status))
            }
            ui.postDelayed(this, TICK_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                cancelRequested = true
                Store.job?.cancel()
                if (!running) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf(startId)
                }
                return START_NOT_STICKY
            }
            ACTION_SIMILAR_ONLY -> {
                ensureChannel()
                cancelDoneNotification(this)
                val initial = Store.job?.status(resources) ?: getString(R.string.scan_notif_starting)
                lastText = initial
                startForeground(NOTIF_ID, buildProgressNotification(initial), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                if (running) return START_NOT_STICKY
                if (Store.job != null || Store.index == null) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                startSimilarOnly(startId)
                return START_NOT_STICKY
            }
            ACTION_START -> {
                ensureChannel()
                cancelDoneNotification(this)
                val initial = Store.job?.status(resources) ?: getString(R.string.scan_notif_starting)
                lastText = initial
                startForeground(NOTIF_ID, buildProgressNotification(initial), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                if (running) return START_NOT_STICKY
                if (Store.job != null) {
                    // Another job (e.g. snap/reverse) is already running.
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                val screenRatio = intent.getDoubleExtra(EXTRA_SCREEN_RATIO, 2.0)
                startPipeline(screenRatio, startId)
                return START_NOT_STICKY
            }
            else -> {
                if (!running) stopSelf(startId)
                return START_NOT_STICKY
            }
        }
    }

    /** Android 15+ invokes this if the dataSync daily quota is reached; stop promptly to avoid crashing. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        cancelRequested = true
        Store.job?.cancel()
        ui.removeCallbacks(ticker)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
    }

    override fun onDestroy() {
        ui.removeCallbacks(ticker)
        super.onDestroy()
    }

    private fun startPipeline(screenRatio: Double, startId: Int) {
        val vols = mountedVolumes()
        val dir = noBackupFilesDir
        val internalRoot = Environment.getExternalStorageDirectory().path
        val sc = Scanner(vols)
        running = true
        cancelRequested = false
        Store.job = sc
        Store.jobsStarted++
        Store.ui?.get()?.takeUnless { it.isDestroyed }?.onScanStarted()
        ui.postDelayed(ticker, TICK_MS)

        Thread {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            var completed = false
            try {
                // Phase 1: walk storage and build the FileIndex.
                val t0 = SystemClock.elapsedRealtime()
                val idx = sc.run()
                if (sc.cancelled || cancelRequested) return@Thread
                val elapsed = SystemClock.elapsedRealtime() - t0
                if (!onMainSync {
                        Store.reset(idx, elapsed)
                        Store.ui?.get()?.takeUnless { it.isDestroyed }?.onNewScanReady()
                    }
                ) return@Thread

                // Phase 2: find duplicate groups.
                val prints = Prints(dir, internalRoot)
                prints.load()
                val df = DupFinder(idx, prints)
                if (!onMainSync {
                        if (cancelRequested) { df.cancel(); return@onMainSync }
                        Store.job = df
                        Store.ui?.get()?.takeUnless { it.isDestroyed }?.onScanProgressChanged()
                    }
                ) return@Thread
                val dups = df.run() ?: return@Thread
                if (cancelRequested) return@Thread
                if (!onMainSync {
                        Store.dups = dups
                        Store.ui?.get()?.takeUnless { it.isDestroyed }?.onScanProgressChanged()
                    }
                ) return@Thread

                // Phase 3: score probable memes (high-confidence and uncertain tiers).
                val mf = MemeFinder(idx, dups, screenRatio, prints)
                if (!onMainSync {
                        if (cancelRequested) { mf.cancel(); return@onMainSync }
                        Store.job = mf
                        Store.ui?.get()?.takeUnless { it.isDestroyed }?.onScanProgressChanged()
                    }
                ) return@Thread
                val memes = mf.run() ?: return@Thread
                if (cancelRequested) return@Thread
                if (!onMainSync {
                        Store.memes = memes
                        Store.ui?.get()?.takeUnless { it.isDestroyed }?.onScanProgressChanged()
                    }
                ) return@Thread

                // Phase 4: find visually similar / near-duplicate photos via 64-bit dHash.
                val sf = SimilarFinder(idx, dups, prints)
                if (!onMainSync {
                        if (cancelRequested) { sf.cancel(); return@onMainSync }
                        Store.job = sf
                        Store.ui?.get()?.takeUnless { it.isDestroyed }?.onScanProgressChanged()
                    }
                ) return@Thread
                val similar = sf.run()?.also { prints.save() } ?: return@Thread
                if (cancelRequested) return@Thread
                completed = onMainSync {
                    Store.similar = similar
                    Store.save(dir)
                }
            } catch (_: Throwable) {
                // Keep the previous saved scan intact on unexpected errors.
            } finally {
                ui.post {
                    running = false
                    Store.job = null
                    ui.removeCallbacks(ticker)
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    val activity = Store.ui?.get()?.takeUnless { it.isDestroyed }
                    activity?.onScanFinished()
                if (completed && !Store.uiVisible) {
                    notifySafely(DONE_NOTIF_ID, buildDoneNotification())
                }
                stopSelf(startId)
            }
        }
    }.start()
    }

    private fun startSimilarOnly(startId: Int) {
        val idx = Store.index ?: return
        val dups = Store.dups
        val dir = noBackupFilesDir
        val internalRoot = Environment.getExternalStorageDirectory().path
        val prints = Prints(dir, internalRoot)
        val sf = SimilarFinder(idx, dups, prints)
        running = true
        cancelRequested = false
        Store.job = sf
        Store.jobsStarted++
        Store.ui?.get()?.takeUnless { it.isDestroyed }?.onScanStarted()
        ui.postDelayed(ticker, TICK_MS)

        Thread {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            var completed = false
            try {
                prints.load()
                val similar = sf.run()?.also { prints.save() } ?: return@Thread
                if (cancelRequested) return@Thread
                completed = onMainSync {
                    if (Store.index === idx) {
                        Store.similar = similar
                        Store.save(dir)
                    }
                }
            } catch (_: Throwable) {
            } finally {
                ui.post {
                    running = false
                    Store.job = null
                    ui.removeCallbacks(ticker)
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    Store.ui?.get()?.takeUnless { it.isDestroyed }?.onScanFinished()
                    if (completed && !Store.uiVisible) {
                        notifySafely(DONE_NOTIF_ID, buildDoneNotification())
                    }
                    stopSelf(startId)
                }
            }
        }.start()
    }

    /** Runs [block] synchronously on the main thread so Store remains strictly main-thread confined. */
    private fun onMainSync(block: () -> Unit): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
            return true
        }
        val latch = CountDownLatch(1)
        var ok = false
        ui.post {
            try { block(); ok = true } finally { latch.countDown() }
        }
        return try {
            latch.await()
            ok
        } catch (_: InterruptedException) {
            false
        }
    }

    private fun mountedVolumes(): List<String> {
        val sm = getSystemService(StorageManager::class.java)
        val l = sm?.storageVolumes
            ?.filter { it.state == Environment.MEDIA_MOUNTED }
            ?.mapNotNull { it.directory?.absolutePath }
            .orEmpty()
        return l.ifEmpty { listOf(Environment.getExternalStorageDirectory().absolutePath) }
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val ch = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.scan_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.scan_channel_desc)
            setShowBadge(false)
        }
        nm.createNotificationChannel(ch)
    }

    private fun openAppIntent(): PendingIntent {
        val open = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            this, 0, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    private fun buildProgressNotification(status: String): Notification {
        val cancelIntent = Intent(this, ScanService::class.java).setAction(ACTION_CANCEL)
        val cancelPi = PendingIntent.getService(
            this, 1, cancelIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val text = status.replace("\n", " · ").ifEmpty { getString(R.string.scan_notif_starting) }
        val b = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mono)
            .setContentTitle(getString(R.string.scan_notif_title))
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(status.ifEmpty { text }))
            .setContentIntent(openAppIntent())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(0, 0, true)
            .addAction(Notification.Action.Builder(null, getString(R.string.cancel), cancelPi).build())
        if (Build.VERSION.SDK_INT >= 31) {
            b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return b.build()
    }

    private fun buildDoneNotification(): Notification {
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mono)
            .setContentTitle(getString(R.string.scan_done_notif_title))
            .setContentText(getString(R.string.scan_done_notif_body))
            .setContentIntent(openAppIntent())
            .setAutoCancel(true)
            .build()
    }

    private fun notifySafely(id: Int, n: Notification) {
        try {
            getSystemService(NotificationManager::class.java)?.notify(id, n)
        } catch (_: SecurityException) {
            // Notifications may be denied on Android 13+; the foreground service still finishes its work.
        }
    }

    companion object {
        private const val CHANNEL_ID = "scan"
        private const val NOTIF_ID = 1001
        private const val DONE_NOTIF_ID = 1002
        private const val ACTION_START = "app.chas.cleaner.SCAN_START"
        private const val ACTION_SIMILAR_ONLY = "app.chas.cleaner.SIMILAR_ONLY"
        private const val ACTION_CANCEL = "app.chas.cleaner.SCAN_CANCEL"
        private const val EXTRA_SCREEN_RATIO = "screen_ratio"
        private const val TICK_MS = 600L

        fun start(ctx: Context, screenRatio: Double) {
            val intent = Intent(ctx, ScanService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_SCREEN_RATIO, screenRatio)
            ctx.startForegroundService(intent)
        }

        fun startSimilar(ctx: Context) {
            val intent = Intent(ctx, ScanService::class.java)
                .setAction(ACTION_SIMILAR_ONLY)
            ctx.startForegroundService(intent)
        }

        fun cancelDoneNotification(ctx: Context) {
            ctx.getSystemService(NotificationManager::class.java)?.cancel(DONE_NOTIF_ID)
        }
    }
}
