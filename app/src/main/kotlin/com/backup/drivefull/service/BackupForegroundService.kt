package com.backup.drivefull.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.backup.drivefull.MainActivity
import com.backup.drivefull.backup.BackupItem
import com.backup.drivefull.backup.BackupPhase
import com.backup.drivefull.backup.BackupProgressState
import com.backup.drivefull.backup.BackupScanner
import com.backup.drivefull.backup.BackupStateHolder
import com.backup.drivefull.backup.FormatUtils
import com.backup.drivefull.data.BackupPreferences
import com.backup.drivefull.data.UploadLedgerDb
import com.backup.drivefull.drive.GoogleDriveClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

class BackupForegroundService : Service() {

  companion object {
    private const val CHANNEL_ID = "drive_full_backup_channel"
    private const val NOTIFICATION_ID = 7001

    const val ACTION_START = "com.backup.drivefull.action.START"
    const val ACTION_PAUSE = "com.backup.drivefull.action.PAUSE"
    const val ACTION_RESUME = "com.backup.drivefull.action.RESUME"
    const val ACTION_STOP = "com.backup.drivefull.action.STOP"

    private const val LARGE_FILE_THRESHOLD = 24L * 1024L * 1024L // 24 МБ

    fun startBackup(context: Context) {
      val intent = Intent(context, BackupForegroundService::class.java).apply {
        action = ACTION_START
      }
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        context.startForegroundService(intent)
      } else {
        context.startService(intent)
      }
    }

