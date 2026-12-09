package com.backup.drivefull.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

class UploadLedgerDb private constructor(context: Context) :
  SQLiteOpenHelper(context.applicationContext, "upload_ledger.db", null, 1) {

  override fun onCreate(db: SQLiteDatabase) {
    db.execSQL(
      """
      CREATE TABLE IF NOT EXISTS uploaded_files (
        logical_key TEXT PRIMARY KEY,
        size_bytes INTEGER NOT NULL,
        last_modified INTEGER NOT NULL,
        drive_file_id TEXT NOT NULL,
        uploaded_at INTEGER NOT NULL
      )
      """.trimIndent()
    )
    db.execSQL(
      """
      CREATE TABLE IF NOT EXISTS folder_cache (
        account_root TEXT NOT NULL,
        folder_path TEXT NOT NULL,
        drive_folder_id TEXT NOT NULL,
        PRIMARY KEY (account_root, folder_path)
      )
      """.trimIndent()
    )
  }

  override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
    onCreate(db)
  }

  @Synchronized
  fun isAlreadyUploaded(logicalKey: String, sizeBytes: Long, lastModified: Long): Boolean {
    readableDatabase.rawQuery(
      "SELECT size_bytes, last_modified FROM uploaded_files WHERE logical_key = ? LIMIT 1",
      arrayOf(logicalKey)
    ).use { cursor ->
      if (!cursor.moveToFirst()) return false
      val savedSize = cursor.getLong(0)
      val savedMod = cursor.getLong(1)
      return savedSize == sizeBytes && (lastModified <= 0L || savedMod == lastModified)
    }
  }

  @Synchronized
  fun markUploaded(logicalKey: String, sizeBytes: Long, lastModified: Long, driveFileId: String) {
    val values = ContentValues().apply {
      put("logical_key", logicalKey)
      put("size_bytes", sizeBytes)
      put("last_modified", lastModified)
      put("drive_file_id", driveFileId)
      put("uploaded_at", System.currentTimeMillis())
    }
    writableDatabase.insertWithOnConflict(
      "uploaded_files",
      null,
      values,
      SQLiteDatabase.CONFLICT_REPLACE
    )
  }

  @Synchronized
  fun getCachedFolderId(accountRoot: String, folderPath: String): String? {
    readableDatabase.rawQuery(
      "SELECT drive_folder_id FROM folder_cache WHERE account_root = ? AND folder_path = ? LIMIT 1",
      arrayOf(accountRoot, folderPath)
    ).use { cursor ->
      return if (cursor.moveToFirst()) cursor.getString(0) else null
    }
  }

  @Synchronized
  fun cacheFolderId(accountRoot: String, folderPath: String, driveFolderId: String) {
    val values = ContentValues().apply {
      put("account_root", accountRoot)
      put("folder_path", folderPath)
      put("drive_folder_id", driveFolderId)
    }
    writableDatabase.insertWithOnConflict(
      "folder_cache",
      null,
      values,
      SQLiteDatabase.CONFLICT_REPLACE
    )
  }

  @Synchronized
  fun clearFolderCache() {
    writableDatabase.delete("folder_cache", null, null)
  }

  @Synchronized
  fun resetAllHistory() {
    writableDatabase.delete("uploaded_files", null, null)
    writableDatabase.delete("folder_cache", null, null)
  }

  @Synchronized
  fun countUploadedFiles(): Int {
    readableDatabase.rawQuery("SELECT COUNT(*) FROM uploaded_files", null).use { cursor ->
      return if (cursor.moveToFirst()) cursor.getInt(0) else 0
    }
  }

  companion object {
    @Volatile
    private var INSTANCE: UploadLedgerDb? = null

    fun getInstance(context: Context): UploadLedgerDb {
      return INSTANCE ?: synchronized(this) {
        INSTANCE ?: UploadLedgerDb(context).also { INSTANCE = it }
      }
    }
  }
}
