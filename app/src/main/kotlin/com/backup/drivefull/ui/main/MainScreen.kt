package com.backup.drivefull.ui.main

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.backup.drivefull.backup.BackupPhase
import com.backup.drivefull.backup.BackupScanner
import com.backup.drivefull.backup.BackupStateHolder
import com.backup.drivefull.backup.FormatUtils
import com.backup.drivefull.data.BackupPreferences
import com.backup.drivefull.data.UploadLedgerDb
import com.backup.drivefull.drive.GoogleDriveClient
import com.backup.drivefull.drive.GoogleOAuthHelper
import com.backup.drivefull.drive.OAuthFlowStatus
import com.backup.drivefull.service.BackupForegroundService
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen() {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  val snackbarHostState = remember { SnackbarHostState() }
  val prefs = remember { BackupPreferences(context) }
  val ledgerDb = remember { UploadLedgerDb.getInstance(context) }

  val progressState by BackupStateHolder.state.collectAsState()
  val oauthStatus by GoogleOAuthHelper.flowStatus.collectAsState()

  // Состояние разрешений
  var hasAllFilesAccess by remember { mutableStateOf(checkAllFilesPermission(context)) }
  var isBatteryUnrestricted by remember { mutableStateOf(checkBatteryIgnored(context)) }
  var hasPersonalPerms by remember { mutableStateOf(checkPersonalPermissions(context)) }
  var ledgerCount by remember { mutableIntStateOf(ledgerDb.countUploadedFiles()) }

  // Поля Google Drive OAuth
  var authTabIndex by remember { mutableIntStateOf(0) }
  var clientId by remember { mutableStateOf(prefs.clientId) }
  var clientSecret by remember { mutableStateOf(prefs.clientSecret) }
  var showSecrets by remember { mutableStateOf(false) }
  var showGuide by remember { mutableStateOf(false) }
  var manualCallbackInput by remember { mutableStateOf("") }

  var directAccessToken by remember { mutableStateOf(prefs.accessToken) }
  var directRefreshToken by remember { mutableStateOf(prefs.refreshToken) }
  var isCheckingAuth by remember { mutableStateOf(false) }

  var connectedEmail by remember { mutableStateOf(prefs.accountEmail) }
  var driveTotalBytes by remember { mutableLongStateOf(prefs.driveTotalBytes) }
  var driveUsedBytes by remember { mutableLongStateOf(prefs.driveUsedBytes) }

  // Настройки бэкапа
  var driveRootFolder by remember { mutableStateOf(prefs.driveRootFolderName) }
  var includeStorage by remember { mutableStateOf(prefs.includeStorage) }
  var includeHidden by remember { mutableStateOf(prefs.includeHiddenFiles) }
  var includeApks by remember { mutableStateOf(prefs.includeApks) }
  var includeContacts by remember { mutableStateOf(prefs.includeContacts) }
  var includeSmsCalls by remember { mutableStateOf(prefs.includeSmsCalls) }
  var useRootData by remember { mutableStateOf(prefs.useRootData) }
  var wifiOnly by remember { mutableStateOf(prefs.wifiOnly) }
  var parallelWorkers by remember { mutableIntStateOf(prefs.parallelWorkers) }
  var safUris by remember { mutableStateOf(prefs.safFolderUris.toList()) }

  var isPreScanning by remember { mutableStateOf(false) }
  var showResetDialog by remember { mutableStateOf(false) }

  fun refreshSystemStatus() {
    hasAllFilesAccess = checkAllFilesPermission(context)
    isBatteryUnrestricted = checkBatteryIgnored(context)
    hasPersonalPerms = checkPersonalPermissions(context)
    connectedEmail = prefs.accountEmail
    driveTotalBytes = prefs.driveTotalBytes
    driveUsedBytes = prefs.driveUsedBytes
    ledgerCount = ledgerDb.countUploadedFiles()
  }

  val lifecycleOwner = LocalLifecycleOwner.current
  DisposableEffect(lifecycleOwner) {
    val observer = LifecycleEventObserver { _, event ->
      if (event == Lifecycle.Event.ON_RESUME) {
        refreshSystemStatus()
      }
    }
    lifecycleOwner.lifecycle.addObserver(observer)
    onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
  }

  LaunchedEffect(oauthStatus) {
    if (oauthStatus is OAuthFlowStatus.Success) {
      refreshSystemStatus()
      directAccessToken = prefs.accessToken
      directRefreshToken = prefs.refreshToken
      snackbarHostState.showSnackbar("Google Диск успешно подключён (${prefs.accountEmail})!")
    } else if (oauthStatus is OAuthFlowStatus.Error) {
      val msg = (oauthStatus as OAuthFlowStatus.Error).message
      snackbarHostState.showSnackbar(msg)
    }
  }

  LaunchedEffect(progressState.uploadedFiles, progressState.phase) {
    ledgerCount = ledgerDb.countUploadedFiles()
  }

  val runtimePermissionsLauncher = rememberLauncherForActivityResult(
    contract = ActivityResultContracts.RequestMultiplePermissions()
  ) {
    refreshSystemStatus()
  }

  val safPickerLauncher = rememberLauncherForActivityResult(
    contract = ActivityResultContracts.OpenDocumentTree()
  ) { uri: Uri? ->
    if (uri != null) {
      try {
        context.contentResolver.takePersistableUriPermission(
          uri,
          Intent.FLAG_GRANT_READ_URI_PERMISSION
        )
      } catch (_: Exception) {
      }
      prefs.addSafFolderUri(uri.toString())
      safUris = prefs.safFolderUris.toList()
    }
  }

  val isServiceBusy = progressState.phase == BackupPhase.SCANNING ||
    progressState.phase == BackupPhase.UPLOADING ||
    progressState.phase == BackupPhase.PAUSED ||
    progressState.phase == BackupPhase.WAITING_FOR_WIFI

  Scaffold(
    topBar = {
      TopAppBar(
        title = {
          Column {
            Text(
              text = "Drive Полный Бэкап",
              fontWeight = FontWeight.Bold,
              fontSize = 19.sp
            )
            Text(
              text = "Сохранение всех несистемных данных перед прошивкой",
              fontSize = 12.sp,
              color = MaterialTheme.colorScheme.onSurfaceVariant
            )
          }
        },
        colors = TopAppBarDefaults.topAppBarColors(
          containerColor = MaterialTheme.colorScheme.surface
        )
      )
    },
    snackbarHost = { SnackbarHost(snackbarHostState) }
  ) { innerPadding ->
    Column(
      modifier = Modifier
        .fillMaxSize()
        .padding(innerPadding)
        .verticalScroll(rememberScrollState())
        .padding(horizontal = 16.dp, vertical = 12.dp),
      verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {

      // ==================== КАРТОЧКА 1: РАЗРЕШЕНИЯ И ФОН ====================
      Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
      ) {
        Column(
          modifier = Modifier.padding(16.dp),
          verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
          Text(
            text = "1. Доступ к файлам и защита от сна",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold
          )
          Text(
            text = "Выдайте все 3 пункта, чтобы приложение увидело абсолютно все файлы памяти и не закрылось системой при выключенном экране.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
          )

          PermissionRow(
            title = "Полный доступ ко всем файлам",
            subtitle = if (hasAllFilesAccess) "Выдано — все папки памяти доступны" else "Требуется для чтения всей памяти телефона",
            granted = hasAllFilesAccess,
            buttonText = "Выдать",
            onClick = { requestAllFilesPermission(context, runtimePermissionsLauncher) }
          )

          PermissionRow(
            title = "Работа в фоне без ограничений",
            subtitle = if (isBatteryUnrestricted) "Выдано — система не усыпит загрузку" else "Отключает убийство процесса при долгой загрузке",
            granted = isBatteryUnrestricted,
            buttonText = "Отключить сон",
            onClick = { requestIgnoreBatteryOptimizations(context) }
          )

          PermissionRow(
            title = "Контакты, SMS, звонки и уведомления",
            subtitle = if (hasPersonalPerms) "Выдано — экспорт VCF и SMS активен" else "Для сохранения контактов, SMS и показа прогресса",
            granted = hasPersonalPerms,
            buttonText = "Разрешить",
            onClick = {
              val perms = mutableListOf(
                Manifest.permission.READ_CONTACTS,
                Manifest.permission.READ_SMS,
                Manifest.permission.READ_CALL_LOG
              )
              if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                perms.add(Manifest.permission.POST_NOTIFICATIONS)
              }
              if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                perms.add(Manifest.permission.READ_EXTERNAL_STORAGE)
              }
              runtimePermissionsLauncher.launch(perms.toTypedArray())
            }
          )
        }
      }

      // ==================== КАРТОЧКА 2: GOOGLE ДИСК (5 ТБ) ====================
      Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
      ) {
        Column(
          modifier = Modifier.padding(16.dp),
          verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
          Text(
            text = "2. Подключение к Google Диску",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold
          )

          if (connectedEmail.isNotBlank()) {
            OutlinedCard(
              modifier = Modifier.fillMaxWidth(),
              colors = CardDefaults.outlinedCardColors(
                containerColor = Color(0xFF064E3B).copy(alpha = 0.16f)
              )
            ) {
              Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
              ) {
                Text(
                  text = "✓ Подключено: $connectedEmail",
                  fontWeight = FontWeight.Bold,
                  color = MaterialTheme.colorScheme.primary
                )

                val freeText = if (driveTotalBytes > 0L) {
                  val free = (driveTotalBytes - driveUsedBytes).coerceAtLeast(0L)
                  "Занято: ${FormatUtils.formatBytes(driveUsedBytes)} из ${FormatUtils.formatBytes(driveTotalBytes)} " +
                    "(Свободно: ${FormatUtils.formatBytes(free)})"
                } else {
                  "Занято: ${FormatUtils.formatBytes(driveUsedBytes)} (Безлимитный / Workspace Диск)"
                }
                Text(text = freeText, style = MaterialTheme.typography.bodySmall)

                if (driveTotalBytes > 0L) {
                  val usedRatio = (driveUsedBytes.toDouble() / driveTotalBytes.toDouble()).toFloat().coerceIn(0f, 1f)
                  LinearProgressIndicator(
                    progress = { usedRatio },
                    modifier = Modifier
                      .fillMaxWidth()
                      .height(6.dp)
                      .clip(RoundedCornerShape(3.dp))
                  )
                }

                val autoRefreshOk = prefs.hasAutoRefreshCapability()
                Text(
                  text = if (autoRefreshOk) {
                    "✓ Автообновление токена активно (загрузка может идти хоть сутки без обрывов)"
                  } else {
                    "⚠ Указан только временный Access Token (~1 час). Для больших объёмов добавьте Refresh Token + Client ID."
                  },
                  fontSize = 11.sp,
                  color = if (autoRefreshOk) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error
                )

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                  OutlinedButton(
                    enabled = !isCheckingAuth,
                    onClick = {
                      isCheckingAuth = true
                      scope.launch {
                        runCatching { GoogleDriveClient(context).fetchDriveQuota() }
                          .onSuccess { q ->
                            prefs.accountEmail = q.email
                            prefs.driveTotalBytes = q.totalBytes
                            prefs.driveUsedBytes = q.usedBytes
                            refreshSystemStatus()
                            snackbarHostState.showSnackbar("Квота обновлена!")
                          }
                          .onFailure { e ->
                            snackbarHostState.showSnackbar("Ошибка проверки: ${e.localizedMessage}")
                          }
                        isCheckingAuth = false
                      }
                    }
                  ) {
                    Text("Обновить место")
                  }

                  TextButton(
                    enabled = !isServiceBusy,
                    onClick = {
                      prefs.clearAuth()
                      GoogleOAuthHelper.resetFlowStatus()
                      directAccessToken = ""
                      directRefreshToken = ""
                      refreshSystemStatus()
                    }
                  ) {
                    Text("Выйти")
                  }
                }
              }
            }
          }

          TabRow(selectedTabIndex = authTabIndex) {
            Tab(
              selected = authTabIndex == 0,
              onClick = { authTabIndex = 0 },
              text = { Text("Client ID + Браузер", fontSize = 12.sp) }
            )
            Tab(
              selected = authTabIndex == 1,
              onClick = { authTabIndex = 1 },
              text = { Text("Токены вручную", fontSize = 12.sp) }
            )
          }

          if (authTabIndex == 0) {
            Text(
              text = "Рекомендуемый режим для 5 ТБ: вставьте OAuth Client ID и Client Secret (тип «Приложение для ПК / Desktop app» из Google Cloud Console) и нажмите «Войти через браузер».",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            TextButton(onClick = { showGuide = !showGuide }) {
              Text(if (showGuide) "▲ Скрыть шпаргалку (где взять Client ID за 1 мин)" else "▼ Где взять Client ID и Secret за 1 минуту?")
            }

            AnimatedVisibility(visible = showGuide) {
              OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                  modifier = Modifier.padding(12.dp),
                  verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                  Text("1. Откройте console.cloud.google.com → создайте проект.", fontSize = 12.sp)
                  Text("2. Включите «Google Drive API» в разделе APIs & Services → Library.", fontSize = 12.sp)
                  Text("3. В OAuth consent screen выберите External и добавьте свою почту в Test users.", fontSize = 12.sp)
                  Text("4. В Credentials → Create Credentials → OAuth client ID выберите тип «Desktop app» (Приложение для ПК) — SHA-1 не нужен!", fontSize = 12.sp)
                  Text("5. Скопируйте Client ID и Client Secret в поля ниже и нажмите «Войти через браузер».", fontSize = 12.sp)
                }
              }
            }

            OutlinedTextField(
              value = clientId,
              onValueChange = {
                clientId = it
                prefs.clientId = it
              },
              label = { Text("OAuth Client ID (…apps.googleusercontent.com)") },
              singleLine = true,
              modifier = Modifier.fillMaxWidth()
            )

            OutlinedTextField(
              value = clientSecret,
              onValueChange = {
                clientSecret = it
                prefs.clientSecret = it
              },
              label = { Text("Client Secret (GOCSPX-…)") },
              singleLine = true,
              visualTransformation = if (showSecrets) VisualTransformation.None else PasswordVisualTransformation(),
              trailingIcon = {
                TextButton(onClick = { showSecrets = !showSecrets }) {
                  Text(if (showSecrets) "Скрыть" else "Показ.", fontSize = 11.sp)
                }
              },
              modifier = Modifier.fillMaxWidth()
            )

            Button(
              enabled = clientId.isNotBlank() && !isServiceBusy,
              onClick = {
                try {
                  val authUrl = GoogleOAuthHelper.startLoopbackOAuth(context, clientId, clientSecret)
                  val browserIntent = Intent(Intent.ACTION_VIEW, Uri.parse(authUrl))
                  context.startActivity(browserIntent)
                } catch (e: Exception) {
                  scope.launch {
                    snackbarHostState.showSnackbar("Ошибка запуска авторизации: ${e.localizedMessage}")
                  }
                }
              },
              modifier = Modifier.fillMaxWidth()
            ) {
              Text("Войти в Google через браузер")
            }

            if (oauthStatus is OAuthFlowStatus.WaitingForBrowser || manualCallbackInput.isNotBlank()) {
              Text(
                text = "Ожидание подтверждения в браузере... Если браузер не перенаправил автоматически — скопируйте адресную строку (http://127.0.0.1...) после входа и вставьте сюда:",
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
              )
              OutlinedTextField(
                value = manualCallbackInput,
                onValueChange = { manualCallbackInput = it },
                label = { Text("Ссылка http://127.0.0.1... или код (необязательно)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
              )
              if (manualCallbackInput.isNotBlank()) {
                OutlinedButton(
                  onClick = {
                    scope.launch {
                      isCheckingAuth = true
                      GoogleOAuthHelper.exchangeManualCodeOrUrl(context, manualCallbackInput)
                        .onSuccess {
                          manualCallbackInput = ""
                          refreshSystemStatus()
                        }
                        .onFailure { e ->
                          snackbarHostState.showSnackbar("Ошибка обмена кода: ${e.localizedMessage}")
                        }
                      isCheckingAuth = false
                    }
                  },
                  modifier = Modifier.fillMaxWidth()
                ) {
                  Text("Подтвердить код вручную")
                }
              }
            }
          } else {
            Text(
              text = "Быстрый ввод токенов (например из developers.google.com/oauthplayground с разрешением https://www.googleapis.com/auth/drive).",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            OutlinedTextField(
              value = directAccessToken,
              onValueChange = { directAccessToken = it },
              label = { Text("Access Token (ya29.…)") },
              singleLine = true,
              modifier = Modifier.fillMaxWidth()
            )

            OutlinedTextField(
              value = directRefreshToken,
              onValueChange = { directRefreshToken = it },
              label = { Text("Refresh Token (1//0… — для автообновления)") },
              singleLine = true,
              modifier = Modifier.fillMaxWidth()
            )

            OutlinedTextField(
              value = clientId,
              onValueChange = {
                clientId = it
                prefs.clientId = it
              },
              label = { Text("Client ID (если используете Refresh Token)") },
              singleLine = true,
              modifier = Modifier.fillMaxWidth()
            )

            OutlinedTextField(
              value = clientSecret,
              onValueChange = {
                clientSecret = it
                prefs.clientSecret = it
              },
              label = { Text("Client Secret (если используете Refresh Token)") },
              singleLine = true,
              visualTransformation = if (showSecrets) VisualTransformation.None else PasswordVisualTransformation(),
              modifier = Modifier.fillMaxWidth()
            )

            Button(
              enabled = !isCheckingAuth && (directAccessToken.isNotBlank() || directRefreshToken.isNotBlank()),
              onClick = {
                isCheckingAuth = true
                scope.launch {
                  GoogleOAuthHelper.saveDirectTokensAndVerify(
                    context = context,
                    accessToken = directAccessToken,
                    refreshToken = directRefreshToken,
                    clientId = clientId,
                    clientSecret = clientSecret
                  ).onSuccess { q ->
                    refreshSystemStatus()
                    snackbarHostState.showSnackbar("Подключено к ${q.email}!")
                  }.onFailure { e ->
                    snackbarHostState.showSnackbar("Ошибка проверки токена: ${e.localizedMessage}")
                  }
                  isCheckingAuth = false
                }
              },
              modifier = Modifier.fillMaxWidth()
            ) {
              Text(if (isCheckingAuth) "Проверка подключения..." else "Сохранить и проверить Google Диск")
            }
          }
        }
      }

      // ==================== КАРТОЧКА 3: ЧТО СОХРАНЯЕМ ====================
      Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
      ) {
        Column(
          modifier = Modifier.padding(16.dp),
          verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
          Text(
            text = "3. Настройки полного бэкапа",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold
          )

          OutlinedTextField(
            value = driveRootFolder,
            onValueChange = {
              driveRootFolder = it
              prefs.driveRootFolderName = it
            },
            enabled = !isServiceBusy,
            label = { Text("Имя корневой папки на Google Диске") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
          )

          BackupOptionCheckbox(
            checked = includeStorage,
            enabled = !isServiceBusy,
            title = "Вся внутренняя память и SD-карты",
            subtitle = "Фото, 4K-видео, DCIM, Download, Документы, Музыка, Записи, Telegram, WhatsApp (Android/media) и все ваши папки",
            onCheckedChange = {
              includeStorage = it
              prefs.includeStorage = it
            }
          )

          BackupOptionCheckbox(
            checked = includeHidden,
            enabled = !isServiceBusy && includeStorage,
            title = "Включать скрытые файлы (с точкой .)",
            subtitle = "Конфиги и скрытые папки пользователя (кэш миниатюр .thumbnails и корзина исключаются автоматически)",
            onCheckedChange = {
              includeHidden = it
              prefs.includeHiddenFiles = it
            }
          )

          BackupOptionCheckbox(
            checked = includeApks,
            enabled = !isServiceBusy,
            title = "Все установленные приложения (APK + Split APK)",
            subtitle = "Сохранит установочные APK всех ваших приложений (кроме системных) + текстовый список версий",
            onCheckedChange = {
              includeApks = it
              prefs.includeApks = it
            }
          )

          BackupOptionCheckbox(
            checked = includeContacts,
            enabled = !isServiceBusy,
            title = "Контакты телефонной книги (contacts.vcf)",
            subtitle = "Стандартный файл vCard — импортируется обратно в 1 нажатие после перепрошивки",
            onCheckedChange = {
              includeContacts = it
              prefs.includeContacts = it
            }
          )

          BackupOptionCheckbox(
            checked = includeSmsCalls,
            enabled = !isServiceBusy,
            title = "SMS-сообщения и история звонков (JSON)",
            subtitle = "Полный архив переписок SMS и журнала вызовов",
            onCheckedChange = {
              includeSmsCalls = it
              prefs.includeSmsCalls = it
            }
          )

          HorizontalDivider()

          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
          ) {
            Column(modifier = Modifier.weight(1f)) {
              Text("Root-режим (/data/data и Android/data)", fontWeight = FontWeight.Medium, fontSize = 14.sp)
              Text(
                "Только если сейчас уже установлен Magisk / KernelSU — упакует внутренние данные приложений в .tar.gz",
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
              )
            }
            Switch(
              checked = useRootData,
              enabled = !isServiceBusy,
              onCheckedChange = { enabled ->
                if (enabled) {
                  scope.launch {
                    val rooted = BackupScanner.isRootAvailable()
                    if (rooted) {
                      useRootData = true
                      prefs.useRootData = true
                      snackbarHostState.showSnackbar("Root-доступ подтверждён!")
                    } else {
                      useRootData = false
                      prefs.useRootData = false
                      snackbarHostState.showSnackbar("Root (su) не обнаружен. Будут сохранены все данные, доступные без Root.")
                    }
                  }
                } else {
                  useRootData = false
                  prefs.useRootData = false
                }
              }
            )
          }

          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
          ) {
            Column(modifier = Modifier.weight(1f)) {
              Text("Загружать только по Wi-Fi", fontWeight = FontWeight.Medium, fontSize = 14.sp)
              Text(
                "Автопауза при обрыве Wi-Fi, чтобы не расходовать мобильный трафик",
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
              )
            }
            Switch(
              checked = wifiOnly,
              enabled = !isServiceBusy,
              onCheckedChange = {
                wifiOnly = it
                prefs.wifiOnly = it
              }
            )
          }

          Column {
            Text(
              text = "Параллельных потоков для мелких файлов: $parallelWorkers",
              fontSize = 13.sp,
              fontWeight = FontWeight.Medium
            )
            Slider(
              value = parallelWorkers.toFloat(),
              onValueChange = {
                val v = it.toInt().coerceIn(1, 6)
                parallelWorkers = v
                prefs.parallelWorkers = v
              },
              enabled = !isServiceBusy,
              valueRange = 1f..6f,
              steps = 4
            )
          }

          // Дополнительные SAF-папки (USB-флешка / выбранные вручную директории)
          if (safUris.isNotEmpty()) {
            Text("Дополнительно добавленные папки:", fontSize = 12.sp, fontWeight = FontWeight.Medium)
            safUris.forEach { uriStr ->
              Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
              ) {
                Text(
                  text = Uri.decode(uriStr).takeLast(48),
                  fontSize = 11.sp,
                  modifier = Modifier.weight(1f)
                )
                TextButton(
                  enabled = !isServiceBusy,
                  onClick = {
                    prefs.removeSafFolderUri(uriStr)
                    safUris = prefs.safFolderUris.toList()
                  }
                ) {
                  Text("Убрать", fontSize = 11.sp)
                }
              }
            }
          }

          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
          ) {
            OutlinedButton(
              enabled = !isServiceBusy,
              onClick = { safPickerLauncher.launch(null) },
              modifier = Modifier.weight(1f)
            ) {
              Text("+ Доп. папка", fontSize = 12.sp)
            }

            OutlinedButton(
              enabled = !isServiceBusy && !isPreScanning,
              onClick = {
                isPreScanning = true
                scope.launch {
                  runCatching {
                    BackupScanner.scanEverything(context, prefs) { msg ->
                      BackupStateHolder.updateState { it.copy(statusMessage = msg) }
                    }
                  }.onSuccess { res ->
                    BackupStateHolder.updateState {
                      it.copy(
                        scanSummary = res.summary,
                        statusMessage = "Подсчёт завершён: ${res.summary.totalFilesCount} объектов (${FormatUtils.formatBytes(res.summary.totalKnownBytes)})"
                      )
                    }
                  }.onFailure { e ->
                    snackbarHostState.showSnackbar("Ошибка сканирования: ${e.localizedMessage}")
                  }
                  isPreScanning = false
                }
              },
              modifier = Modifier.weight(1f)
            ) {
              Text(if (isPreScanning) "Подсчёт..." else "Оценить объём", fontSize = 12.sp)
            }
          }

          progressState.scanSummary?.let { sum ->
            OutlinedCard(modifier = Modifier.fillMaxWidth()) {
              Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp)
              ) {
                Text(
                  text = "Итого к сохранению: ${sum.totalFilesCount} файлов (${FormatUtils.formatBytes(sum.totalKnownBytes)})",
                  fontWeight = FontWeight.Bold,
                  fontSize = 13.sp
                )
                Text(
                  text = "• Файлы памяти / SD: ${sum.storageFilesCount} (${FormatUtils.formatBytes(sum.storageBytes)})",
                  fontSize = 12.sp
                )
                if (sum.safFilesCount > 0) {
                  Text(
                    text = "• Доп. папки: ${sum.safFilesCount} (${FormatUtils.formatBytes(sum.safBytes)})",
                    fontSize = 12.sp
                  )
                }
                Text(
                  text = "• Приложения пользователя: ${sum.userAppsCount} прил. / ${sum.apkFilesCount} APK (${FormatUtils.formatBytes(sum.apkBytes)})",
                  fontSize = 12.sp
                )
                Text(
                  text = "• Контакты / SMS / Звонки: ${sum.personalFilesCount} файла (${FormatUtils.formatBytes(sum.personalBytes)})",
                  fontSize = 12.sp
                )
                if (sum.rootPackagesCount > 0) {
                  Text(
                    text = "• Root-данные приложений: ${sum.rootPackagesCount} пакетов (.tar.gz)",
                    fontSize = 12.sp
                  )
                }
              }
            }
          }
        }
      }

      // ==================== КАРТОЧКА 4: ЗАПУСК И ПРОГРЕСС ====================
      Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.25f))
      ) {
        Column(
          modifier = Modifier.padding(16.dp),
          verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
          Text(
            text = "4. Выгрузка на Google Диск",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold
          )

          Text(
            text = progressState.statusMessage,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium
          )

          if (progressState.phase == BackupPhase.SCANNING) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
          } else if (progressState.totalFiles > 0) {
            val pctString = String.format(java.util.Locale.US, "%.1f%%", progressState.progressFraction * 100f)
            LinearProgressIndicator(
              progress = { progressState.progressFraction },
              modifier = Modifier
                .fillMaxWidth()
                .height(10.dp)
                .clip(RoundedCornerShape(5.dp))
            )

            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.SpaceBetween
            ) {
              Text(
                text = "${FormatUtils.formatBytes(progressState.uploadedBytes)} / ${FormatUtils.formatBytes(progressState.totalBytes)}",
                fontWeight = FontWeight.Bold,
                fontSize = 13.sp
              )
              Text(
                text = pctString,
                fontWeight = FontWeight.Bold,
                fontSize = 13.sp
              )
            }

            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.SpaceBetween
            ) {
              Text(
                text = "Скорость: ${FormatUtils.formatSpeed(progressState.speedBytesPerSec)}",
                fontSize = 12.sp
              )
              Text(
                text = "Осталось: ${FormatUtils.formatEta(progressState.etaSeconds)}",
                fontSize = 12.sp
              )
            }

            Text(
              text = "Файлы: ${progressState.processedFiles} из ${progressState.totalFiles} " +
                "(загружено: ${progressState.uploadedFiles}, уже были: ${progressState.skippedAlreadyUploadedFiles}, " +
                "ошибок: ${progressState.failedFiles})",
              fontSize = 12.sp,
              color = MaterialTheme.colorScheme.onSurfaceVariant
            )
          }

          if (progressState.activeFiles.isNotEmpty()) {
            Box(
              modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.7f))
                .padding(10.dp)
            ) {
              Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                  text = "Сейчас загружаются:",
                  fontSize = 11.sp,
                  fontWeight = FontWeight.Bold,
                  color = MaterialTheme.colorScheme.primary
                )
                progressState.activeFiles.take(4).forEach { path ->
                  Text(
                    text = "→ $path",
                    fontSize = 11.sp,
                    maxLines = 1
                  )
                }
              }
            }
          }

          if (!isServiceBusy) {
            Button(
              onClick = {
                if (!hasAllFilesAccess && includeStorage) {
                  scope.launch {
                    snackbarHostState.showSnackbar("Сначала выдайте «Полный доступ ко всем файлам» в пункте 1!")
                  }
                  return@Button
                }
                if (!prefs.hasAnyAuthCredentials()) {
                  scope.launch {
                    snackbarHostState.showSnackbar("Сначала подключите Google Диск в пункте 2!")
                  }
                  return@Button
                }
                BackupForegroundService.startBackup(context)
              },
              modifier = Modifier
                .fillMaxWidth()
                .height(54.dp)
            ) {
              Text(
                text = if (ledgerCount > 0) {
                  "НАЧАТЬ / ДОКАЧАТЬ БЭКАП НА ДИСК"
                } else {
                  "НАЧАТЬ ПОЛНЫЙ БЭКАП НА ДИСК"
                },
                fontWeight = FontWeight.Bold,
                fontSize = 15.sp
              )
            }
          } else {
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
              if (progressState.phase == BackupPhase.PAUSED) {
                Button(
                  onClick = {
                    BackupForegroundService.sendAction(context, BackupForegroundService.ACTION_RESUME)
                  },
                  modifier = Modifier.weight(1f)
                ) {
                  Text("Продолжить")
                }
              } else {
                OutlinedButton(
                  onClick = {
                    BackupForegroundService.sendAction(context, BackupForegroundService.ACTION_PAUSE)
                  },
                  modifier = Modifier.weight(1f)
                ) {
                  Text("Пауза")
                }
              }

              Button(
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                onClick = {
                  BackupForegroundService.sendAction(context, BackupForegroundService.ACTION_STOP)
                },
                modifier = Modifier.weight(1f)
              ) {
                Text("Остановить")
              }
            }
          }

          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
          ) {
            Text(
              text = "В базе уже учтено загруженных файлов: $ledgerCount",
              fontSize = 11.sp,
              color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (ledgerCount > 0 && !isServiceBusy) {
              TextButton(onClick = { showResetDialog = true }) {
                Text("Сбросить базу", fontSize = 11.sp)
              }
            }
          }

          if (progressState.logs.isNotEmpty()) {
            Text("Журнал событий:", fontSize = 12.sp, fontWeight = FontWeight.Bold)
            Box(
              modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 80.dp, max = 200.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surface)
                .padding(10.dp)
                .verticalScroll(rememberScrollState())
            ) {
              Text(
                text = progressState.logs.joinToString("\n"),
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                lineHeight = 15.sp
              )
            }
          }
        }
      }

      Spacer(modifier = Modifier.height(24.dp))
    }
  }

  if (showResetDialog) {
    AlertDialog(
      onDismissRequest = { showResetDialog = false },
      title = { Text("Сбросить историю загруженных файлов?") },
      text = {
        Text(
          "Локальная база дедупликации ($ledgerCount файлов) будет очищена. " +
            "При следующем запуске все файлы телефона будут выгружены на Google Диск заново."
        )
      },
      confirmButton = {
        TextButton(
          onClick = {
            ledgerDb.resetAllHistory()
            ledgerCount = 0
            BackupStateHolder.appendLog("База истории загрузок очищена.")
            showResetDialog = false
          }
        ) {
          Text("Сбросить")
        }
      },
      dismissButton = {
        TextButton(onClick = { showResetDialog = false }) {
          Text("Отмена")
        }
      }
    )
  }
}

