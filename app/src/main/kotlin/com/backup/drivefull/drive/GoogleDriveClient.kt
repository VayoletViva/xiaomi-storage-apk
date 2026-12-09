package com.backup.drivefull.drive

import android.content.Context
import android.net.Uri
import com.backup.drivefull.data.BackupPreferences
import com.backup.drivefull.data.UploadLedgerDb
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class DriveQuotaInfo(
  val email: String,
  val displayName: String,
  val totalBytes: Long, // -1L если безлимитный диск Google Workspace
  val usedBytes: Long
)

class GoogleDriveClient(private val context: Context) {

  private val appContext = context.applicationContext
  private val prefs = BackupPreferences(appContext)
  private val ledgerDb = UploadLedgerDb.getInstance(appContext)

  /**
   * Размер одного чанка Resumable Upload = 8 МБ (кратно 256 КБ по спецификации Google Drive API v3).
   * Позволяет заливать видео и архивы по 10–100+ ГБ без расхода оперативной памяти телефона.
   */
  companion object {
    const val CHUNK_SIZE_BYTES = 8 * 1024 * 1024 // 8 MB
    private const val DRIVE_FILES_URL = "https://www.googleapis.com/drive/v3/files"
    private const val DRIVE_UPLOAD_URL = "https://www.googleapis.com/upload/drive/v3/files?uploadType=resumable"
    private const val DRIVE_ABOUT_URL =
      "https://www.googleapis.com/drive/v3/about?fields=user(emailAddress,displayName),storageQuota(limit,usage)"
    private const val FOLDER_MIME = "application/vnd.google-apps.folder"

    private val folderLocks = ConcurrentHashMap<String, Mutex>()

    private val httpClient = OkHttpClient.Builder()
      .connectTimeout(30, TimeUnit.SECONDS)
      .readTimeout(120, TimeUnit.SECONDS)
      .writeTimeout(120, TimeUnit.SECONDS)
      .retryOnConnectionFailure(true)
      .build()
  }

  private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

  suspend fun fetchDriveQuota(): DriveQuotaInfo = withContext(Dispatchers.IO) {
    val json = executeAuthedJsonRequest { token ->
      Request.Builder()
        .url(DRIVE_ABOUT_URL)
        .header("Authorization", "Bearer $token")
        .get()
        .build()
    }

    val userObj = json.optJSONObject("user")
    val quotaObj = json.optJSONObject("storageQuota")
    val email = userObj?.optString("emailAddress", "Google Аккаунт") ?: "Google Аккаунт"
    val displayName = userObj?.optString("displayName", email) ?: email
    val limitStr = quotaObj?.optString("limit", "") ?: ""
    val usageStr = quotaObj?.optString("usage", "0") ?: "0"

    val totalBytes = limitStr.toLongOrNull() ?: -1L
    val usedBytes = usageStr.toLongOrNull() ?: 0L

    DriveQuotaInfo(
      email = email,
      displayName = displayName,
      totalBytes = totalBytes,
      usedBytes = usedBytes
    )
  }

  /**
   * Гарантирует существование цепочки папок на Google Диске (например: "PhoneBackup_Xiaomi/InternalStorage/DCIM/Camera")
   * и возвращает ID конечной папки. Кэширует ID папок в SQLite и синхронизирует потоки.
   */
  suspend fun ensureFolderHierarchy(rootFolderName: String, relativeFolderPath: String): String =
    withContext(Dispatchers.IO) {
      val cleanRoot = rootFolderName.trim().trim('/').ifBlank { "PhoneBackup" }
      val cleanRel = relativeFolderPath.replace('\\', '/').trim('/')
      val fullPath = if (cleanRel.isEmpty()) cleanRoot else "$cleanRoot/$cleanRel"
      val accountKey = "${prefs.accountEmail.ifBlank { "default" }}::$cleanRoot"

      ledgerDb.getCachedFolderId(accountKey, fullPath)?.let { return@withContext it }

      val segments = fullPath.split('/').filter { it.isNotBlank() }
      var parentId = "root"
      val builtPath = StringBuilder()

      for (segment in segments) {
        if (builtPath.isNotEmpty()) builtPath.append('/')
        builtPath.append(segment)
        val pathSoFar = builtPath.toString()

        val mutex = folderLocks.getOrPut("$accountKey::$pathSoFar") { Mutex() }
        parentId = mutex.withLock {
          ledgerDb.getCachedFolderId(accountKey, pathSoFar)
            ?: findOrCreateSingleFolder(segment, parentId).also { createdId ->
              ledgerDb.cacheFolderId(accountKey, pathSoFar, createdId)
            }
        }
      }
      parentId
    }

