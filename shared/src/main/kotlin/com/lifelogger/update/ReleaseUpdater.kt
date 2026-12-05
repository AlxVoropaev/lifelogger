package com.lifelogger.update

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.content.pm.FeatureInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Public GitHub Releases only. No account token, recorder data, or other user data is sent. */
class ReleaseUpdater(
    private val activity: Activity,
    private val repository: String = "AlxVoropaev/lifelogger",
    private val watch: Boolean = false,
    private val canPresent: () -> Boolean = { true },
) {
    private val preferences = activity.getSharedPreferences("release-updater", 0)
    private val busy = AtomicBoolean(false)
    private val assetName = if (watch) "lifelogger-watch.apk" else "lifelogger.apk"

    init {
        require(repository.matches(Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")))
    }

    /** Call on app launch; automatic checks are limited to once every six hours. */
    fun checkForUpdates(manual: Boolean = false) {
        if (!canPresent()) return
        val now = System.currentTimeMillis()
        val elapsed = now - preferences.getLong(LAST_SUCCESSFUL_CHECK, 0)
        if (!manual && elapsed in 0 until CHECK_INTERVAL_MS) return
        if (!busy.compareAndSet(false, true)) {
            if (manual) message("Обновление уже проверяется или скачивается")
            return
        }
        if (manual && watch) message("Проверяем обновления…")
        worker.execute {
            try {
                val release = latestRelease()
                ui {
                    busy.set(false)
                    if (!canPresent()) return@ui
                    preferences.edit().putLong(LAST_SUCCESSFUL_CHECK, System.currentTimeMillis()).apply()
                    if (release == null) {
                        if (manual) message("У вас последняя версия")
                    } else if (watch) {
                        download(release)
                    } else {
                        AlertDialog.Builder(activity)
                            .setTitle("Обновление ${release.tag}")
                            .setMessage("Скачать новую версию с GitHub? После проверки APK Android предложит подтвердить установку. Записи и настройки сохранятся.")
                            .setNegativeButton("Позже", null)
                            .setPositiveButton("Скачать") { _, _ -> download(release) }
                            .show()
                    }
                }
            } catch (error: Exception) {
                busy.set(false)
                Log.w(LOG_TAG, "Update check failed", error)
                if (manual) ui {
                    message(if (error is IOException) "Не удалось связаться с GitHub. Проверьте сеть."
                        else error.message ?: "Не удалось проверить обновления")
                }
            }
        }
    }

    /** Call from Activity.onResume() to finish a user-approved unknown-source settings flow. */
    fun resumePendingInstall(): Boolean {
        if (!canPresent()) return false
        val pending = preferences.getString("pending-apk", null)
        val name = pending ?: preferences.getString("ready-apk", null) ?: return false
        if (pending != null && !activity.packageManager.canRequestPackageInstalls()) {
            preferences.edit().remove("pending-apk").apply()
            if (watch) message("Разрешите установку и снова нажмите номер версии")
            return false
        }
        if (!busy.compareAndSet(false, true)) return true
        worker.execute {
            try {
                val apk = UpdaterApkProvider.apkFile(activity.cacheDir, name)
                verifyPackage(apk)
                ui {
                    if (canPresent()) {
                        preferences.edit().remove("ready-apk").remove("pending-apk").apply()
                        if (pending == null) requestInstall(apk) else launchInstaller(apk)
                    }
                }
            } catch (error: Exception) {
                preferences.edit().remove("ready-apk").remove("pending-apk").remove(LAST_SUCCESSFUL_CHECK).apply()
                ui { message(error.message ?: "Не удалось открыть обновление") }
            } finally {
                busy.set(false)
            }
        }
        return true
    }

    private data class Release(val tag: String, val code: Long, val url: URL, val size: Long, val digest: String?)

    private fun latestRelease(): Release? {
        val connection = connect(URL("https://api.github.com/repos/$repository/releases/latest"))
        try {
            if (connection.responseCode == 404) return null // First release has not been published.
            check(connection.responseCode == 200) { "GitHub недоступен (HTTP ${connection.responseCode}). Попробуйте позже." }
            val json = connection.inputStream.use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    check(output.size() + count <= MAX_METADATA_BYTES) { "Слишком большой ответ GitHub" }
                    output.write(buffer, 0, count)
                }
                JSONObject(output.toString("UTF-8"))
            }
            if (json.optBoolean("draft") || json.optBoolean("prerelease")) return null
            val tag = json.getString("tag_name")
            val code = tagVersionCode(tag) ?: return null
            if (code <= installedPackage().longVersionCode) return null
            val assets = json.getJSONArray("assets")
            for (index in 0 until assets.length()) {
                val asset = assets.getJSONObject(index)
                if (asset.optString("name") != assetName || asset.optString("state") != "uploaded") continue
                val url = URL(asset.getString("browser_download_url"))
                check(url.protocol == "https" && url.host == "github.com" &&
                    url.path == "/$repository/releases/download/$tag/$assetName") { "Некорректная ссылка обновления" }
                val size = asset.getLong("size")
                check(size in 1..MAX_APK_BYTES) { "Некорректный размер обновления" }
                val digest = asset.optString("digest").takeIf { it.startsWith("sha256:") }
                    ?.removePrefix("sha256:")
                if (digest != null) check(digest.matches(Regex("[a-fA-F0-9]{64}"))) { "Некорректная контрольная сумма" }
                return Release(tag, code, url, size, digest)
            }
            error("В релизе ${tag.take(40)} пока нет $assetName")
        } finally {
            connection.disconnect()
        }
    }

    private fun download(release: Release) {
        if (!busy.compareAndSet(false, true)) return
        message("Скачиваем обновление…")
        worker.execute {
            val directory = File(activity.cacheDir, "updates").apply { mkdirs() }
            val temporary = File(directory, "download.part.apk")
            try {
                val connection = connect(release.url)
                val hash = MessageDigest.getInstance("SHA-256")
                try {
                    check(connection.responseCode == 200) { "Не удалось скачать APK (HTTP ${connection.responseCode})" }
                    var total = 0L
                    connection.inputStream.use { input ->
                        temporary.outputStream().use { output ->
                            val buffer = ByteArray(32 * 1024)
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                total += count
                                check(total <= release.size && total <= MAX_APK_BYTES) { "Размер APK не совпадает с релизом" }
                                hash.update(buffer, 0, count)
                                output.write(buffer, 0, count)
                            }
                        }
                    }
                    check(total == release.size) { "APK скачан не полностью" }
                } finally {
                    connection.disconnect()
                }
                val digest = hash.digest().joinToString("") { "%02x".format(it) }
                if (release.digest != null) check(digest.equals(release.digest, ignoreCase = true)) { "Контрольная сумма APK не совпадает" }
                val info = verifyPackage(temporary)
                check(info.longVersionCode == release.code) { "Версия APK не совпадает с тегом релиза" }
                val apk = File(directory, "release-${release.code}.apk")
                check(temporary.renameTo(apk)) { "Не удалось сохранить обновление" }
                preferences.edit().putString("ready-apk", apk.name).apply()
                ui {
                    if (canPresent()) {
                        preferences.edit().remove("ready-apk").apply()
                        requestInstall(apk)
                    }
                }
            } catch (error: Exception) {
                Log.w(LOG_TAG, "Update download or verification failed", error)
                preferences.edit().remove(LAST_SUCCESSFUL_CHECK).apply()
                ui { message(error.message ?: "Не удалось скачать обновление") }
            } finally {
                temporary.delete()
                busy.set(false)
            }
        }
    }

    @Suppress("DEPRECATION") // Int flags support Android 12 as well as newer versions.
    private fun installedPackage(): PackageInfo = activity.packageManager.getPackageInfo(
        activity.packageName, PackageManager.GET_SIGNING_CERTIFICATES,
    )

    @Suppress("DEPRECATION")
    private fun verifyPackage(apk: File): PackageInfo {
        check(apk.isFile && apk.length() in 1..MAX_APK_BYTES) { "Файл обновления не найден" }
        val candidate = activity.packageManager.getPackageArchiveInfo(
            apk.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_CONFIGURATIONS
        )
            ?: error("APK повреждён или не поддерживается")
        val installed = installedPackage()
        check(candidate.packageName == installed.packageName) { "APK предназначен для другого приложения" }
        val requiresWatch = candidate.reqFeatures.orEmpty().any {
            it.name == PackageManager.FEATURE_WATCH && it.flags and FeatureInfo.FLAG_REQUIRED != 0
        }
        check(requiresWatch == watch) { "APK предназначен для другого устройства" }
        check(candidate.longVersionCode > installed.longVersionCode) { "Версия APK не новее установленной" }
        fun signers(info: PackageInfo): Set<String> = info.signingInfo?.apkContentsSigners.orEmpty().map {
            MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).joinToString("") { byte -> "%02x".format(byte) }
        }.toSet()
        val currentSigners = signers(installed)
        check(currentSigners.isNotEmpty() && signers(candidate) == currentSigners) {
            "Ключ подписи APK отличается. Обновление отклонено."
        }
        // Parsed signer metadata is an early guard. Android's system installer is the final
        // cryptographic verifier of the complete APK and never receives a silent-install request.
        return candidate
    }

    private fun requestInstall(apk: File) {
        if (activity.packageManager.canRequestPackageInstalls()) {
            launchInstaller(apk)
        } else {
            AlertDialog.Builder(activity)
                .setTitle(if (watch) "Установка APK" else "Разрешение на установку")
                .setMessage(if (watch) "Разрешите установку неизвестных приложений и вернитесь в LifeLogger." else
                    "Разрешите LifeLogger устанавливать обновления в следующем окне Android. Затем Android отдельно запросит подтверждение установки.")
                .setNegativeButton("Отмена", null)
                .setPositiveButton(if (watch) "Настройки" else "Открыть настройки") { _, _ ->
                    try {
                        preferences.edit().putString("pending-apk", apk.name).apply()
                        activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}")))
                    } catch (error: Exception) {
                        preferences.edit().remove("pending-apk").apply()
                        Log.w(LOG_TAG, "Unable to open unknown app source settings", error)
                        message("Не удалось открыть настройки установки")
                    }
                }.show()
        }
    }

    @Suppress("DEPRECATION") // Use the system confirmation with a temporary content URI grant.
    private fun launchInstaller(apk: File) {
        try {
            val uri = Uri.Builder().scheme("content").authority("${activity.packageName}.updates").appendPath(apk.name).build()
            activity.startActivity(Intent(Intent.ACTION_INSTALL_PACKAGE).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                clipData = ClipData.newRawUri("LifeLogger update", uri)
            })
        } catch (error: Exception) {
            Log.w(LOG_TAG, "Unable to open package installer", error)
            message("Не удалось открыть установщик Android")
        }
    }

    private fun connect(url: URL): HttpURLConnection {
        // Follow redirects explicitly: GitHub assets redirect to a signed HTTPS CDN URL.
        var target = url
        repeat(6) {
            check(target.protocol == "https") { "Обновления требуют HTTPS" }
            val connection = (target.openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "LifeLogger-Android")
                setRequestProperty("Accept", if (target.host == "api.github.com") "application/vnd.github+json" else "application/octet-stream")
                if (target.host == "api.github.com") setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            }
            val response = try { connection.responseCode } catch (error: Exception) { connection.disconnect(); throw error }
            if (response !in listOf(301, 302, 303, 307, 308)) return connection
            val location = connection.getHeaderField("Location")
            connection.disconnect()
            check(!location.isNullOrBlank()) { "Некорректное перенаправление GitHub" }
            target = URL(target, location)
        }
        error("Слишком много перенаправлений GitHub")
    }

    private fun ui(action: () -> Unit) = activity.runOnUiThread {
        if (!activity.isFinishing && !activity.isDestroyed) action()
    }

    private fun message(text: String) = Toast.makeText(activity, text, Toast.LENGTH_LONG).show()

    companion object {
        private const val LOG_TAG = "ReleaseUpdater"
        private const val LAST_SUCCESSFUL_CHECK = "last-successful-check"
        private const val CHECK_INTERVAL_MS = 6 * 60 * 60 * 1000L
        private const val MAX_METADATA_BYTES = 512 * 1024
        private const val MAX_APK_BYTES = 200 * 1024 * 1024L
        private val worker = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "release-updater").apply { isDaemon = true } }

        /** The release workflow and Gradle use the same monotonic semantic-version mapping. */
        internal fun tagVersionCode(tag: String): Long? {
            val match = Regex("v([0-9]{1,3})\\.([0-9]{1,3})\\.([0-9]{1,3})").matchEntire(tag) ?: return null
            val (major, minor, patch) = match.destructured
            return (major.toLong() * 1_000_000 + minor.toLong() * 1_000 + patch.toLong()).takeIf { it > 0 }
        }
    }
}

/** Read-only URI grant exposes only downloaded APKs, never recordings or arbitrary files. */
class UpdaterApkProvider : ContentProvider() {
    override fun onCreate(): Boolean = true
    override fun getType(uri: Uri): String = "application/vnd.android.package-archive"

    private fun file(uri: Uri): File {
        val app = context ?: throw FileNotFoundException()
        if (uri.authority != "${app.packageName}.updates" || uri.pathSegments.size != 1) throw FileNotFoundException()
        return apkFile(app.cacheDir, uri.pathSegments.single())
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("Read-only provider")
        return ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val apk = file(uri)
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(columns).apply {
            addRow(columns.map { when (it) { OpenableColumns.DISPLAY_NAME -> apk.name; OpenableColumns.SIZE -> apk.length(); else -> null } })
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException("Read-only provider")
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException("Read-only provider")
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException("Read-only provider")

    companion object {
        internal fun apkFile(cacheDir: File, name: String): File {
            if (!name.matches(Regex("release-[0-9]+\\.apk"))) throw FileNotFoundException("Invalid update path")
            return File(File(cacheDir, "updates"), name)
        }
    }
}
