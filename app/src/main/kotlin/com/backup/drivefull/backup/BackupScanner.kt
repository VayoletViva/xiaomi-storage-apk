package com.backup.drivefull.backup

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import com.backup.drivefull.data.BackupPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.Locale

data class StorageVolumeRoot(
  val label: String,
  val rootDir: File
)

data class FullScanResult(
  val items: List<BackupItem>,
  val summary: ScanSummary
)

object BackupScanner {

  // Исключаем только временный системный мусор и кэш миниатюр галереи
  private val EXCLUDED_DIR_NAMES = setOf(
    ".thumbnails",
    "lost.dir",
    ".trash",
    ".trash-0",
    ".trashed"
  )

  /**
   * Находит внутреннюю память (/storage/emulated/0) + все подключенные SD-карты / USB-накопители.
   */
  fun discoverStorageRoots(context: Context): List<StorageVolumeRoot> {
    val result = mutableListOf<StorageVolumeRoot>()
    val seenCanonical = HashSet<String>()

    val primary = Environment.getExternalStorageDirectory()
    if (primary != null && primary.exists() && primary.canRead()) {
      val canon = runCatching { primary.canonicalPath }.getOrDefault(primary.absolutePath)
      seenCanonical.add(canon)
      result.add(StorageVolumeRoot("InternalStorage", primary))
    }

    // Поиск внешних SD-карт через getExternalFilesDirs(null) -> подъём на 4 уровня из /Android/data/<pkg>/files
    val extAppDirs = context.getExternalFilesDirs(null)
    var sdIndex = 1
    for (appDir in extAppDirs) {
      if (appDir == null) continue
      val volumeRoot = appDir.parentFile?.parentFile?.parentFile?.parentFile ?: continue
      if (!volumeRoot.exists() || !volumeRoot.canRead()) continue
      val canon = runCatching { volumeRoot.canonicalPath }.getOrDefault(volumeRoot.absolutePath)
      if (seenCanonical.add(canon)) {
        val cleanName = volumeRoot.name.replace(Regex("[^A-Za-z0-9_\\-]"), "_")
        result.add(StorageVolumeRoot("ExternalSD_${sdIndex}_$cleanName", volumeRoot))
        sdIndex++
      }
    }

    return result
  }

  /**
   * Полное сканирование всех выбранных несистемных данных телефона.
   */
  suspend fun scanEverything(
    context: Context,
    prefs: BackupPreferences,
    onProgressText: (String) -> Unit
  ): FullScanResult = withContext(Dispatchers.IO) {
    val appContext = context.applicationContext
    val rootDriveFolder = prefs.driveRootFolderName
    val items = ArrayList<BackupItem>(4096)

    val stagingDir = File(appContext.cacheDir, "backup_staging").apply {
      mkdirs()
    }

    var storageCount = 0
    var storageBytes = 0L
    var safCount = 0
    var safBytes = 0L
    var apkCount = 0
    var userAppsCount = 0
    var apkBytes = 0L
    var personalCount = 0
    var personalBytes = 0L
    var rootPkgCount = 0

    // 1. Внутренняя память и SD-карты (все несистемные файлы)
    if (prefs.includeStorage) {
      val roots = discoverStorageRoots(appContext)
      for (vol in roots) {
        coroutineContext.ensureActive()
        onProgressText("Сканирование памяти: ${vol.label}...")
        val visitedDirs = HashSet<String>()
        val ownCacheCanon = runCatching { appContext.externalCacheDir?.canonicalPath }.getOrNull()

        fun walkDirectory(dir: File, relativePath: String) {
          val canon = runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath)
          if (!visitedDirs.add(canon)) return
          if (ownCacheCanon != null && canon.startsWith(ownCacheCanon)) return

          val children = dir.listFiles() ?: return
          for (child in children) {
            val name = child.name
            val lowerName = name.lowercase(Locale.ROOT)

            if (child.isDirectory) {
              if (EXCLUDED_DIR_NAMES.contains(lowerName)) continue
              if (!prefs.includeHiddenFiles && name.startsWith(".")) continue
              // Пропускаем временные папки cache / code_cache внутри Android/data
              if ((lowerName == "cache" || lowerName == "code_cache") &&
                relativePath.contains("Android/data/", ignoreCase = true)
              ) {
                continue
              }

              val childRel = if (relativePath.isEmpty()) name else "$relativePath/$name"
              if (storageCount % 250 == 0) {
                onProgressText("Сканирование ${vol.label}: найдено $storageCount файлов...")
              }
              walkDirectory(child, childRel)
            } else if (child.isFile && child.canRead()) {
              if (!prefs.includeHiddenFiles && name.startsWith(".")) continue
              if (lowerName.endsWith(".trashed")) continue

              val size = child.length().coerceAtLeast(0L)
              val mod = child.lastModified()
              val remoteFolder = if (relativePath.isEmpty()) {
                vol.label
              } else {
                "${vol.label}/$relativePath"
              }
              val logicalKey = "$rootDriveFolder/$remoteFolder/$name"

              items.add(
                BackupItem(
                  logicalKey = logicalKey,
                  remoteFolderPath = remoteFolder,
                  fileName = name,
                  mimeType = guessMimeType(name),
                  sizeBytes = size,
                  lastModifiedMs = mod,
                  openStream = { FileInputStream(child) }
                )
              )
              storageCount++
              storageBytes += size
            }
          }
        }

        walkDirectory(vol.rootDir, "")
      }
    }

