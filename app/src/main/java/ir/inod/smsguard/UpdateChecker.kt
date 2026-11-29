package ir.inod.smsguard

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import org.json.JSONObject

/**
 * بررسی نسخهٔ جدید از GitHub Releases.
 *
 * قواعد رفتار (طبق خواستهٔ محصول):
 *  - حداکثر یک بررسی در ۲۴ ساعت، در رشتهٔ پس‌زمینه؛ هرگز روی مسیر شروع اپ نمی‌ماند.
 *  - نسخهٔ جدید یک‌بار پرسیده می‌شود. «بعداً» → ۳ روز سکوت و یک پرسش دیگر؛
 *    «بعداً»ی دوم → آن نسخه دیگر هرگز پرسیده نمی‌شود.
 *  - تا وقتی نسخهٔ جدید نصب نشود، دکمهٔ سبز «به‌روزرسانی فوری» در ابزارها می‌ماند.
 */
object UpdateChecker {

    private const val API = "https://api.github.com/repos/turboboy2006/sms-guard/releases/latest"
    private const val PREFS = "update_state"
    private const val KEY_LAST_CHECK = "last_check"
    private const val KEY_SNOOZE_UNTIL = "snooze_until"
    private const val KEY_DECLINED = "declined_version"
    private const val KEY_DECLINE_COUNT = "decline_count"
    private const val KEY_MUTED = "muted_version"
    private const val KEY_LATEST = "latest_version"
    private const val KEY_URL = "latest_url"
    private const val RETRY_DELAY_MS = 3L * 24 * 60 * 60 * 1000

    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "update-check").apply { isDaemon = true }
    }

    data class Info(val version: String, val url: String)

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun currentVersion(context: Context): String = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0"
    }.getOrDefault("0")

    fun cachedLatest(context: Context): Info? {
        val p = prefs(context)
        val v = p.getString(KEY_LATEST, null) ?: return null
        val u = p.getString(KEY_URL, null) ?: return null
        return Info(v, u)
    }

    fun hasPendingUpdate(context: Context): Boolean =
        cachedLatest(context)?.let { isNewer(it.version, currentVersion(context)) } == true

    /** نسخهٔ «v1.0.140» یا «1.0.140» را با نسخهٔ نصب‌شده مقایسه می‌کند. */
    fun isNewer(latest: String, current: String): Boolean {
        val a = numbers(latest)
        val b = numbers(current)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    private fun numbers(v: String): List<Int> =
        v.trim().removePrefix("v").removePrefix("V")
            .split('.', '-', '+')
            .map { part -> part.takeWhile { it.isDigit() }.toIntOrNull() ?: 0 }
            .filterIndexed { index, _ -> index < 4 }

    private fun fetchLatest(): Info? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(API).openConnection() as HttpURLConnection).apply {
                connectTimeout = 6000
                readTimeout = 6000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "PayamBan-Updater")
            }
            if (connection.responseCode != 200) return null
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            val tag = json.optString("tag_name")
            if (tag.isBlank()) return null
            val assets = json.optJSONArray("assets")
            var url = json.optString("html_url")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val candidate = assets.optJSONObject(i)?.optString("browser_download_url").orEmpty()
                    if (candidate.endsWith(".apk", ignoreCase = true)) { url = candidate; break }
                }
            }
            Info(tag, url)
        } catch (t: Throwable) {
            null
        } finally {
            connection?.disconnect()
        }
    }

    /**
     * بررسی پس‌زمینه؛ اگر نسخهٔ جدید بود و کاربر در حالت سکوت نیست، [onNewer] روی رشتهٔ UI صدا زده می‌شود.
     */
    fun checkInBackground(context: Context, force: Boolean = false, onNewer: ((Info) -> Unit)? = null, onDone: (() -> Unit)? = null) {
        val app = context.applicationContext
        val p = prefs(app)
        val now = System.currentTimeMillis()
        val last = p.getLong(KEY_LAST_CHECK, 0L)
        if (!force && now - last < 24L * 60 * 60 * 1000) return
        worker.execute {
            val info = fetchLatest()
            if (info == null) { post(app, onDone); return@execute }
            p.edit().putLong(KEY_LAST_CHECK, now)
                .putString(KEY_LATEST, info.version)
                .putString(KEY_URL, info.url)
                .apply()
            val newer = isNewer(info.version, currentVersion(app))
            if (newer && shouldPrompt(app, info.version) && onNewer != null) {
                post(app) { onNewer(info) }
            } else {
                post(app, onDone)
            }
        }
    }

    private fun post(context: Context, block: (() -> Unit)?) {
        if (block == null) return
        android.os.Handler(context.mainLooper).post(block)
    }

    /**
     * آیا همین حالا باید پرسیده شود؟
     *
     * یک نسخهٔ رد‌شده فقط یک‌بار دیگر (پس از سه روز) پرسیده می‌شود؛ رد دوم
     * یعنی آن نسخه تا ابد ساکت است و فقط دکمهٔ ابزارها می‌ماند.
     */
    fun shouldPrompt(context: Context, version: String): Boolean {
        val p = prefs(context)
        if (p.getString(KEY_MUTED, null) == version) return false
        return System.currentTimeMillis() >= p.getLong(KEY_SNOOZE_UNTIL, 0L)
    }

    /** «بعداً»: ۳ روز سکوت، و رد دوم همان نسخه را برای همیشه خاموش می‌کند. */
    fun decline(context: Context, version: String) {
        val p = prefs(context)
        val count = if (p.getString(KEY_DECLINED, null) == version) {
            p.getInt(KEY_DECLINE_COUNT, 0) + 1
        } else {
            1
        }
        val editor = p.edit()
            .putString(KEY_DECLINED, version)
            .putInt(KEY_DECLINE_COUNT, count)
        if (count >= 2) {
            editor.putString(KEY_MUTED, version).remove(KEY_SNOOZE_UNTIL)
        } else {
            editor.putLong(KEY_SNOOZE_UNTIL, System.currentTimeMillis() + RETRY_DELAY_MS)
        }
        editor.apply()
    }

    /** بررسی دستی از ابزارها: همهٔ «سکوت»ها پاک می‌شوند. */
    fun resetPostpone(context: Context) {
        prefs(context).edit()
            .remove(KEY_DECLINED).remove(KEY_DECLINE_COUNT)
            .remove(KEY_MUTED).remove(KEY_SNOOZE_UNTIL).apply()
    }

    /** دانلود APK و اجرای نصب. فقط از یک Activity زنده صدا زده می‌شود. */
    fun downloadAndInstall(activity: Activity, info: Info, onProgress: (Int) -> Unit, onError: (String) -> Unit) {
        worker.execute {
            var connection: HttpURLConnection? = null
            try {
                connection = (URL(info.url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15000
                    readTimeout = 30000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "PayamBan-Updater")
                }
                if (connection.responseCode !in 200..299) {
                    post(activity) { onError("HTTP ${'$'}{connection.responseCode}") }
                    return@execute
                }
                val total = connection.contentLength.toLong()
                val target = File(activity.cacheDir, "payamban-update.apk")
                connection.inputStream.use { input ->
                    target.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var written = 0L
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            written += read
                            if (total > 0) post(activity) { onProgress(((written * 100) / total).toInt()) }
                        }
                    }
                }
                post(activity) { install(activity, target, onError) }
            } catch (t: Throwable) {
                post(activity) { onError(t.message ?: "network error") }
            } finally {
                connection?.disconnect()
            }
        }
    }

    private fun install(activity: Activity, apk: File, onError: (String) -> Unit) {
        try {
            val uri: Uri = androidx.core.content.FileProvider.getUriForFile(
                activity, activity.packageName + ".files", apk
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(intent)
        } catch (t: Throwable) {
            onError(t.message ?: "install failed")
        }
    }
}
