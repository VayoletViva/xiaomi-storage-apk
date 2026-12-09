package com.backup.drivefull.backup

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class BackupPhase {
  IDLE,
  SCANNING,
  UPLOADING,
  PAUSED,
  WAITING_FOR_WIFI,
  COMPLETED,
  CANCELLED,
  ERROR
}

data class BackupItem(
  val logicalKey: String,
  val remoteFolderPath: String,
  val fileName: String,
  val mimeType: String,
  val sizeBytes: Long,
  val lastModifiedMs: Long,
  val openStream: () -> InputStream,
  val prepareBeforeUpload: (() -> PreparedTempFile)? = null,
  val cleanupAfterUpload: (() -> Unit)? = null
)

data class PreparedTempFile(
  val sizeBytes: Long,
  val openStream: () -> InputStream,
  val cleanup: () -> Unit
)

data class ScanSummary(
  val storageFilesCount: Int = 0,
  val storageBytes: Long = 0L,
  val safFilesCount: Int = 0,
  val safBytes: Long = 0L,
  val apkFilesCount: Int = 0,
  val userAppsCount: Int = 0,
  val apkBytes: Long = 0L,
  val personalFilesCount: Int = 0,
  val personalBytes: Long = 0L,
  val rootPackagesCount: Int = 0
) {
  val totalFilesCount: Int
    get() = storageFilesCount + safFilesCount + apkFilesCount + personalFilesCount + rootPackagesCount

  val totalKnownBytes: Long
    get() = storageBytes + safBytes + apkBytes + personalBytes
}

data class BackupProgressState(
  val phase: BackupPhase = BackupPhase.IDLE,
  val statusMessage: String = "Готов к полному резервному копированию",
  val scanSummary: ScanSummary? = null,
  val totalFiles: Int = 0,
  val uploadedFiles: Int = 0,
  val skippedAlreadyUploadedFiles: Int = 0,
  val failedFiles: Int = 0,
  val totalBytes: Long = 0L,
  val uploadedBytes: Long = 0L,
  val speedBytesPerSec: Long = 0L,
  val activeFiles: List<String> = emptyList(),
  val logs: List<String> = emptyList(),
  val lastError: String? = null
) {
  val processedFiles: Int
    get() = uploadedFiles + skippedAlreadyUploadedFiles + failedFiles

  val progressFraction: Float
    get() {
      return if (totalBytes > 0L) {
        (uploadedBytes.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f)
      } else if (totalFiles > 0) {
        (processedFiles.toFloat() / totalFiles.toFloat()).coerceIn(0f, 1f)
      } else {
        0f
      }
    }

  val etaSeconds: Long?
    get() {
      if (speedBytesPerSec <= 0L || totalBytes <= uploadedBytes) return null
      return (totalBytes - uploadedBytes) / speedBytesPerSec
    }
}

object BackupStateHolder {

  private const val MAX_LOG_LINES = 100
  private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

  private val _state = MutableStateFlow(BackupProgressState())
  val state: StateFlow<BackupProgressState> = _state.asStateFlow()

  fun updateState(transform: (BackupProgressState) -> BackupProgressState) {
    _state.update(transform)
  }

  fun appendLog(message: String) {
    val stamped = "[${synchronized(timeFormat) { timeFormat.format(Date()) }}] $message"
    _state.update { current ->
      val updatedLogs = (listOf(stamped) + current.logs).take(MAX_LOG_LINES)
      current.copy(logs = updatedLogs)
    }
  }

  fun resetToIdle() {
    _state.update { current ->
      BackupProgressState(
        scanSummary = current.scanSummary,
        logs = current.logs
      )
    }
  }
}

object FormatUtils {
  fun formatBytes(bytes: Long): String {
    if (bytes < 0L) return "Безлимит"
    if (bytes < 1024L) return "$bytes Б"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(Locale.US, "%.1f КБ", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format(Locale.US, "%.2f МБ", mb)
    val gb = mb / 1024.0
    if (gb < 1024.0) return String.format(Locale.US, "%.2f ГБ", gb)
    val tb = gb / 1024.0
    return String.format(Locale.US, "%.2f ТБ", tb)
  }

  fun formatSpeed(bytesPerSec: Long): String {
    if (bytesPerSec <= 0L) return "0 КБ/с"
    return "${formatBytes(bytesPerSec)}/с"
  }

  fun formatEta(seconds: Long?): String {
    if (seconds == null || seconds < 0L) return "расчёт..."
    if (seconds < 60L) return "${seconds} сек"
    val mins = seconds / 60L
    val secs = seconds % 60L
    if (mins < 60L) return "${mins} мин ${secs} сек"
    val hours = mins / 60L
    val remMins = mins % 60L
    return "${hours} ч ${remMins} мин"
  }
}