@Composable
private fun PermissionRow(
  title: String,
  subtitle: String,
  granted: Boolean,
  buttonText: String,
  onClick: () -> Unit
) {
  Row(
    modifier = Modifier.fillMaxWidth(),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.SpaceBetween
  ) {
    Column(modifier = Modifier.weight(1f)) {
      Text(
        text = if (granted) "✓ $title" else "• $title",
        fontWeight = FontWeight.SemiBold,
        fontSize = 13.sp,
        color = if (granted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
      )
      Text(
        text = subtitle,
        fontSize = 11.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant
      )
    }
    if (!granted) {
      Spacer(modifier = Modifier.width(8.dp))
      OutlinedButton(onClick = onClick) {
        Text(buttonText, fontSize = 12.sp)
      }
    }
  }
}

@Composable
private fun BackupOptionCheckbox(
  checked: Boolean,
  enabled: Boolean,
  title: String,
  subtitle: String,
  onCheckedChange: (Boolean) -> Unit
) {
  Row(
    modifier = Modifier.fillMaxWidth(),
    verticalAlignment = Alignment.Top
  ) {
    Checkbox(
      checked = checked,
      enabled = enabled,
      onCheckedChange = onCheckedChange
    )
    Column(
      modifier = Modifier
        .weight(1f)
        .padding(top = 8.dp)
    ) {
      Text(text = title, fontWeight = FontWeight.Medium, fontSize = 14.sp)
      Text(
        text = subtitle,
        fontSize = 11.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant
      )
    }
  }
}

private fun checkAllFilesPermission(context: Context): Boolean {
  return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
    Environment.isExternalStorageManager()
  } else {
    ContextCompat.checkSelfPermission(
      context,
      Manifest.permission.READ_EXTERNAL_STORAGE
    ) == PackageManager.PERMISSION_GRANTED
  }
}