    fun sendAction(context: Context, action: String) {
      val intent = Intent(context, BackupForegroundService::class.java).apply {
        this.action = action
      }
      context.startService(intent)
    }
  }

  private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private var backupJob: Job? = null

  @Volatile
  private var isPaused: Boolean = false

  private var wakeLock: PowerManager.WakeLock? = null
  private var wifiLock: WifiManager.WifiLock? = null

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onCreate() {
    super.onCreate()
    createNotificationChannel()
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    when (intent?.action) {
      ACTION_START -> {
        if (backupJob?.isActive != true) {
          isPaused = false
          promoteToForeground("Подготовка полного резервного копирования...", 0, 100, true)
          acquireLocks()
          backupJob = serviceScope.launch {
            runFullBackupPipeline()
          }
        }
      }

      ACTION_PAUSE -> {
        if (backupJob?.isActive == true) {
          isPaused = true
          BackupStateHolder.appendLog("Загрузка поставлена на паузу пользователем.")
          BackupStateHolder.updateState {
            it.copy(
              phase = BackupPhase.PAUSED,
              statusMessage = "На паузе — нажмите «Продолжить»",
              speedBytesPerSec = 0L
            )
          }
          updateNotificationFromState()
        }
      }

      ACTION_RESUME -> {
        if (backupJob?.isActive == true && isPaused) {
          isPaused = false
          BackupStateHolder.appendLog("Загрузка возобновлена.")
          BackupStateHolder.updateState {
            it.copy(
              phase = BackupPhase.UPLOADING,
              statusMessage = "Выполняется выгрузка на Google Диск..."
            )
          }
          updateNotificationFromState()
        }
      }

      ACTION_STOP -> {
        isPaused = false
        backupJob?.cancel(CancellationException("Остановлено пользователем"))
        BackupStateHolder.appendLog("Резервное копирование остановлено. Уже загруженные файлы сохранены в истории.")
        BackupStateHolder.updateState {
          it.copy(
            phase = BackupPhase.CANCELLED,
            statusMessage = "Остановлено (при повторном запуске продолжит с этого же места)",
            speedBytesPerSec = 0L,
            activeFiles = emptyList()
          )
        }
        releaseLocks()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
      }
    }
    return START_NOT_STICKY
  }

  private suspend fun runFullBackupPipeline() {
    val prefs = BackupPreferences(applicationContext)
    val ledger = UploadLedgerDb.getInstance(applicationContext)
    val driveClient = GoogleDriveClient(applicationContext)

    val uploadedBytesAtomic = AtomicLong(0L)
    val totalBytesAtomic = AtomicLong(0L)
    val uploadedCountAtomic = AtomicInteger(0)
    val skippedCountAtomic = AtomicInteger(0)
    val failedCountAtomic = AtomicInteger(0)
    val activeFileSet = Collections.synchronizedSet(LinkedHashSet<String>())

    try {
      BackupStateHolder.updateState {
        BackupProgressState(
          phase = BackupPhase.SCANNING,
          statusMessage = "Сканирование всех несистемных файлов телефона...",
          logs = it.logs
        )
      }
      BackupStateHolder.appendLog("Начато полное сканирование памяти телефона...")

      val scanResult = BackupScanner.scanEverything(applicationContext, prefs) { scanStatus ->
        BackupStateHolder.updateState { it.copy(statusMessage = scanStatus) }
      }

      val allItems = scanResult.items
      totalBytesAtomic.set(scanResult.summary.totalKnownBytes)

      if (allItems.isEmpty()) {
        BackupStateHolder.appendLog("Не найдено файлов для выгрузки. Проверьте выданные разрешения.")
        BackupStateHolder.updateState {
          it.copy(
            phase = BackupPhase.COMPLETED,
            scanSummary = scanResult.summary,
            statusMessage = "Файлы не найдены — проверьте разрешение «Доступ ко всем файлам»"
          )
        }
        return
      }

      BackupStateHolder.appendLog(
        "Найдено ${allItems.size} объектов (${FormatUtils.formatBytes(scanResult.summary.totalKnownBytes)}). " +
          "Папка на Google Диске: ${prefs.driveRootFolderName}"
      )

      // Предварительно создаём корневую папку на Google Диске и проверяем токен
      val rootFolderName = prefs.driveRootFolderName
      driveClient.ensureFolderHierarchy(rootFolderName, "")

      BackupStateHolder.updateState {
        it.copy(
          phase = BackupPhase.UPLOADING,
          scanSummary = scanResult.summary,
          totalFiles = allItems.size,
          totalBytes = totalBytesAtomic.get(),
          statusMessage = "Выгрузка на Google Диск ($rootFolderName)..."
        )
      }

      // Фоновый тикер скорости (обновляет UI и уведомление раз в секунду)
      val monitorJob = serviceScope.launch {
        var prevBytes = 0L
        var prevTime = System.currentTimeMillis()
        var smoothedSpeed = 0L

        while (isActive) {
          delay(1000L)
          val now = System.currentTimeMillis()
          val curBytes = uploadedBytesAtomic.get()
          val dtMs = (now - prevTime).coerceAtLeast(1L)
          val instantSpeed = ((curBytes - prevBytes) * 1000L) / dtMs
          smoothedSpeed = if (isPaused) {
            0L
          } else if (smoothedSpeed == 0L) {
            instantSpeed
          } else {
            (smoothedSpeed * 3L + instantSpeed * 2L) / 5L
          }
          prevBytes = curBytes
          prevTime = now

          val activeSnapshot = synchronized(activeFileSet) { activeFileSet.toList() }
          BackupStateHolder.updateState { state ->
            val currentPhase = when {
              isPaused -> BackupPhase.PAUSED
              prefs.wifiOnly && !isWifiConnected() -> BackupPhase.WAITING_FOR_WIFI
              state.phase == BackupPhase.UPLOADING ||
                state.phase == BackupPhase.WAITING_FOR_WIFI ||
                state.phase == BackupPhase.PAUSED -> BackupPhase.UPLOADING
              else -> state.phase
            }
            state.copy(
              phase = currentPhase,
              totalBytes = totalBytesAtomic.get(),
              uploadedBytes = curBytes,
              uploadedFiles = uploadedCountAtomic.get(),
              skippedAlreadyUploadedFiles = skippedCountAtomic.get(),
              failedFiles = failedCountAtomic.get(),
              speedBytesPerSec = if (currentPhase == BackupPhase.UPLOADING) smoothedSpeed else 0L,
              activeFiles = activeSnapshot
            )
          }
          updateNotificationFromState()
        }
      }

      try {
        // Разделяем мелкие файлы (параллельно в N потоков) и крупные видео/архивы (последовательно чанками по 8 МБ)
        val smallItems = ArrayList<BackupItem>()
        val heavyItems = ArrayList<BackupItem>()

        for (item in allItems) {
          if (item.prepareBeforeUpload != null || item.sizeBytes >= LARGE_FILE_THRESHOLD) {
            heavyItems.add(item)
          } else {
            smallItems.add(item)
          }
        }

        suspend fun waitUntilAllowed() {
          while (true) {
            coroutineContext.ensureActive()
            if (isPaused) {
              delay(500L)
              continue
            }
            if (prefs.wifiOnly && !isWifiConnected()) {
              delay(1500L)
              continue
            }
            break
          }
        }

        suspend fun processSingleItem(item: BackupItem) {
          waitUntilAllowed()

          // Быстрая дедупликация: если этот файл с тем же размером и датой уже был загружен ранее — пропускаем мгновенно
          if (item.prepareBeforeUpload == null &&
            ledger.isAlreadyUploaded(item.logicalKey, item.sizeBytes, item.lastModifiedMs)
          ) {
            skippedCountAtomic.incrementAndGet()
            uploadedBytesAtomic.addAndGet(item.sizeBytes)
            return
          }

          val displayPath = "${item.remoteFolderPath}/${item.fileName}"
          activeFileSet.add(displayPath)
          var bytesCountedForThisItem = 0L

          try {
            val prepared = item.prepareBeforeUpload?.invoke()
            val actualSize = if (prepared != null) {
              totalBytesAtomic.addAndGet(prepared.sizeBytes)
              prepared.sizeBytes
            } else {
              item.sizeBytes
            }

            if (prepared != null && ledger.isAlreadyUploaded(item.logicalKey, actualSize, 0L)) {
              prepared.cleanup()
              skippedCountAtomic.incrementAndGet()
              uploadedBytesAtomic.addAndGet(actualSize)
              return
            }

            try {
              val driveFileId = driveClient.uploadFileResumable(
                rootFolderName = rootFolderName,
                relativeFolderPath = item.remoteFolderPath,
                fileName = item.fileName,
                mimeType = item.mimeType,
                totalBytes = actualSize,
                lastModifiedMs = item.lastModifiedMs,
                openStream = prepared?.openStream ?: item.openStream,
                onBytesUploaded = { delta ->
                  bytesCountedForThisItem += delta
                  uploadedBytesAtomic.addAndGet(delta)
                },
                checkActive = { waitUntilAllowed() }
              )

              ledger.markUploaded(
                logicalKey = item.logicalKey,
                sizeBytes = actualSize,
                lastModified = if (prepared != null) 0L else item.lastModifiedMs,
                driveFileId = driveFileId
              )
              uploadedCountAtomic.incrementAndGet()
            } finally {
              prepared?.cleanup?.invoke()
              item.cleanupAfterUpload?.invoke()
            }
          } catch (e: CancellationException) {
            throw e
          } catch (e: Exception) {
            // Откатываем частично прибавленные байты упавшего файла, чтобы прогресс оставался точным
            if (bytesCountedForThisItem > 0L) {
              uploadedBytesAtomic.addAndGet(-bytesCountedForThisItem)
            }
            failedCountAtomic.incrementAndGet()
            BackupStateHolder.appendLog("Ошибка файла ${item.fileName}: ${e.localizedMessage ?: "ошибка ввода-вывода"}")
          } finally {
            activeFileSet.remove(displayPath)
          }
        }

        // 1. Сначала параллельно загружаем обычные файлы (< 24 МБ: фото, документы, музыка, контакты, SMS)
        if (smallItems.isNotEmpty()) {
          val workerCount = prefs.parallelWorkers.coerceIn(1, 6)
          val channel = Channel<BackupItem>(capacity = 64)
          coroutineScope {
            launch {
              for (item in smallItems) {
                channel.send(item)
              }
              channel.close()
            }
            repeat(workerCount) {
              launch {
                for (item in channel) {
                  processSingleItem(item)
                }
              }
            }
          }
        }

        // 2. Затем последовательно потоково (чанками по 8 МБ) заливаем тяжёлые видео, APK и архивы
        for (heavyItem in heavyItems) {
          processSingleItem(heavyItem)
        }
      } finally {
        monitorJob.cancel()
      }

      val finalUploaded = uploadedCountAtomic.get()
      val finalSkipped = skippedCountAtomic.get()
      val finalFailed = failedCountAtomic.get()

      val summaryMsg = if (finalFailed == 0) {
        "Готово! Загружено: $finalUploaded, уже были на Диске: $finalSkipped."
      } else {
        "Завершено с ошибками ($finalFailed). Успешно: $finalUploaded, пропущено: $finalSkipped. Нажмите «Старт» для повтора ошибочных."
      }

      BackupStateHolder.appendLog(summaryMsg)
      BackupStateHolder.updateState {
        it.copy(
          phase = BackupPhase.COMPLETED,
          statusMessage = summaryMsg,
          totalBytes = totalBytesAtomic.get(),
          uploadedBytes = uploadedBytesAtomic.get(),
          uploadedFiles = finalUploaded,
          skippedAlreadyUploadedFiles = finalSkipped,
          failedFiles = finalFailed,
          speedBytesPerSec = 0L,
          activeFiles = emptyList()
        )
      }
      showCompletionNotification(summaryMsg)
    } catch (e: CancellationException) {
      // Обработано при остановке
    } catch (e: Exception) {
      val errMsg = e.localizedMessage ?: "Неизвестная ошибка резервного копирования"
      BackupStateHolder.appendLog("КРИТИЧЕСКАЯ ОШИБКА: $errMsg")
      BackupStateHolder.updateState {
        it.copy(
          phase = BackupPhase.ERROR,
          statusMessage = "Ошибка: $errMsg",
          lastError = errMsg,
          speedBytesPerSec = 0L,
          activeFiles = emptyList()
        )
      }
      showCompletionNotification("Ошибка бэкапа: $errMsg")
    } finally {
      releaseLocks()
      stopForeground(STOP_FOREGROUND_DETACH)
      stopSelf()
    }
  }

  private fun isWifiConnected(): Boolean {
    val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
    val network = cm.activeNetwork ?: return false
    val caps = cm.getNetworkCapabilities(network) ?: return false
    return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
      caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
  }

  private fun acquireLocks() {
    try {
      val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
      wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DriveFullBackup::UploadWakeLock").apply {
        setReferenceCounted(false)
        acquire(24 * 60 * 60 * 1000L) // до 24 часов непрерывной выгрузки
      }
    } catch (_: Exception) {
    }

    try {
      val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
      val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        WifiManager.WIFI_MODE_FULL_LOW_LATENCY
      } else {
        @Suppress("DEPRECATION")
        WifiManager.WIFI_MODE_FULL_HIGH_PERF
      }
      wifiLock = wm.createWifiLock(lockMode, "DriveFullBackup::UploadWifiLock").apply {
        setReferenceCounted(false)
        acquire()
      }
    } catch (_: Exception) {
    }
  }

  private fun releaseLocks() {
    try {
      if (wakeLock?.isHeld == true) wakeLock?.release()
    } catch (_: Exception) {
    }
    wakeLock = null

    try {
      if (wifiLock?.isHeld == true) wifiLock?.release()
    } catch (_: Exception) {
    }
    wifiLock = null
  }

  private fun createNotificationChannel() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val channel = NotificationChannel(
        CHANNEL_ID,
        "Выгрузка резервной копии на Google Диск",
        NotificationManager.IMPORTANCE_LOW
      ).apply {
        description = "Показывает прогресс переноса файлов телефона на Google Диск"
        setShowBadge(false)
      }
      val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
      nm.createNotificationChannel(channel)
    }
  }

  private fun buildProgressNotification(
    text: String,
    progress: Int,
    max: Int,
    indeterminate: Boolean
  ): Notification {
    val openIntent = PendingIntent.getActivity(
      this,
      0,
      Intent(this, MainActivity::class.java),
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    val stopIntent = PendingIntent.getService(
      this,
      1,
      Intent(this, BackupForegroundService::class.java).apply { action = ACTION_STOP },
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    return NotificationCompat.Builder(this, CHANNEL_ID)
      .setSmallIcon(android.R.drawable.stat_sys_upload)
      .setContentTitle("Бэкап на Google Диск")
      .setContentText(text)
      .setStyle(NotificationCompat.BigTextStyle().bigText(text))
      .setOngoing(true)
      .setOnlyAlertOnce(true)
      .setProgress(max, progress, indeterminate)
      .setContentIntent(openIntent)
      .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Стоп", stopIntent)
      .build()
  }

  private fun promoteToForeground(text: String, progress: Int, max: Int, indeterminate: Boolean) {
    val notification = buildProgressNotification(text, progress, max, indeterminate)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      ServiceCompat.startForeground(
        this,
        NOTIFICATION_ID,
        notification,
        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
      )
    } else {
      startForeground(NOTIFICATION_ID, notification)
    }
  }

  private fun updateNotificationFromState() {
    val s = BackupStateHolder.state.value
    val pct = (s.progressFraction * 1000).toInt().coerceIn(0, 1000)
    val text = when (s.phase) {
      BackupPhase.SCANNING -> s.statusMessage
      BackupPhase.PAUSED -> "На паузе • ${FormatUtils.formatBytes(s.uploadedBytes)} / ${FormatUtils.formatBytes(s.totalBytes)}"
      BackupPhase.WAITING_FOR_WIFI -> "Ожидание подключения к Wi-Fi..."
      BackupPhase.UPLOADING -> {
        "${FormatUtils.formatBytes(s.uploadedBytes)} из ${FormatUtils.formatBytes(s.totalBytes)} " +
          "(${s.processedFiles}/${s.totalFiles}) • ${FormatUtils.formatSpeed(s.speedBytesPerSec)} • " +
          "Осталось: ${FormatUtils.formatEta(s.etaSeconds)}"
      }
      else -> s.statusMessage
    }

    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    nm.notify(
      NOTIFICATION_ID,
      buildProgressNotification(
        text = text,
        progress = pct,
        max = 1000,
        indeterminate = s.phase == BackupPhase.SCANNING
      )
    )
  }

  private fun showCompletionNotification(summary: String) {
    val openIntent = PendingIntent.getActivity(
      this,
      0,
      Intent(this, MainActivity::class.java),
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    val notification = NotificationCompat.Builder(this, CHANNEL_ID)
      .setSmallIcon(android.R.drawable.stat_sys_upload_done)
      .setContentTitle("Резервное копирование на Google Диск")
      .setContentText(summary)
      .setStyle(NotificationCompat.BigTextStyle().bigText(summary))
      .setOngoing(false)
      .setAutoCancel(true)
      .setContentIntent(openIntent)
      .build()

    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    nm.notify(NOTIFICATION_ID + 1, notification)
  }

  override fun onDestroy() {
    releaseLocks()
    serviceScope.cancel()
    super.onDestroy()
  }
}
