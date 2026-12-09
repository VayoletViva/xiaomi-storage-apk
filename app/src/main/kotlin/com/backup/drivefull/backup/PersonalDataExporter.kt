package com.backup.drivefull.backup

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Telephony
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

object PersonalDataExporter {

  /**
   * Экспортирует все контакты телефона в стандартный файл contacts.vcf (vCard),
   * который после перепрошивки восстанавливается в 1 нажатие в стандартном приложении «Контакты».
   */
  fun exportContactsToVcf(context: Context, stagingDir: File): File? {
    if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS)
      != PackageManager.PERMISSION_GRANTED
    ) {
      return null
    }

    val outFile = File(stagingDir, "contacts.vcf")
    var exportedCount = 0

    val resolver = context.contentResolver
    val projection = arrayOf(ContactsContract.Contacts.LOOKUP_KEY)

    FileOutputStream(outFile).use { out ->
      resolver.query(
        ContactsContract.Contacts.CONTENT_URI,
        projection,
        null,
        null,
        null
      )?.use { cursor ->
        val lookupIdx = cursor.getColumnIndex(ContactsContract.Contacts.LOOKUP_KEY)
        if (lookupIdx < 0) return null

        val buffer = ByteArray(16 * 1024)
        while (cursor.moveToNext()) {
          val lookupKey = cursor.getString(lookupIdx) ?: continue
          if (lookupKey.isBlank()) continue
          val vcardUri = Uri.withAppendedPath(ContactsContract.Contacts.CONTENT_VCARD_URI, lookupKey)
          try {
            resolver.openAssetFileDescriptor(vcardUri, "r")?.use { afd ->
              afd.createInputStream().use { input ->
                var read: Int
                while (input.read(buffer).also { read = it } != -1) {
                  out.write(buffer, 0, read)
                }
              }
              exportedCount++
            }
          } catch (_: Exception) {
          }
        }
      }
    }

    return if (exportedCount > 0 && outFile.length() > 0L) {
      outFile
    } else {
      outFile.delete()
      null
    }
  }

  /**
   * Экспортирует все SMS-сообщения (входящие, отправленные, черновики) в UTF-8 JSON.
   */
  fun exportSmsToJson(context: Context, stagingDir: File): File? {
    if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS)
      != PackageManager.PERMISSION_GRANTED
    ) {
      return null
    }

    val arr = JSONArray()
    val projection = arrayOf(
      Telephony.Sms._ID,
      Telephony.Sms.ADDRESS,
      Telephony.Sms.BODY,
      Telephony.Sms.DATE,
      Telephony.Sms.DATE_SENT,
      Telephony.Sms.TYPE,
      Telephony.Sms.READ,
      Telephony.Sms.THREAD_ID
    )

    try {
      context.contentResolver.query(
        Telephony.Sms.CONTENT_URI,
        projection,
        null,
        null,
        "${Telephony.Sms.DATE} ASC"
      )?.use { cursor ->
        val addrIdx = cursor.getColumnIndex(Telephony.Sms.ADDRESS)
        val bodyIdx = cursor.getColumnIndex(Telephony.Sms.BODY)
        val dateIdx = cursor.getColumnIndex(Telephony.Sms.DATE)
        val dateSentIdx = cursor.getColumnIndex(Telephony.Sms.DATE_SENT)
        val typeIdx = cursor.getColumnIndex(Telephony.Sms.TYPE)
        val readIdx = cursor.getColumnIndex(Telephony.Sms.READ)

        while (cursor.moveToNext()) {
          val obj = JSONObject().apply {
            put("address", if (addrIdx >= 0) cursor.getString(addrIdx) ?: "" else "")
            put("body", if (bodyIdx >= 0) cursor.getString(bodyIdx) ?: "" else "")
            put("date_ms", if (dateIdx >= 0) cursor.getLong(dateIdx) else 0L)
            put("date_sent_ms", if (dateSentIdx >= 0) cursor.getLong(dateSentIdx) else 0L)
            put("type", if (typeIdx >= 0) cursor.getInt(typeIdx) else 0)
            put("read", if (readIdx >= 0) cursor.getInt(readIdx) else 1)
          }
          arr.put(obj)
        }
      }
    } catch (_: Exception) {
      return null
    }

    if (arr.length() == 0) return null
    val outFile = File(stagingDir, "sms_messages.json")
    val wrapper = JSONObject().apply {
      put("exported_at_ms", System.currentTimeMillis())
      put("total_messages", arr.length())
      put("messages", arr)
    }
    outFile.writeText(wrapper.toString(2), Charsets.UTF_8)
    return outFile
  }

  /**
   * Экспортирует журнал вызовов (входящие, исходящие, пропущенные) в UTF-8 JSON.
   */
  fun exportCallLogToJson(context: Context, stagingDir: File): File? {
    if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALL_LOG)
      != PackageManager.PERMISSION_GRANTED
    ) {
      return null
    }

    val arr = JSONArray()
    val projection = arrayOf(
      CallLog.Calls.NUMBER,
      CallLog.Calls.CACHED_NAME,
      CallLog.Calls.DATE,
      CallLog.Calls.DURATION,
      CallLog.Calls.TYPE
    )

    try {
      context.contentResolver.query(
        CallLog.Calls.CONTENT_URI,
        projection,
        null,
        null,
        "${CallLog.Calls.DATE} ASC"
      )?.use { cursor ->
        val numIdx = cursor.getColumnIndex(CallLog.Calls.NUMBER)
        val nameIdx = cursor.getColumnIndex(CallLog.Calls.CACHED_NAME)
        val dateIdx = cursor.getColumnIndex(CallLog.Calls.DATE)
        val durIdx = cursor.getColumnIndex(CallLog.Calls.DURATION)
        val typeIdx = cursor.getColumnIndex(CallLog.Calls.TYPE)

        while (cursor.moveToNext()) {
          val obj = JSONObject().apply {
            put("number", if (numIdx >= 0) cursor.getString(numIdx) ?: "" else "")
            put("name", if (nameIdx >= 0) cursor.getString(nameIdx) ?: "" else "")
            put("date_ms", if (dateIdx >= 0) cursor.getLong(dateIdx) else 0L)
            put("duration_sec", if (durIdx >= 0) cursor.getLong(durIdx) else 0L)
            put("type", if (typeIdx >= 0) cursor.getInt(typeIdx) else 0)
          }
          arr.put(obj)
        }
      }
    } catch (_: Exception) {
      return null
    }

    if (arr.length() == 0) return null
    val outFile = File(stagingDir, "call_history.json")
    val wrapper = JSONObject().apply {
      put("exported_at_ms", System.currentTimeMillis())
      put("total_calls", arr.length())
      put("calls", arr)
    }
    outFile.writeText(wrapper.toString(2), Charsets.UTF_8)
    return outFile
  }
}
