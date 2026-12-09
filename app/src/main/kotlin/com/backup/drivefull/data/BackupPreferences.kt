package com.backup.drivefull.data

import android.content.Context
import android.content.SharedPreferences
import android.os.Build

class BackupPreferences(context: Context) {

  private val prefs: SharedPreferences =
    context.applicationContext.getSharedPreferences("drive_full_backup_prefs", Context.MODE_PRIVATE)

  var clientId: String
    get() = prefs.getString("client_id", "") ?: ""
    set(value) = prefs.edit().putString("client_id", value.trim()).apply()

  var clientSecret: String
    get() = prefs.getString("client_secret", "") ?: ""
    set(value) = prefs.edit().putString("client_secret", value.trim()).apply()

  var accessToken: String
    get() = prefs.getString("access_token", "") ?: ""
    set(value) = prefs.edit().putString("access_token", value.trim()).apply()

  var refreshToken: String
    get() = prefs.getString("refresh_token", "") ?: ""
    set(value) = prefs.edit().putString("refresh_token", value.trim()).apply()

  var tokenExpiryMs: Long
    get() = prefs.getLong("token_expiry_ms", 0L)
    set(value) = prefs.edit().putLong("token_expiry_ms", value).apply()

  var accountEmail: String
    get() = prefs.getString("account_email", "") ?: ""
    set(value) = prefs.edit().putString("account_email", value).apply()

  var driveTotalBytes: Long
    get() = prefs.getLong("drive_total_bytes", 0L)
    set(value) = prefs.edit().putLong("drive_total_bytes", value).apply()

  var driveUsedBytes: Long
    get() = prefs.getLong("drive_used_bytes", 0L)
    set(value) = prefs.edit().putLong("drive_used_bytes", value).apply()

  var driveRootFolderName: String
    get() {
      val defaultName = "PhoneBackup_${Build.MANUFACTURER}_${Build.MODEL}"
        .replace(Regex("[^A-Za-z0-9А-Яа-яЁё_\\- ]"), "_")
        .trim()
      return prefs.getString("drive_root_folder", defaultName)?.takeIf { it.isNotBlank() }
        ?: defaultName
    }
    set(value) = prefs.edit().putString("drive_root_folder", value.trim()).apply()

  var includeStorage: Boolean
    get() = prefs.getBoolean("include_storage", true)
    set(value) = prefs.edit().putBoolean("include_storage", value).apply()

  var includeHiddenFiles: Boolean
    get() = prefs.getBoolean("include_hidden_files", true)
    set(value) = prefs.edit().putBoolean("include_hidden_files", value).apply()

  var includeApks: Boolean
    get() = prefs.getBoolean("include_apks", true)
    set(value) = prefs.edit().putBoolean("include_apks", value).apply()

  var includeContacts: Boolean
    get() = prefs.getBoolean("include_contacts", true)
    set(value) = prefs.edit().putBoolean("include_contacts", value).apply()

  var includeSmsCalls: Boolean
    get() = prefs.getBoolean("include_sms_calls", true)
    set(value) = prefs.edit().putBoolean("include_sms_calls", value).apply()

  var useRootData: Boolean
    get() = prefs.getBoolean("use_root_data", false)
    set(value) = prefs.edit().putBoolean("use_root_data", value).apply()

  var wifiOnly: Boolean
    get() = prefs.getBoolean("wifi_only", false)
    set(value) = prefs.edit().putBoolean("wifi_only", value).apply()

  var parallelWorkers: Int
    get() = prefs.getInt("parallel_workers", 3).coerceIn(1, 6)
    set(value) = prefs.edit().putInt("parallel_workers", value.coerceIn(1, 6)).apply()

  var safFolderUris: Set<String>
    get() = prefs.getStringSet("saf_folder_uris", emptySet())?.toSet() ?: emptySet()
    set(value) = prefs.edit().putStringSet("saf_folder_uris", value.toSet()).apply()

  fun addSafFolderUri(uriString: String) {
    val updated = safFolderUris.toMutableSet()
    updated.add(uriString)
    safFolderUris = updated
  }

  fun removeSafFolderUri(uriString: String) {
    val updated = safFolderUris.toMutableSet()
    updated.remove(uriString)
    safFolderUris = updated
  }

  fun hasAnyAuthCredentials(): Boolean {
    return accessToken.isNotBlank() || (refreshToken.isNotBlank() && clientId.isNotBlank())
  }

  fun hasAutoRefreshCapability(): Boolean {
    return refreshToken.isNotBlank() && clientId.isNotBlank()
  }

  fun clearAuth() {
    prefs.edit()
      .remove("access_token")
      .remove("refresh_token")
      .remove("token_expiry_ms")
      .remove("account_email")
      .remove("drive_total_bytes")
      .remove("drive_used_bytes")
      .apply()
  }
}
