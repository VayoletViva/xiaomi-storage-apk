package com.backup.drivefull.drive

import android.content.Context
import android.net.Uri
import android.util.Base64
import com.backup.drivefull.data.BackupPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

sealed class OAuthFlowStatus {
  data object Idle : OAuthFlowStatus()
  data class WaitingForBrowser(val authUrl: String, val redirectUri: String) : OAuthFlowStatus()
  data object ExchangingCode : OAuthFlowStatus()
  data class Success(val email: String) : OAuthFlowStatus()
  data class Error(val message: String) : OAuthFlowStatus()
}

object GoogleOAuthHelper {

  private const val AUTH_ENDPOINT = "https://accounts.google.com/o/oauth2/v2/auth"
  private const val TOKEN_ENDPOINT = "https://oauth2.googleapis.com/token"
  private const val DRIVE_SCOPE = "https://www.googleapis.com/auth/drive"

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val refreshMutex = Mutex()

  private val httpClient = OkHttpClient.Builder()
    .connectTimeout(30, TimeUnit.SECONDS)
    .readTimeout(30, TimeUnit.SECONDS)
    .writeTimeout(30, TimeUnit.SECONDS)
    .build()

  private val _flowStatus = MutableStateFlow<OAuthFlowStatus>(OAuthFlowStatus.Idle)
  val flowStatus: StateFlow<OAuthFlowStatus> = _flowStatus.asStateFlow()

  @Volatile
  private var activeServerSocket: ServerSocket? = null
  private var activeServerJob: Job? = null

  @Volatile
  private var pendingRedirectUri: String = ""

  @Volatile
  private var pendingCodeVerifier: String = ""

  fun resetFlowStatus() {
    _flowStatus.value = OAuthFlowStatus.Idle
  }

