package com.lortradutor.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

data class UpdateInfo(
    val versionCode: Int,
    val versionName: String,
    val apkUrl: String,
    val notes: String
)

object AppUpdater {

    private const val VERSION_MANIFEST_URL =
        "https://raw.githubusercontent.com/leonardotorresandradenunes/lor-tradutor/main/version.json"

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    fun checkForUpdate(): UpdateInfo? {
        val request = Request.Builder()
            .url(VERSION_MANIFEST_URL)
            .header("Cache-Control", "no-cache")
            .get()
            .build()

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            val body = response.body?.string().orEmpty()
            if (body.isBlank()) return null

            val json = JSONObject(body)
            val remoteCode = json.optInt("versionCode", 0)
            if (remoteCode <= BuildConfig.VERSION_CODE) return null

            val apkUrl = json.optString("apkUrl", "").trim()
            if (apkUrl.isEmpty()) return null

            return UpdateInfo(
                versionCode = remoteCode,
                versionName = json.optString("versionName", remoteCode.toString()),
                apkUrl = apkUrl,
                notes = json.optString("notes", "")
            )
        }
    }

    fun downloadApk(context: Context, apkUrl: String): File {
        val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
        val apkFile = File(updatesDir, "lor-tradutor-update.apk")

        val request = Request.Builder()
            .url(apkUrl)
            .header("User-Agent", "Mozilla/5.0")
            .get()
            .build()

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IllegalStateException("Download HTTP ${response.code}")
            }
            val body = response.body ?: throw IllegalStateException("Empty APK body")
            apkFile.outputStream().use { out ->
                body.byteStream().copyTo(out)
            }
        }

        // Verifica assinatura ZIP/APK ('PK') para evitar instalar HTML de página de login/aviso
        val header = ByteArray(2)
        apkFile.inputStream().use { it.read(header) }
        if (header[0] != 0x50.toByte() || header[1] != 0x4B.toByte()) {
            apkFile.delete()
            throw IllegalStateException("INVALID_APK_FILE")
        }
        return apkFile
    }

    fun installApk(context: Context, apkFile: File) {
        val uri: Uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}
