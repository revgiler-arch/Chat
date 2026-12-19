package com.revgiler.messenger.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

data class UpdateInfo(val versionCode: Long, val apkUrl: String)

/** Проверка и установка обновлений из публичного раздела Releases на GitHub. */
object Updater {
    private const val RELEASE_API = "https://api.github.com/repos/revgiler-arch/Chat/releases/tags/latest"
    private const val VERSION_URL = "https://github.com/revgiler-arch/Chat/releases/download/latest/version.json"
    private const val APK_URL = "https://github.com/revgiler-arch/Chat/releases/download/latest/Messenger.apk"

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private val RETRY_DELAYS_MS = longArrayOf(0, 2_000, 5_000, 10_000)

    fun currentVersion(ctx: Context): Long = runCatching {
        val info = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
    }.getOrDefault(0)

    /**
     * Новая версия, если она есть; null — обновлений нет.
     * Сначала читаем маленький файл version.json из релиза — прямые ссылки на файлы релиза
     * не упираются в лимит GitHub API (60 запросов в час с одного IP, а у мобильного интернета
     * IP часто общий на многих). Если файла нет — по-старому, через API.
     */
    suspend fun check(ctx: Context): UpdateInfo? = withContext(Dispatchers.IO) {
        val code = runCatching { fromVersionFile() }.getOrNull() ?: fromApi()
            ?: return@withContext null
        if (code > currentVersion(ctx)) UpdateInfo(code, APK_URL) else null
    }

    private fun fromVersionFile(): Long? {
        val req = Request.Builder().url(VERSION_URL).header("User-Agent", UA).build()
        return http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) return null
            JSONObject(r.body?.string() ?: "{}").optLong("versionCode").takeIf { it > 0 }
        }
    }

    private fun fromApi(): Long? {
        val req = Request.Builder().url(RELEASE_API)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", UA)
            .build()
        val json = http.newCall(req).execute().use { r ->
            if (r.code == 403 || r.code == 429) throw java.io.IOException("GitHub временно ограничил проверку — попробуйте через час")
            if (!r.isSuccessful) throw java.io.IOException("GitHub ответил HTTP ${r.code}")
            JSONObject(r.body?.string() ?: "{}")
        }
        return Regex("""versionCode:\s*(\d+)""").find(json.optString("body"))?.groupValues?.get(1)?.toLongOrNull()
    }

    /** Скачать APK; [progress] — от 0 до 1. */
    suspend fun download(ctx: Context, info: UpdateInfo, progress: (Float) -> Unit): File = withContext(Dispatchers.IO) {
        var failure: java.io.IOException? = null
        for (wait in RETRY_DELAYS_MS) {
            delay(wait)
            try {
                return@withContext fetch(ctx, info, progress)
            } catch (e: java.io.IOException) {
                failure = e // обрыв связи или сбой GitHub (5xx) — пробуем ещё раз
            }
        }
        throw failure ?: java.io.IOException("Не удалось скачать")
    }

    private fun fetch(ctx: Context, info: UpdateInfo, progress: (Float) -> Unit): File {
        val dir = File(ctx.cacheDir, "updates").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val out = File(dir, "Messenger-${info.versionCode}.apk")
        val req = Request.Builder().url(info.apkUrl).header("User-Agent", UA).build()
        http.newCall(req).execute().use { r ->
            if (r.code in 400..499 && r.code != 429) throw IllegalStateException("Не удалось скачать: HTTP ${r.code}")
            if (!r.isSuccessful) throw java.io.IOException("Не удалось скачать: HTTP ${r.code}")
            val body = r.body ?: throw java.io.IOException("Пустой ответ")
            val total = body.contentLength().takeIf { it > 0 } ?: 25_000_000L
            body.byteStream().use { input ->
                out.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        done += n
                        progress((done.toFloat() / total).coerceAtMost(1f))
                    }
                }
            }
        }
        return out
    }

    /** Можно ли приложению ставить APK (Android 8+ спрашивает разрешение один раз). */
    fun canInstall(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < 26 || ctx.packageManager.canRequestPackageInstalls()

    fun openInstallPermission(ctx: Context) {
        if (Build.VERSION.SDK_INT >= 26) {
            ctx.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    fun install(ctx: Context, apk: File) {
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", apk)
        ctx.startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }
}

internal const val UA = "Mozilla/5.0 (Linux; Android 14) Messenger-updater"