private fun requestAllFilesPermission(
  context: Context,
  fallbackLauncher: androidx.activity.result.ActivityResultLauncher<Array<String>>
) {
  if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
    try {
      val intent = Intent(
        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
        Uri.parse("package:${context.packageName}")
      )
      context.startActivity(intent)
    } catch (_: Exception) {
      val intent = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
      context.startActivity(intent)
    }
  } else {
    fallbackLauncher.launch(
      arrayOf(
        Manifest.permission.READ_EXTERNAL_STORAGE,
        Manifest.permission.WRITE_EXTERNAL_STORAGE
      )
    )
  }
}

private fun checkBatteryIgnored(context: Context): Boolean {
  val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
  return pm.isIgnoringBatteryOptimizations(context.packageName)
}

private fun requestIgnoreBatteryOptimizations(context: Context) {
  try {
    val intent = Intent(
      Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
      Uri.parse("package:${context.packageName}")
    )
    context.startActivity(intent)
  } catch (_: Exception) {
    try {
      context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
    } catch (_: Exception) {
    }
  }
}

private fun checkPersonalPermissions(context: Context): Boolean {
  val contactsOk = ContextCompat.checkSelfPermission(
    context,
    Manifest.permission.READ_CONTACTS
  ) == PackageManager.PERMISSION_GRANTED
  val smsOk = ContextCompat.checkSelfPermission(
    context,
    Manifest.permission.READ_SMS
  ) == PackageManager.PERMISSION_GRANTED
  val callsOk = ContextCompat.checkSelfPermission(
    context,
    Manifest.permission.READ_CALL_LOG
  ) == PackageManager.PERMISSION_GRANTED
  val notifOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
    ContextCompat.checkSelfPermission(
      context,
      Manifest.permission.POST_NOTIFICATIONS
    ) == PackageManager.PERMISSION_GRANTED
  } else {
    true
  }
  return contactsOk && smsOk && callsOk && notifOk
}