    // 2. Дополнительные SAF-папки (если пользователь добавил вручную через системный выбор папки)
    for (uriStr in prefs.safFolderUris) {
      coroutineContext.ensureActive()
      val treeUri = runCatching { Uri.parse(uriStr) }.getOrNull() ?: continue
      val rootDoc = DocumentFile.fromTreeUri(appContext, treeUri) ?: continue
      val rootLabel = sanitizeFileName(rootDoc.name ?: "SAF_Folder")

      fun walkSaf(doc: DocumentFile, relFolder: String) {
        for (child in doc.listFiles()) {
          val childName = child.name ?: continue
          if (child.isDirectory) {
            if (EXCLUDED_DIR_NAMES.contains(childName.lowercase(Locale.ROOT))) continue
            walkSaf(child, "$relFolder/$childName")
          } else if (child.isFile && child.canRead()) {
            val size = child.length().coerceAtLeast(0L)
            val mod = child.lastModified()
            val childUri = child.uri
            val remoteFolder = "ExtraFolders/$relFolder"
            val logicalKey = "$rootDriveFolder/$remoteFolder/$childName"

            items.add(
              BackupItem(
                logicalKey = logicalKey,
                remoteFolderPath = remoteFolder,
                fileName = childName,
                mimeType = child.type ?: guessMimeType(childName),
                sizeBytes = size,
                lastModifiedMs = mod,
                openStream = {
                  appContext.contentResolver.openInputStream(childUri)
                    ?: throw IOException("Не удалось открыть поток SAF для $childUri")
                }
              )
            )
            safCount++
            safBytes += size
          }
        }
      }

      onProgressText("Сканирование выбранной папки: $rootLabel...")
      walkSaf(rootDoc, rootLabel)
    }

