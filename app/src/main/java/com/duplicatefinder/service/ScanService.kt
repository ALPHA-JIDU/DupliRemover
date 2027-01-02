package com.duplicatefinder.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.duplicatefinder.MainActivity
import com.duplicatefinder.R
import com.duplicatefinder.cache.SqliteHashCache
import com.duplicatefinder.hash.ScanCancelledException
import com.duplicatefinder.model.ScanMode
import com.duplicatefinder.model.ScanProgress
import com.duplicatefinder.model.ScanState
import com.duplicatefinder.prefs.AppPreferences
import com.duplicatefinder.scan.DuplicateScanner
import com.duplicatefinder.storage.LastScanStore
import com.duplicatefinder.storage.VolumeManager
import java.io.File
import java.util.concurrent.Executors

class ScanService : Service() {

    companion object {
        const val CHANNEL_ID = "duplicate_finder_scan"
        const val NOTIFICATION_ID = 1001

        const val ACTION_START = "com.duplicatefinder.action.START_SCAN"
        const val ACTION_PAUSE = "com.duplicatefinder.action.PAUSE_SCAN"
        const val ACTION_RESUME = "com.duplicatefinder.action.RESUME_SCAN"
        const val ACTION_CANCEL = "com.duplicatefinder.action.CANCEL_SCAN"
        const val EXTRA_ROOTS = "extra_roots"
        const val EXTRA_SCAN_MODE = "extra_scan_mode"

        fun startScan(context: Context, roots: ArrayList<String>, scanMode: ScanMode = ScanMode.MIXED_THREE_STAGE) {
            val intent = Intent(context, ScanService::class.java).apply {
                action = ACTION_START
                putStringArrayListExtra(EXTRA_ROOTS, roots)
                putExtra(EXTRA_SCAN_MODE, scanMode.id)
            }
            context.startForegroundService(intent)
        }

        fun sendAction(context: Context, action: String) {
            val intent = Intent(context, ScanService::class.java).apply {
                this.action = action
            }
            context.startService(intent)
        }
    }