  /**
   * Запускает локальный HTTP-сервер на 127.0.0.1:<свободный_порт>,
   * генерирует PKCE-ссылку авторизации Google OAuth 2.0 (для Desktop App Client ID)
   * и ожидает редиректа из браузера телефона.
   */
  fun startLoopbackOAuth(context: Context, clientId: String, clientSecret: String): String {
    val prefs = BackupPreferences(context)
    prefs.clientId = clientId.trim()
    prefs.clientSecret = clientSecret.trim()

    stopLoopbackServer()

    val serverSocket = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
    serverSocket.soTimeout = 300_000 // 5 минут ожидания входа в браузере
    activeServerSocket = serverSocket

    val port = serverSocket.localPort
    val redirectUri = "http://127.0.0.1:$port/callback"
    val codeVerifier = generateCodeVerifier()
    val codeChallenge = generateCodeChallenge(codeVerifier)

    pendingRedirectUri = redirectUri
    pendingCodeVerifier = codeVerifier

    val authUrl = Uri.parse(AUTH_ENDPOINT).buildUpon()
      .appendQueryParameter("client_id", clientId.trim())
      .appendQueryParameter("redirect_uri", redirectUri)
      .appendQueryParameter("response_type", "code")
      .appendQueryParameter("scope", DRIVE_SCOPE)
      .appendQueryParameter("access_type", "offline")
      .appendQueryParameter("prompt", "consent")
      .appendQueryParameter("code_challenge", codeChallenge)
      .appendQueryParameter("code_challenge_method", "S256")
      .build()
      .toString()

    _flowStatus.value = OAuthFlowStatus.WaitingForBrowser(authUrl, redirectUri)

    activeServerJob = scope.launch {
      try {
        val socket = serverSocket.accept()
        socket.use { client ->
          val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.UTF_8))
          val requestLine = reader.readLine() ?: ""
          // Пример: GET /callback?code=4/0A...&scope=... HTTP/1.1
          val pathPart = requestLine.split(" ").getOrNull(1) ?: "/"
          val callbackUri = Uri.parse("http://127.0.0.1$pathPart")
          val code = callbackUri.getQueryParameter("code")
          val error = callbackUri.getQueryParameter("error")

          val htmlBody = if (!code.isNullOrBlank()) {
            """
            <!DOCTYPE html>
            <html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
            <title>Drive Полный Бэкап</title></head>
            <body style="font-family:sans-serif;text-align:center;padding:40px 20px;background:#111827;color:#F9FAFB;">
              <h2 style="color:#34D399;">Авторизация успешна!</h2>
              <p>Доступ к Google Диску получен. Теперь просто вернитесь в приложение <b>Drive Полный Бэкап</b>.</p>
            </body></html>
            """.trimIndent()
          } else {
            """
            <!DOCTYPE html>
            <html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
            <title>Ошибка авторизации</title></head>
            <body style="font-family:sans-serif;text-align:center;padding:40px 20px;">
              <h2 style="color:#EF4444;">Ошибка входа: ${error ?: "код не получен"}</h2>
              <p>Вернитесь в приложение и попробуйте снова.</p>
            </body></html>
            """.trimIndent()
          }

          val bodyBytes = htmlBody.toByteArray(Charsets.UTF_8)
          val responseHeader =
            "HTTP/1.1 200 OK\r\n" +
              "Content-Type: text/html; charset=utf-8\r\n" +
              "Content-Length: ${bodyBytes.size}\r\n" +
              "Connection: close\r\n\r\n"
          val out = client.getOutputStream()
          out.write(responseHeader.toByteArray(Charsets.UTF_8))
          out.write(bodyBytes)
          out.flush()

          if (!code.isNullOrBlank()) {
            _flowStatus.value = OAuthFlowStatus.ExchangingCode
            exchangeCodeAndVerify(context.applicationContext, code, redirectUri, codeVerifier)
          } else {
            _flowStatus.value = OAuthFlowStatus.Error("Google вернул ошибку: ${error ?: "пустой код"}")
          }
        }
      } catch (e: Exception) {
        if (_flowStatus.value is OAuthFlowStatus.WaitingForBrowser) {
          _flowStatus.value = OAuthFlowStatus.Error(
            "Ожидание ответа из браузера прервано (${e.localizedMessage ?: "таймаут"}). " +
              "Вы можете вставить скопированную ссылку http://127.0.0.1... или код вручную."
          )
        }
      } finally {
        try {
          serverSocket.close()
        } catch (_: Exception) {
        }
      }
    }

    return authUrl
  }

  fun stopLoopbackServer() {
    try {
      activeServerSocket?.close()
    } catch (_: Exception) {
    }
    activeServerSocket = null
    activeServerJob?.cancel()
    activeServerJob = null
  }

  /**
   * Если пользователь скопировал URL редиректа (http://127.0.0.1:.../callback?code=...)
   * или сам код авторизации с ПК/браузера — обмениваем его вручную.
   */
  suspend fun exchangeManualCodeOrUrl(
    context: Context,
    rawInput: String
  ): Result<DriveQuotaInfo> = withContext(Dispatchers.IO) {
    val trimmed = rawInput.trim()
    val extractedCode = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
      Uri.parse(trimmed).getQueryParameter("code")
        ?: return@withContext Result.failure(IllegalArgumentException("В указанной ссылке не найден параметр code="))
    } else {
      trimmed
    }

    val redirectUri = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
      val parsed = Uri.parse(trimmed)
      "${parsed.scheme}://${parsed.authority}${parsed.path ?: ""}"
    } else if (pendingRedirectUri.isNotBlank()) {
      pendingRedirectUri
    } else {
      "http://127.0.0.1"
    }

    stopLoopbackServer()
    _flowStatus.value = OAuthFlowStatus.ExchangingCode
    exchangeCodeAndVerify(context.applicationContext, extractedCode, redirectUri, pendingCodeVerifier)
  }

  private suspend fun exchangeCodeAndVerify(
    context: Context,
    code: String,
    redirectUri: String,
    codeVerifier: String
  ): Result<DriveQuotaInfo> {
    return try {
      val prefs = BackupPreferences(context)
      val formBuilder = FormBody.Builder()
        .add("code", code)
        .add("client_id", prefs.clientId)
        .add("redirect_uri", redirectUri)
        .add("grant_type", "authorization_code")

      if (prefs.clientSecret.isNotBlank()) {
        formBuilder.add("client_secret", prefs.clientSecret)
      }
      if (codeVerifier.isNotBlank()) {
        formBuilder.add("code_verifier", codeVerifier)
      }

      val request = Request.Builder()
        .url(TOKEN_ENDPOINT)
        .post(formBuilder.build())
        .build()

      httpClient.newCall(request).execute().use { response ->
        val bodyStr = response.body?.string() ?: ""
        if (!response.isSuccessful) {
          throw IOException("Ошибка обмена кода (${response.code}): $bodyStr")
        }
        val json = JSONObject(bodyStr)
        val accessToken = json.optString("access_token", "")
        val refreshToken = json.optString("refresh_token", "")
        val expiresInSec = json.optLong("expires_in", 3500L)

        if (accessToken.isBlank()) {
          throw IOException("Google не вернул access_token: $bodyStr")
        }

        prefs.accessToken = accessToken
        if (refreshToken.isNotBlank()) {
          prefs.refreshToken = refreshToken
        }
        prefs.tokenExpiryMs = System.currentTimeMillis() + expiresInSec * 1000L
      }

      val driveClient = GoogleDriveClient(context)
      val quota = driveClient.fetchDriveQuota()
      prefs.accountEmail = quota.email
      prefs.driveTotalBytes = quota.totalBytes
      prefs.driveUsedBytes = quota.usedBytes

      _flowStatus.value = OAuthFlowStatus.Success(quota.email)
      Result.success(quota)
    } catch (e: Exception) {
      val msg = e.localizedMessage ?: "Неизвестная ошибка авторизации"
      _flowStatus.value = OAuthFlowStatus.Error(msg)
      Result.failure(e)
    }
  }

  /**
   * Сохраняет введённые вручную токены (например из Google OAuth Playground) и проверяет подключение к Диску.
   */
  suspend fun saveDirectTokensAndVerify(
    context: Context,
    accessToken: String,
    refreshToken: String,
    clientId: String,
    clientSecret: String
  ): Result<DriveQuotaInfo> = withContext(Dispatchers.IO) {
    try {
      val prefs = BackupPreferences(context)
      if (clientId.isNotBlank()) prefs.clientId = clientId.trim()
      if (clientSecret.isNotBlank()) prefs.clientSecret = clientSecret.trim()
      if (refreshToken.isNotBlank()) prefs.refreshToken = refreshToken.trim()

      if (accessToken.isNotBlank()) {
        prefs.accessToken = accessToken.trim()
        // Если задан прямой access_token без точного времени истечения — считаем валидным 50 минут
        prefs.tokenExpiryMs = System.currentTimeMillis() + 50 * 60 * 1000L
      } else if (refreshToken.isNotBlank() && clientId.isNotBlank()) {
        prefs.accessToken = ""
        prefs.tokenExpiryMs = 0L
        getValidAccessToken(context, forceRefresh = true)
      } else {
        throw IllegalArgumentException("Введите Access Token либо связку Client ID + Refresh Token")
      }

      val quota = GoogleDriveClient(context).fetchDriveQuota()
      prefs.accountEmail = quota.email
      prefs.driveTotalBytes = quota.totalBytes
      prefs.driveUsedBytes = quota.usedBytes
      _flowStatus.value = OAuthFlowStatus.Success(quota.email)
      Result.success(quota)
    } catch (e: Exception) {
      Result.failure(e)
    }
  }

  /**
   * Возвращает актуальный Access Token, автоматически обновляя его по Refresh Token за 5 минут до истечения
   * или при принудительном обновлении после HTTP 401.
   */
  suspend fun getValidAccessToken(context: Context, forceRefresh: Boolean = false): String {
    return refreshMutex.withLock {
      val prefs = BackupPreferences(context)
      val now = System.currentTimeMillis()
      val currentAccess = prefs.accessToken

      if (!forceRefresh && currentAccess.isNotBlank()) {
        val notExpiringSoon = prefs.tokenExpiryMs == 0L || (now + 5 * 60 * 1000L < prefs.tokenExpiryMs)
        if (notExpiringSoon || !prefs.hasAutoRefreshCapability()) {
          return@withLock currentAccess
        }
      }

      if (!prefs.hasAutoRefreshCapability()) {
        if (currentAccess.isNotBlank() && !forceRefresh) {
          return@withLock currentAccess
        }
        throw IOException(
          "Срок действия Access Token истёк, а Refresh Token + Client ID не указаны. " +
            "Пожалуйста, обновите токен или войдите через Client ID + Client Secret."
        )
      }

      withContext(Dispatchers.IO) {
        val formBuilder = FormBody.Builder()
          .add("client_id", prefs.clientId)
          .add("refresh_token", prefs.refreshToken)
          .add("grant_type", "refresh_token")

        if (prefs.clientSecret.isNotBlank()) {
          formBuilder.add("client_secret", prefs.clientSecret)
        }

        val request = Request.Builder()
          .url(TOKEN_ENDPOINT)
          .post(formBuilder.build())
          .build()

        httpClient.newCall(request).execute().use { response ->
          val bodyStr = response.body?.string() ?: ""
          if (!response.isSuccessful) {
            throw IOException("Не удалось обновить токен Google (${response.code}): $bodyStr")
          }
          val json = JSONObject(bodyStr)
          val newToken = json.optString("access_token", "")
          val expiresIn = json.optLong("expires_in", 3500L)
          if (newToken.isBlank()) {
            throw IOException("Пустой access_token при обновлении: $bodyStr")
          }
          prefs.accessToken = newToken
          prefs.tokenExpiryMs = System.currentTimeMillis() + expiresIn * 1000L
          newToken
        }
      }
    }
  }

  private fun generateCodeVerifier(): String {
    val bytes = ByteArray(48)
    SecureRandom().nextBytes(bytes)
    return Base64.encodeToString(
      bytes,
      Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
    )
  }

  private fun generateCodeChallenge(verifier: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
    return Base64.encodeToString(
      digest,
      Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
    )
  }
}