    // 3. Все установленные пользовательские приложения (APK + Split APKs + список приложений)
    val userApps = getUserInstalledApplications(appContext)
    if (prefs.includeApks) {
      coroutineContext.ensureActive()
      onProgressText("Сбор APK установленных приложений (${userApps.size})...")
      val pm = appContext.packageManager
      val appsManifestJson = JSONArray()
      val appsReadableText = StringBuilder()
      appsReadableText.appendLine("=== СПИСОК УСТАНОВЛЕННЫХ ПОЛЬЗОВАТЕЛЬСКИХ ПРИЛОЖЕНИЙ ===")
      appsReadableText.appendLine("Устройство: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE})")
      appsReadableText.appendLine("Всего приложений: ${userApps.size}")
      appsReadableText.appendLine()

      for (appInfo in userApps) {
        val pkgName = appInfo.packageName
        val label = runCatching { pm.getApplicationLabel(appInfo).toString() }.getOrDefault(pkgName)
        val pkgInfo: PackageInfo? = runCatching { pm.getPackageInfo(pkgName, 0) }.getOrNull()
        val versionName = pkgInfo?.versionName ?: ""
        val versionCode = if (pkgInfo != null) {
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pkgInfo.longVersionCode else {
            @Suppress("DEPRECATION")
            pkgInfo.versionCode.toLong()
          }
        } else 0L

        val apkPaths = mutableListOf<File>()
        appInfo.sourceDir?.let { File(it) }?.takeIf { it.exists() && it.canRead() }?.let { apkPaths.add(it) }
        appInfo.splitSourceDirs?.forEach { splitPath ->
          val sf = File(splitPath)
          if (sf.exists() && sf.canRead()) apkPaths.add(sf)
        }

        if (apkPaths.isEmpty()) continue
        userAppsCount++

        val safeLabel = sanitizeFileName(label).take(40)
        val appFolder = if (apkPaths.size == 1) {
          "Installed_APKs"
        } else {
          // Для Split APK (App Bundles) складываем base.apk + split_config.*.apk в отдельную папку приложения
          "Installed_APKs/${safeLabel}_$pkgName"
        }

        for (apkFile in apkPaths) {
          val size = apkFile.length().coerceAtLeast(0L)
          val mod = apkFile.lastModified()
          val outFileName = if (apkPaths.size == 1) {
            "${safeLabel}_${pkgName}_v${sanitizeFileName(versionName.ifBlank { versionCode.toString() })}.apk"
          } else {
            apkFile.name
          }
          val logicalKey = "$rootDriveFolder/$appFolder/$outFileName"

          items.add(
            BackupItem(
              logicalKey = logicalKey,
              remoteFolderPath = appFolder,
              fileName = outFileName,
              mimeType = "application/vnd.android.package-archive",
              sizeBytes = size,
              lastModifiedMs = mod,
              openStream = { FileInputStream(apkFile) }
            )
          )
          apkCount++
          apkBytes += size
        }

        appsManifestJson.put(
          JSONObject().apply {
            put("label", label)
            put("package_name", pkgName)
            put("version_name", versionName)
            put("version_code", versionCode)
            put("split_apk_count", apkPaths.size)
          }
        )
        appsReadableText.appendLine("• $label ($pkgName) — версия $versionName [$versionCode], файлов APK: ${apkPaths.size}")
      }

      if (userAppsCount > 0) {
        val jsonManifestFile = File(stagingDir, "installed_apps_manifest.json")
        jsonManifestFile.writeText(appsManifestJson.toString(2), Charsets.UTF_8)

        val txtManifestFile = File(stagingDir, "список_приложений.txt")
        txtManifestFile.writeText(appsReadableText.toString(), Charsets.UTF_8)

        for (mf in listOf(jsonManifestFile, txtManifestFile)) {
          val len = mf.length()
          items.add(
            BackupItem(
              logicalKey = "$rootDriveFolder/Installed_APKs/${mf.name}_len$len",
              remoteFolderPath = "Installed_APKs",
              fileName = mf.name,
              mimeType = guessMimeType(mf.name),
              sizeBytes = len,
              lastModifiedMs = mf.lastModified(),
              openStream = { FileInputStream(mf) }
            )
          )
          apkCount++
          apkBytes += len
        }
      }
    }

    // 4. Контакты (.vcf), SMS и История звонков (.json)
    if (prefs.includeContacts) {
      coroutineContext.ensureActive()
      onProgressText("Экспорт контактов в contacts.vcf...")
      PersonalDataExporter.exportContactsToVcf(appContext, stagingDir)?.let { vcf ->
        val len = vcf.length()
        items.add(
          BackupItem(
            logicalKey = "$rootDriveFolder/Contacts_SMS_Calls/contacts.vcf_len$len",
            remoteFolderPath = "Contacts_SMS_Calls",
            fileName = "contacts.vcf",
            mimeType = "text/x-vcard",
            sizeBytes = len,
            lastModifiedMs = vcf.lastModified(),
            openStream = { FileInputStream(vcf) }
          )
        )
        personalCount++
        personalBytes += len
      }
    }