    private val executor = Executors.newSingleThreadExecutor()
    private lateinit var notificationManager: NotificationManager
    private lateinit var hashCache: SqliteHashCache
    private lateinit var prefs: AppPreferences
    private var lastNotifUpdateMs = 0L

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        hashCache = SqliteHashCache(applicationContext)
        prefs = AppPreferences(applicationContext)
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val roots = intent.getStringArrayListExtra(EXTRA_ROOTS) ?: arrayListOf()
                val mode = ScanMode.fromId(intent.getStringExtra(EXTRA_SCAN_MODE))
                beginScan(roots, mode)
            }
            ACTION_PAUSE -> {
                ScanRepository.activeControl?.pause()
                val paused = ScanRepository.progress.copy(state = ScanState.PAUSED)
                ScanRepository.updateProgress(paused)
                updateNotification(paused, force = true)
            }
            ACTION_RESUME -> {
                ScanRepository.activeControl?.resume()
                val resumed = ScanRepository.progress.copy(state = ScanState.SCANNING)
                ScanRepository.updateProgress(resumed)
                updateNotification(resumed, force = true)
            }
            ACTION_CANCEL -> {
                ScanRepository.activeControl?.cancel()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        ScanRepository.activeControl?.cancel()
        executor.shutdownNow()
        hashCache.close()
        super.onDestroy()
    }

    private fun beginScan(rootPaths: List<String>, scanMode: ScanMode) {
        if (ScanRepository.isRunning()) {
            ScanRepository.activeControl?.cancel()
        }

        val control = PausableHashControl()
        ScanRepository.activeControl = control
        val initial = ScanProgress(
            state = ScanState.SCANNING,
            scanMode = scanMode,
            currentFolder = rootPaths.firstOrNull() ?: "",
            isIndeterminate = true
        )
        ScanRepository.updateGroups(emptyList())
        ScanRepository.updateProgress(initial)

        val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(initial), fgType)

        val roots = rootPaths.map { File(it) }
        val excluded = prefs.getExcludedFolders()
        val minSizeBytes = prefs.getMinFileSizeBytes()
        val allowedCategories = prefs.getScanCategories()
        val includeHidden = prefs.getIncludeHiddenFolders()
        val knownRoots = VolumeManager(applicationContext).volumeRoots().toSet()
        val isFullVolumeScan = rootPaths.isNotEmpty() && rootPaths.toSet().containsAll(knownRoots)
        val lastScanStore = LastScanStore(applicationContext)

        executor.execute {
            try {
                val scanner = DuplicateScanner(cache = hashCache)
                val result = scanner.scan(
                    roots = roots,
                    excludedFolders = excluded,
                    scanMode = scanMode,
                    control = control,
                    minFileSizeBytes = minSizeBytes,
                    allowedCategories = allowedCategories,
                    includeHiddenFolders = includeHidden,
                    pruneCacheAfterWalk = isFullVolumeScan
                ) { progress ->
                    val effectiveState = if (control.isPaused()) ScanState.PAUSED else progress.state
                    val updated = progress.copy(state = effectiveState, scanMode = scanMode)
                    ScanRepository.updateProgress(updated)
                    updateNotification(updated, force = false)
                }

                ScanRepository.updateGroups(result.groups)
                val done = ScanProgress(
                    state = ScanState.COMPLETED,
                    scanMode = scanMode,
                    filesScanned = result.filesScanned,
                    groupCount = result.groups.size,
                    totalWastedBytes = result.totalWastedBytes,
                    cacheHits = result.cacheHits,
                    skippedCount = result.skippedCount,
                    percent = 100
                )
                lastScanStore.save(done, result.groups)
                ScanRepository.updateProgress(done)
                updateNotification(done, force = true)
            } catch (_: ScanCancelledException) {
                val cancelled = ScanRepository.progress.copy(state = ScanState.CANCELLED)
                ScanRepository.updateProgress(cancelled)
            } catch (e: Exception) {
                val failed = ScanRepository.progress.copy(
                    state = ScanState.ERROR,
                    errorMessage = e.message ?: "Scan failed unexpectedly."
                )
                ScanRepository.updateProgress(failed)
            } finally {
                if (ScanRepository.activeControl === control) {
                    ScanRepository.activeControl = null
                }
                stopForeground(STOP_FOREGROUND_DETACH)
                if (ScanRepository.progress.state == ScanState.CANCELLED) {
                    notificationManager.cancel(NOTIFICATION_ID)
                }
                stopSelf()
            }
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.scan_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.scan_channel_description)
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(channel)
    }

    private fun updateNotification(progress: ScanProgress, force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && now - lastNotifUpdateMs < 450L) return
        lastNotifUpdateMs = now
        notificationManager.notify(NOTIFICATION_ID, buildNotification(progress))
    }

    private fun buildNotification(progress: ScanProgress): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = when (progress.state) {
            ScanState.PAUSED -> getString(R.string.notif_paused_title)
            ScanState.COMPLETED -> getString(R.string.notif_complete_title)
            else -> getString(R.string.notif_scanning_title)
        }

        val text = when (progress.state) {
            ScanState.COMPLETED -> {
                if (progress.groupCount == 0) {
                    "${progress.scanMode.label} · No duplicates (${progress.filesScanned} scanned)"
                } else {
                    "${progress.scanMode.label} · ${progress.groupCount} groups (${progress.filesScanned} scanned)"
                }
            }
            ScanState.PAUSED -> "${progress.scanMode.label} · Paused (${progress.percent}%)"
            else -> {
                if (progress.isIndeterminate) {
                    "${progress.stage.label} · ${progress.filesScanned} files"
                } else if (progress.hashTotal > 0) {
                    val etaPart = if (progress.etaSeconds >= 0L) " · ~${formatEta(progress.etaSeconds)}" else ""
                    "${progress.stage.label} · ${progress.hashedCount}/${progress.hashTotal} (${progress.percent}%)$etaPart"
                } else {
                    "${progress.stage.label} (${progress.percent}%)"
                }
            }
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_scan)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openIntent)
            .setOnlyAlertOnce(true)
            .setOngoing(progress.state == ScanState.SCANNING || progress.state == ScanState.PAUSED)
            .setAutoCancel(progress.state == ScanState.COMPLETED)

        if (progress.state == ScanState.SCANNING || progress.state == ScanState.PAUSED) {
            builder.setProgress(100, progress.percent.coerceIn(0, 100), progress.isIndeterminate)

            if (progress.state == ScanState.SCANNING) {
                val pauseIntent = PendingIntent.getService(
                    this,
                    1,
                    Intent(this, ScanService::class.java).apply { action = ACTION_PAUSE },
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                builder.addAction(0, getString(R.string.action_pause), pauseIntent)
            } else {
                val resumeIntent = PendingIntent.getService(
                    this,
                    2,
                    Intent(this, ScanService::class.java).apply { action = ACTION_RESUME },
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                builder.addAction(0, getString(R.string.action_resume), resumeIntent)
            }

            val cancelIntent = PendingIntent.getService(
                this,
                3,
                Intent(this, ScanService::class.java).apply { action = ACTION_CANCEL },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(0, getString(R.string.action_cancel), cancelIntent)
        }

        return builder.build()
    }

    private fun formatEta(seconds: Long): String {
        return when {
            seconds < 60L -> "${seconds}s left"
            seconds < 3600L -> "${seconds / 60L}m ${seconds % 60L}s left"
            else -> "${seconds / 3600L}h ${(seconds % 3600L) / 60L}m left"
        }
    }
}