  private suspend fun findOrCreateSingleFolder(folderName: String, parentId: String): String {
    val escapedName = folderName
      .replace("\\", "\\\\")
      .replace("'", "\\'")

    val query =
      "mimeType = '$FOLDER_MIME' and name = '$escapedName' and '$parentId' in parents and trashed = false"
    val searchUrl = Uri.parse(DRIVE_FILES_URL).buildUpon()
      .appendQueryParameter("q", query)
      .appendQueryParameter("fields", "files(id,name)")
      .appendQueryParameter("pageSize", "1")
      .appendQueryParameter("spaces", "drive")
      .build()
      .toString()

    val searchJson = executeAuthedJsonRequest { token ->
      Request.Builder()
        .url(searchUrl)
        .header("Authorization", "Bearer $token")
        .get()
        .build()
    }

    val filesArr: JSONArray? = searchJson.optJSONArray("files")
    if (filesArr != null && filesArr.length() > 0) {
      val existingId = filesArr.getJSONObject(0).optString("id", "")
      if (existingId.isNotBlank()) return existingId
    }

    val createMetadata = JSONObject().apply {
      put("name", folderName)
      put("mimeType", FOLDER_MIME)
      put("parents", JSONArray().put(parentId))
    }

    val createdJson = executeAuthedJsonRequest { token ->
      Request.Builder()
        .url("$DRIVE_FILES_URL?fields=id")
        .header("Authorization", "Bearer $token")
        .post(createMetadata.toString().toRequestBody(jsonMediaType))
        .build()
    }

    val newId = createdJson.optString("id", "")
    if (newId.isBlank()) {
      throw IOException("Не удалось создать папку '$folderName' на Google Диске")
    }
    return newId
  }

  /**
   * Надёжная потоковая загрузка файла любого размера (от 0 байт до сотен ГБ) по протоколу Resumable Upload.
   * Поддерживает автодокачку с прерванного байта при обрыве связи и автообновление OAuth токена.
   */
  suspend fun uploadFileResumable(
    rootFolderName: String,
    relativeFolderPath: String,
    fileName: String,
    mimeType: String,
    totalBytes: Long,
    lastModifiedMs: Long,
    openStream: () -> InputStream,
    onBytesUploaded: (Long) -> Unit,
    checkActive: suspend () -> Unit
  ): String = withContext(Dispatchers.IO) {
    checkActive()
    var parentFolderId = ensureFolderHierarchy(rootFolderName, relativeFolderPath)

    var sessionAttempt = 0
    while (true) {
      checkActive()
      val sessionUri = try {
        initiateResumableSession(
          parentFolderId = parentFolderId,
          fileName = fileName,
          mimeType = mimeType,
          totalBytes = totalBytes,
          lastModifiedMs = lastModifiedMs
        )
      } catch (e: DriveFolderNotFoundException) {
        // Если кэшированная папка была удалена на Диске вручную — сбрасываем кэш папок и пересоздаём
        ledgerDb.clearFolderCache()
        parentFolderId = ensureFolderHierarchy(rootFolderName, relativeFolderPath)
        initiateResumableSession(
          parentFolderId = parentFolderId,
          fileName = fileName,
          mimeType = mimeType,
          totalBytes = totalBytes,
          lastModifiedMs = lastModifiedMs
        )
      }

      try {
        return@withContext transferChunksToSession(
          sessionUri = sessionUri,
          mimeType = mimeType,
          totalBytes = totalBytes,
          openStream = openStream,
          onBytesUploaded = onBytesUploaded,
          checkActive = checkActive
        )
      } catch (e: CancellationException) {
        throw e
      } catch (e: ResumableSessionExpiredException) {
        sessionAttempt++
        if (sessionAttempt > 3) throw e
        delay(2000L)
      }
    }
    @Suppress("UNREACHABLE_CODE")
    ""
  }