    if (prefs.includeSmsCalls) {
      coroutineContext.ensureActive()
      onProgressText("Экспорт SMS и журнала звонков...")
      PersonalDataExporter.exportSmsToJson(appContext, stagingDir)?.let { smsFile ->
        val len = smsFile.length()
        items.add(
          BackupItem(
            logicalKey = "$rootDriveFolder/Contacts_SMS_Calls/sms_messages.json_len$len",
            remoteFolderPath = "Contacts_SMS_Calls",
            fileName = "sms_messages.json",
            mimeType = "application/json",
            sizeBytes = len,
            lastModifiedMs = smsFile.lastModified(),
            openStream = { FileInputStream(smsFile) }
          )
        )
        personalCount++
        personalBytes += len
      }

      PersonalDataExporter.exportCallLogToJson(appContext, stagingDir)?.let { callsFile ->
        val len = callsFile.length()
        items.add(
          BackupItem(
            logicalKey = "$rootDriveFolder/Contacts_SMS_Calls/call_history.json_len$len",
            remoteFolderPath = "Contacts_SMS_Calls",
            fileName = "call_history.json",
            mimeType = "application/json",
            sizeBytes = len,
            lastModifiedMs = callsFile.lastModified(),
            openStream = { FileInputStream(callsFile) }
          )
        )
        personalCount++
        personalBytes += len
      }
    }

    // 5. Опционально: Root-архивация закрытых данных приложений (/data/data и /data/media/0/Android/data)
    if (prefs.useRootData && isRootAvailable()) {
      onProgressText("Подготовка Root-бэкапа данных приложений...")
      for (appInfo in userApps) {
        val pkg = appInfo.packageName
        if (pkg == appContext.packageName) continue
        val archiveName = "$pkg.tar.gz"
        val logicalKey = "$rootDriveFolder/Root_AppData/$archiveName"

        items.add(
          BackupItem(
            logicalKey = logicalKey,
            remoteFolderPath = "Root_AppData",
            fileName = archiveName,
            mimeType = "application/gzip",
            sizeBytes = 0L, // Реальный размер вычисляется в момент упаковки конкретного пакета
            lastModifiedMs = 0L,
            openStream = { throw IllegalStateException("Используется prepareBeforeUpload") },
            prepareBeforeUpload = {
              createRootPackageArchive(stagingDir, pkg)
            }
          )
        )
        rootPkgCount++
      }
    }

    val summary = ScanSummary(
      storageFilesCount = storageCount,
      storageBytes = storageBytes,
      safFilesCount = safCount,
      safBytes = safBytes,
      apkFilesCount = apkCount,
      userAppsCount = userAppsCount,
      apkBytes = apkBytes,
      personalFilesCount = personalCount,
      personalBytes = personalBytes,
      rootPackagesCount = rootPkgCount
    )

    FullScanResult(items = items, summary = summary)
  }

  private fun getUserInstalledApplications(context: Context): List<ApplicationInfo> {
    val pm = context.packageManager
    val allApps = pm.getInstalledApplications(0)
    return allApps.filter { appInfo ->
      val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
      !isSystem && appInfo.packageName != context.packageName
    }.sortedBy { it.packageName }
  }

  fun isRootAvailable(): Boolean {
    return try {
      val proc = ProcessBuilder("su", "-c", "id").redirectErrorStream(true).start()
      val out = proc.inputStream.bufferedReader().readText()
      proc.waitFor() == 0 && out.contains("uid=0")
    } catch (_: Exception) {
      false
    }
  }

  private fun createRootPackageArchive(stagingDir: File, packageName: String): PreparedTempFile {
    val outArchive = File(stagingDir, "root_${packageName}.tar.gz")
    if (outArchive.exists()) outArchive.delete()

    val cmd =
      "tar -czf '${outArchive.absolutePath}' " +
        "--exclude='*/cache*' --exclude='*/code_cache*' --exclude='*/no_backup*' " +
        "/data/data/$packageName /data/media/0/Android/data/$packageName 2>/dev/null; " +
        "chmod 644 '${outArchive.absolutePath}'"

    val proc = ProcessBuilder("su", "-c", cmd).start()
    proc.waitFor()

    if (!outArchive.exists() || outArchive.length() <= 0L) {
      outArchive.delete()
      throw IOException("Не удалось упаковать Root-данные пакета $packageName")
    }

    return PreparedTempFile(
      sizeBytes = outArchive.length(),
      openStream = { FileInputStream(outArchive) },
      cleanup = { outArchive.delete() }
    )
  }

  private fun sanitizeFileName(raw: String): String {
    return raw.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().ifBlank { "item" }
  }

  private fun guessMimeType(fileName: String): String {
    val dot = fileName.lastIndexOf('.')
    if (dot >= 0 && dot + 1 < fileName.length) {
      val ext = fileName.substring(dot + 1).lowercase(Locale.ROOT)
      MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.let { return it }
    }
    return "application/octet-stream"
  }
}
