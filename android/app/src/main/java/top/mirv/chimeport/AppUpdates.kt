package top.mirv.chimeport

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.FileProvider
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

internal object AppUpdates {
    private const val REPO = "mirivlad/ChimePort"
    private const val WORK = "chimeport-release-check"
    private const val CHANNEL = "cp.updates"
    private const val NOTIFICATION = 4201
    const val OPEN_UPDATES = "top.mirv.chimeport.OPEN_UPDATES"
    private const val MAX_APK = 100L * 1024 * 1024

    internal fun prefs(context: Context) = context.getSharedPreferences("app_updates", Context.MODE_PRIVATE)
    fun automatic(context: Context) = prefs(context).getBoolean("automatic", true)
    fun configure(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("automatic", enabled).apply()
        schedule(context)
        if (!enabled) context.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION)
    }
    fun schedule(context: Context) {
        val manager = WorkManager.getInstance(context)
        if (automatic(context)) {
            manager.enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<UpdateCheckWorker>(24, TimeUnit.HOURS)
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .build())
        } else manager.cancelUniqueWork(WORK)
    }

    @Suppress("DEPRECATION")
    fun installed(context: Context): PackageInfo = context.packageManager.getPackageInfo(context.packageName, 0)
    @Suppress("DEPRECATION")
    private fun code(info: PackageInfo): Long = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
    fun version(context: Context) = installed(context).versionName.orEmpty()

    fun cached(context: Context): UpdateRelease? {
        val p = prefs(context)
        val version = p.getString("version", null) ?: return null
        val savedCode = p.getLong("code", 0)
        return UpdateRelease(version, savedCode, p.getString("notes", "").orEmpty()).takeIf { it.code > code(installed(context)) }
    }

    // No application credentials, server URL or user data are ever attached.
    private fun connect(raw: String): HttpURLConnection {
        var url = URL(raw)
        repeat(5) {
            if (url.protocol != "https" || url.userInfo != null || url.port !in listOf(-1, 443) ||
                !UpdatePolicy.allowedDownloadHost(url.host)) throw IOException("Недопустимый адрес обновления.")
            val conn = url.openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 15000
            conn.readTimeout = 30000
            conn.setRequestProperty("User-Agent", "ChimePort-Updater")
            try {
                val status = conn.responseCode
                if (status in 300..399) {
                    val location = conn.getHeaderField("Location") ?: throw IOException("Нет адреса перенаправления.")
                    url = URL(url, location)
                    conn.disconnect()
                } else {
                    if (status != 200) throw IOException("GitHub вернул HTTP $status.")
                    return conn
                }
            } catch (e: Exception) { conn.disconnect(); throw e }
        }
        throw IOException("Слишком много перенаправлений.")
    }

    private fun readText(url: String, max: Int): String {
        val conn = connect(url)
        try {
            return conn.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (out.size() + n > max) throw IOException("Ответ обновления слишком большой.")
                    out.write(buffer, 0, n)
                }
                out.toString("UTF-8")
            }
        } finally { conn.disconnect() }
    }

    suspend fun check(context: Context): UpdateRelease? = withContext(Dispatchers.IO) {
        val found = mutableListOf<UpdateRelease>()
        // Do not use /releases/latest: the server and Android have independent versions.
        // Look through all release pages, bounded to prevent an unending response.
        for (page in 1..10) {
            coroutineContext.ensureActive()
            val releases = JSONArray(readText("https://api.github.com/repos/$REPO/releases?per_page=100&page=$page", 8 * 1024 * 1024))
            for (i in 0 until releases.length()) {
                val item = releases.getJSONObject(i)
                if (item.optBoolean("draft") || item.optBoolean("prerelease")) continue
                val assets = item.optJSONArray("assets") ?: continue
                val names = (0 until assets.length()).map { assets.getJSONObject(it).optString("name") }
                UpdatePolicy.candidate(item.optString("tag_name"), names, item.optString("body"))?.let(found::add)
            }
            if (releases.length() < 100) break
            if (page == 10) throw IOException("Слишком много страниц релизов.")
        }
        val update = UpdatePolicy.newer(code(installed(context)), found)
        prefs(context).edit().apply {
            if (update == null) remove("version").remove("code").remove("notes")
            else putString("version", update.version).putLong("code", update.code).putString("notes", update.notes)
        }.apply()
        update
    }

    private fun assetUrl(release: UpdateRelease, name: String) =
        "https://github.com/$REPO/releases/download/${release.tag}/$name"

    @Suppress("DEPRECATION")
    private fun signatures(info: PackageInfo): Set<String> {
        val certs = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures
        return certs.orEmpty().map { sha256(it.toByteArray()) }.toSet()
    }
    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).hex()
    private fun ByteArray.hex() = joinToString("") { "%02x".format(it.toInt() and 255) }

    @Suppress("DEPRECATION")
    private fun verifyPackage(context: Context, file: File, release: UpdateRelease) {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val current = pm.getPackageInfo(context.packageName, flags)
        val incoming = pm.getPackageArchiveInfo(file.absolutePath, flags) ?: throw IOException("Некорректный APK.")
        val actual = signatures(incoming)
        if (incoming.packageName != context.packageName || incoming.versionName != release.version ||
            code(incoming) != release.code || code(incoming) <= code(current) ||
            actual.isEmpty() || actual != signatures(current))
            throw IOException("APK не соответствует версии, имени пакета или подписи установленного ChimePort.")
    }

    suspend fun download(context: Context, release: UpdateRelease, progress: (Long, Long) -> Unit): File =
        withContext(Dispatchers.IO) {
            val checksum = UpdatePolicy.checksum(readText(assetUrl(release, "SHA256SUMS.txt"), 65536), release.asset)
                ?: throw IOException("Нет однозначной контрольной суммы APK.")
            val dir = File(context.cacheDir, "updates").apply { mkdirs() }
            val temp = File.createTempFile("download-", ".apk", dir)
            val output = File(dir, release.asset)
            try {
                val digest = MessageDigest.getInstance("SHA-256")
                val conn = connect(assetUrl(release, release.asset))
                try {
                    val total = conn.contentLengthLong
                    if (total > MAX_APK) throw IOException("APK слишком большой.")
                    var done = 0L
                    conn.inputStream.use { input ->
                        temp.outputStream().use { out ->
                            val buffer = ByteArray(65536)
                            while (true) {
                                coroutineContext.ensureActive()
                                val n = input.read(buffer)
                                if (n < 0) break
                                done += n
                                if (done > MAX_APK) throw IOException("APK слишком большой.")
                                out.write(buffer, 0, n)
                                digest.update(buffer, 0, n)
                                progress(done, total)
                            }
                        }
                    }
                    if (done == 0L || (total >= 0 && done != total)) throw IOException("APK скачан не полностью.")
                } finally { conn.disconnect() }
                if (digest.digest().hex() != checksum) throw IOException("Контрольная сумма APK не совпала.")
                verifyPackage(context, temp, release)
                if (!temp.renameTo(output)) throw IOException("Не удалось сохранить APK.")
                output
            } finally { temp.delete() }
        }

    fun install(context: Context, file: File) {
        val uri = FileProvider.getUriForFile(context, context.packageName + ".updates", file)
        context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun notify(context: Context, release: UpdateRelease?) {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (release == null) { manager.cancel(NOTIFICATION); return }
        if (!automatic(context)) return
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        if (!manager.areNotificationsEnabled()) return
        if (prefs(context).getLong("notified", 0L) >= release.code) return
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Обновления ChimePort", NotificationManager.IMPORTANCE_LOW))
        if (manager.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) return
        val pending = PendingIntent.getActivity(context, NOTIFICATION,
            Intent(context, MainActivity::class.java).setAction(OPEN_UPDATES).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        manager.notify(NOTIFICATION, Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.chimeport_notification).setContentTitle("Доступно обновление ChimePort")
            .setContentText("Версия ${release.version}. Нажмите, чтобы установить.").setContentIntent(pending)
            .setAutoCancel(true).build())
        prefs(context).edit().putLong("notified", release.code).apply()
    }
}

class UpdateCheckWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        if (!AppUpdates.automatic(applicationContext)) return Result.success()
        return try {
            AppUpdates.notify(applicationContext, AppUpdates.check(applicationContext))
            Result.success()
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (_: Exception) { Result.retry() }
    }
}