  private suspend fun initiateResumableSession(
    parentFolderId: String,
    fileName: String,
    mimeType: String,
    totalBytes: Long,
    lastModifiedMs: Long
  ): String {
    val safeMime = mimeType.ifBlank { "application/octet-stream" }
    val metadata = JSONObject().apply {
      put("name", fileName)
      put("parents", JSONArray().put(parentFolderId))
      if (lastModifiedMs > 0L) {
        put("modifiedTime", formatIso8601(lastModifiedMs))
      }
    }

    var attempt = 0
    var forceRefresh = false
    while (true) {
      val token = GoogleOAuthHelper.getValidAccessToken(appContext, forceRefresh)
      forceRefresh = false

      val reqBuilder = Request.Builder()
        .url("$DRIVE_UPLOAD_URL&fields=id")
        .header("Authorization", "Bearer $token")
        .header("X-Upload-Content-Type", safeMime)
        .post(metadata.toString().toRequestBody(jsonMediaType))

      if (totalBytes >= 0L) {
        reqBuilder.header("X-Upload-Content-Length", totalBytes.toString())
      }

      try {
        httpClient.newCall(reqBuilder.build()).execute().use { response ->
          val code = response.code
          if (code in 200..299) {
            val location = response.header("Location")
            if (!location.isNullOrBlank()) return location
            throw IOException("Google Drive не вернул заголовок Location для resumable-сессии")
          }
          val errBody = response.body?.string() ?: ""
          if (code == 401 && attempt < 2) {
            forceRefresh = true
            attempt++
            continue
          }
          if (code == 404 && errBody.contains("notFound", ignoreCase = true)) {
            throw DriveFolderNotFoundException("Родительская папка $parentFolderId не найдена")
          }
          if ((code == 429 || code == 403 || code in 500..599) && attempt < 6) {
            attempt++
            delay(backoffMs(attempt))
            continue
          }
          throw IOException("Ошибка старта загрузки '$fileName' (HTTP $code): $errBody")
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: DriveFolderNotFoundException) {
        throw e
      } catch (e: IOException) {
        if (attempt < 6) {
          attempt++
          delay(backoffMs(attempt))
        } else {
          throw e
        }
      }
    }
  }

  private suspend fun transferChunksToSession(
    sessionUri: String,
    mimeType: String,
    totalBytes: Long,
    openStream: () -> InputStream,
    onBytesUploaded: (Long) -> Unit,
    checkActive: suspend () -> Unit
  ): String {
    val contentMediaType = mimeType.ifBlank { "application/octet-stream" }.toMediaType()

    // Особый случай: пустой файл (0 байт)
    if (totalBytes == 0L) {
      var attempt = 0
      while (true) {
        checkActive()
        try {
          val req = Request.Builder()
            .url(sessionUri)
            .put(ByteArray(0).toRequestBody(contentMediaType, 0, 0))
            .header("Content-Range", "bytes */0")
            .build()
          httpClient.newCall(req).execute().use { resp ->
            val body = resp.body?.string() ?: ""
            if (resp.code in 200..201) {
              return JSONObject(body).optString("id", "ok")
            }
            if (resp.code == 404 || resp.code == 410) {
              throw ResumableSessionExpiredException("Сессия загрузки истекла (${resp.code})")
            }
            throw IOException("Ошибка загрузки пустого файла (${resp.code}): $body")
          }
        } catch (e: CancellationException) {
          throw e
        } catch (e: ResumableSessionExpiredException) {
          throw e
        } catch (e: IOException) {
          if (attempt < 5) {
            attempt++
            delay(backoffMs(attempt))
          } else {
            throw e
          }
        }
      }
    }

    var currentOffset = 0L
    val chunkBuffer = ByteArray(CHUNK_SIZE_BYTES)

    while (currentOffset < totalBytes) {
      checkActive()
      var retryCount = 0

      openStream().use { rawStream ->
        skipExactly(rawStream, currentOffset)

        while (currentOffset < totalBytes) {
          checkActive()
          val expectedThisChunk = minOf(CHUNK_SIZE_BYTES.toLong(), totalBytes - currentOffset).toInt()
          val bytesRead = readChunkFully(rawStream, chunkBuffer, expectedThisChunk)
          if (bytesRead <= 0) {
            throw IOException("Неожиданный конец файла на позиции $currentOffset из $totalBytes")
          }

          val endByteInclusive = currentOffset + bytesRead - 1
          val effectiveTotal = if (bytesRead < expectedThisChunk) {
            // Если размер файла уменьшился на лету
            currentOffset + bytesRead
          } else {
            totalBytes
          }

          val requestBody = object : RequestBody() {
            override fun contentType() = contentMediaType
            override fun contentLength(): Long = bytesRead.toLong()
            override fun writeTo(sink: BufferedSink) {
              val step = 64 * 1024
              var pos = 0
              while (pos < bytesRead) {
                val len = minOf(step, bytesRead - pos)
                sink.write(chunkBuffer, pos, len)
                sink.flush()
                pos += len
              }
            }
          }

          val putRequest = Request.Builder()
            .url(sessionUri)
            .header("Content-Range", "bytes $currentOffset-$endByteInclusive/$effectiveTotal")
            .put(requestBody)
            .build()

          try {
            httpClient.newCall(putRequest).execute().use { resp ->
              val code = resp.code
              when {
                code == 200 || code == 201 -> {
                  val respStr = resp.body?.string() ?: "{}"
                  onBytesUploaded((effectiveTotal - currentOffset).coerceAtLeast(0L))
                  val id = try {
                    JSONObject(respStr).optString("id", "uploaded")
                  } catch (_: Exception) {
                    "uploaded"
                  }
                  return id
                }

                code == 308 -> {
                  val rangeHeader = resp.header("Range")
                  val nextOffset = parseNextOffsetFromRange(rangeHeader, endByteInclusive + 1)
                  val advanced = (nextOffset - currentOffset).coerceAtLeast(0L)
                  onBytesUploaded(advanced)
                  if (nextOffset != endByteInclusive + 1) {
                    // Сервер принял меньше байт, чем отправлено — переоткрываем поток с нужного смещения
                    currentOffset = nextOffset
                    break
                  } else {
                    currentOffset = nextOffset
                    retryCount = 0
                  }
                }

                code == 404 || code == 410 -> {
                  throw ResumableSessionExpiredException("Сессия загрузки истекла ($code)")
                }

                code == 429 || code == 403 || code in 500..599 -> {
                  val errStr = resp.body?.string() ?: ""
                  if (code == 403 && errStr.contains("storageQuotaExceeded", ignoreCase = true)) {
                    throw IOException("На Google Диске закончилось свободное место (storageQuotaExceeded)!")
                  }
                  throw RecoverableChunkException("Временный ответ Google Drive HTTP $code")
                }

                else -> {
                  val errStr = resp.body?.string() ?: ""
                  throw IOException("Ошибка загрузки чанка HTTP $code: $errStr")
                }
              }
            }
          } catch (e: CancellationException) {
            throw e
          } catch (e: ResumableSessionExpiredException) {
            throw e
          } catch (e: Exception) {
            if (e is RecoverableChunkException || e is IOException) {
              retryCount++
              if (retryCount > 8) {
                throw IOException("Превышено число попыток докачки файла: ${e.localizedMessage}", e)
              }
              delay(backoffMs(retryCount))
              checkActive()
              // Спрашиваем у Google Drive, сколько байт он реально успел сохранить
              val probeResult = queryServerOffset(sessionUri, totalBytes)
              if (probeResult.completedFileId != null) {
                onBytesUploaded((totalBytes - currentOffset).coerceAtLeast(0L))
                return probeResult.completedFileId
              }
              val confirmedOffset = probeResult.nextOffset
              if (confirmedOffset > currentOffset) {
                onBytesUploaded(confirmedOffset - currentOffset)
              }
              currentOffset = confirmedOffset
              break // Выходим из use { rawStream }, чтобы переоткрыть файл с currentOffset
            } else {
              throw e
            }
          }
        }
      }
    }

    "uploaded"
  }

  private data class OffsetProbeResult(
    val nextOffset: Long,
    val completedFileId: String? = null
  )

  private suspend fun queryServerOffset(sessionUri: String, totalBytes: Long): OffsetProbeResult {
    var attempt = 0
    while (true) {
      try {
        val req = Request.Builder()
          .url(sessionUri)
          .header("Content-Range", "bytes */$totalBytes")
          .put(ByteArray(0).toRequestBody(null, 0, 0))
          .build()

        httpClient.newCall(req).execute().use { resp ->
          when (resp.code) {
            200, 201 -> {
              val body = resp.body?.string() ?: "{}"
              val id = try {
                JSONObject(body).optString("id", "uploaded")
              } catch (_: Exception) {
                "uploaded"
              }
              return OffsetProbeResult(totalBytes, completedFileId = id)
            }

            308 -> {
              val range = resp.header("Range")
              val next = if (range.isNullOrBlank()) 0L else parseNextOffsetFromRange(range, 0L)
              return OffsetProbeResult(next, completedFileId = null)
            }

            404, 410 -> throw ResumableSessionExpiredException("Сессия загрузки устарела (${resp.code})")
            else -> {
              if (attempt < 4) {
                attempt++
                delay(backoffMs(attempt))
              } else {
                return OffsetProbeResult(0L, null)
              }
            }
          }
        }
      } catch (e: ResumableSessionExpiredException) {
        throw e
      } catch (_: IOException) {
        if (attempt < 4) {
          attempt++
          delay(backoffMs(attempt))
        } else {
          return OffsetProbeResult(0L, null)
        }
      }
    }
  }

  private suspend fun executeAuthedJsonRequest(buildRequest: (token: String) -> Request): JSONObject {
    var attempt = 0
    var forceRefresh = false
    while (true) {
      val token = GoogleOAuthHelper.getValidAccessToken(appContext, forceRefresh)
      forceRefresh = false

      try {
        httpClient.newCall(buildRequest(token)).execute().use { response ->
          val bodyStr = response.body?.string() ?: "{}"
          val code = response.code
          if (code in 200..299) {
            return if (bodyStr.isBlank()) JSONObject() else JSONObject(bodyStr)
          }
          if (code == 401 && attempt < 2) {
            forceRefresh = true
            attempt++
            continue
          }
          if ((code == 429 || code == 403 || code in 500..599) && attempt < 5) {
            if (code == 403 && !bodyStr.contains("rateLimit", ignoreCase = true) &&
              !bodyStr.contains("userRateLimit", ignoreCase = true)
            ) {
              throw IOException("Доступ запрещён Google Drive API (403): $bodyStr")
            }
            attempt++
            delay(backoffMs(attempt))
            continue
          }
          throw IOException("Ошибка Google Drive API ($code): $bodyStr")
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: IOException) {
        if (attempt < 5 && e.message?.contains("Доступ запрещён") != true) {
          attempt++
          delay(backoffMs(attempt))
        } else {
          throw e
        }
      }
    }
  }

  private fun parseNextOffsetFromRange(rangeHeader: String?, fallback: Long): Long {
    if (rangeHeader.isNullOrBlank()) return fallback
    // Формат: bytes=0-8388607
    val dashIdx = rangeHeader.lastIndexOf('-')
    if (dashIdx < 0 || dashIdx + 1 >= rangeHeader.length) return fallback
    val lastByte = rangeHeader.substring(dashIdx + 1).trim().toLongOrNull() ?: return fallback
    return lastByte + 1L
  }

  private fun skipExactly(stream: InputStream, bytesToSkip: Long) {
    var remaining = bytesToSkip
    val scratch = ByteArray(64 * 1024)
    while (remaining > 0L) {
      val skipped = stream.skip(remaining)
      if (skipped > 0L) {
        remaining -= skipped
      } else {
        val read = stream.read(scratch, 0, minOf(scratch.size.toLong(), remaining).toInt())
        if (read < 0) throw IOException("Не удалось перемотать файл к позиции $bytesToSkip")
        remaining -= read
      }
    }
  }

  private fun readChunkFully(stream: InputStream, buffer: ByteArray, targetBytes: Int): Int {
    var totalRead = 0
    while (totalRead < targetBytes) {
      val read = stream.read(buffer, totalRead, targetBytes - totalRead)
      if (read < 0) break
      totalRead += read
    }
    return totalRead
  }

  private fun backoffMs(attempt: Int): Long {
    val base = (1000L shl attempt.coerceAtMost(5)).coerceAtMost(30_000L)
    val jitter = (Math.random() * 600).toLong()
    return base + jitter
  }

  private fun formatIso8601(epochMs: Long): String {
    val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
    sdf.timeZone = TimeZone.getTimeZone("UTC")
    return sdf.format(Date(epochMs))
  }

  private class RecoverableChunkException(message: String) : IOException(message)
  private class ResumableSessionExpiredException(message: String) : IOException(message)
  private class DriveFolderNotFoundException(message: String) : IOException(message)
}
