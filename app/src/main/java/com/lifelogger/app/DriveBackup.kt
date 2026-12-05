package com.lifelogger.app

import android.accounts.Account
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Tasks
import java.io.File
import java.nio.ByteBuffer
import java.security.KeyStore
import java.time.YearMonth
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal data class DriveFolder(val id: String, val name: String, val account: String)

internal class DriveBackup(context: Context) {
    private val app = context.applicationContext
    private val settings = app.getSharedPreferences("drive-backup", Context.MODE_PRIVATE)
    private val scheduler = app.getSystemService(JobScheduler::class.java)
    private val keyAlias = "${app.packageName}.drive-backup.v1"

    val folderName: String? get() = settings.getString("name", null)
    val status: String? get() = settings.getString("status", null)
    val lastUpload: Long get() = settings.getLong("lastUpload", 0)

    fun connect(folder: DriveFolder, password: CharArray, zone: ZoneId) {
        val connection = UUID.randomUUID().toString()
        val sealed = sealPassword(password, connection)
        check(settings.edit().clear().putString("connection", connection)
            .putString("folder", folder.id).putString("name", folder.name).putString("account", folder.account)
            .putString("zone", zone.id).putString("password", sealed).commit())
        schedule()
    }

    fun disconnect() {
        check(settings.edit().clear().commit())
        scheduler.cancel(PERIODIC)
        scheduler.cancel(INITIAL)
        keyStore().deleteEntry(keyAlias)
    }

    fun schedule() {
        if (folderName == null) return
        val component = ComponentName(app, DriveBackupJob::class.java)
        fun job(id: Int) = JobInfo.Builder(id, component)
            .setPersisted(true).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
        if (scheduler.getPendingJob(PERIODIC) == null) {
            check(scheduler.schedule(job(PERIODIC).setPeriodic(TimeUnit.HOURS.toMillis(2)).build()) ==
                JobScheduler.RESULT_SUCCESS)
        }
        if (lastUpload == 0L && scheduler.getPendingJob(INITIAL) == null) {
            check(scheduler.schedule(job(INITIAL).build()) == JobScheduler.RESULT_SUCCESS)
        }
    }

    fun sync(checkRunning: () -> Unit): Boolean {
        val config = settings.all
        val connection = config["connection"] as? String ?: return false
        val id = config["folder"] as? String ?: return false
        val account = config["account"] as? String ?: return false
        val zone = ZoneId.of(config.getValue("zone") as String)
        val checkActive = {
            checkRunning()
            check(settings.getString("connection", null) == connection)
        }
        val vault = Vault(app)
        val password = try {
            openPassword(config.getValue("password") as String, connection)
        } catch (_: Exception) {
            recordStatus(connection, "Подключите Google Drive заново")
            return false
        }
        try {
            checkActive()
            val auth = Tasks.await(Identity.getAuthorizationClient(app).authorize(authorization(account)),
                30, TimeUnit.SECONDS)
            if (auth.hasResolution() || auth.accessToken == null) {
                recordStatus(connection, "Подключите Google Drive заново")
                return false
            }
            val drive = DriveBackupApi(checkNotNull(auth.accessToken))
            app.cacheDir.listFiles { file -> file.name.startsWith("journal-month-") && file.extension == "zip" }
                ?.forEach { it.delete() }
            vault.unlockWithMaster(password)
            vault.backupSnapshot(zone, checkActive).use { snapshot ->
                val current = YearMonth.now(zone)
                val remote = drive.archives(id, snapshot.journalId)
                val months = (snapshot.months.keys + remote.map { it.month }).sortedDescending()
                var uploaded = false
                var conflict = false
                for (month in months) {
                    checkActive()
                    if (month > current) continue
                    val archives = remote.filter { it.month == month }
                    if (archives.any { it.closed }) continue
                    val previous = archives.singleOrNull()
                    check(archives.size <= 1) { "В папке несколько рабочих копий одного месяца" }
                    val closed = month < current
                    val fingerprint = snapshot.fingerprint(month)
                    if (previous != null && previous.fingerprint == fingerprint) {
                        if (closed) {
                            drive.closeMonth(previous.id, month)
                            uploaded = true
                        }
                        continue
                    }
                    if (previous != null && previous.publisher != snapshot.publisher &&
                        previous.fingerprint != snapshot.restoredFingerprints[month.toString()]) {
                        // This installation may have restored only a subset of the diary.
                        conflict = true
                        continue
                    }
                    val zip = File.createTempFile("journal-month-", ".zip", app.cacheDir)
                    try {
                        snapshot.writeMonth(month, zip, password, checkActive)
                        checkActive()
                        drive.upload(id, previous?.id, snapshot.journalId, month, closed, fingerprint, snapshot.publisher, zip, checkActive)
                        uploaded = true
                    } finally {
                        zip.delete()
                    }
                }
                checkActive()
                val status = if (conflict) "В папке есть рабочая копия с другого устройства · выберите другую папку"
                    else null
                recordStatus(connection, status, uploaded)
            }
            return false
        } catch (error: Exception) {
            checkActive()
            val accessError = error is DriveRequestException && error.status in listOf(401, 403, 404)
            recordStatus(connection, if (accessError) "Проверьте доступ к папке Google Drive"
                else "Копирование не завершилось · повторим в фоне")
            return !accessError
        } finally {
            vault.lock()
            password.fill('\u0000')
        }
    }

    private fun recordStatus(connection: String, message: String?, uploaded: Boolean = false) {
        synchronized(settings) {
            if (settings.getString("connection", null) != connection) return
            val change = settings.edit().putString("status", message)
            if (uploaded) change.putLong("lastUpload", System.currentTimeMillis())
            change.apply()
        }
    }

    private fun sealPassword(password: CharArray, connection: String): String {
        val bytes = ByteArray(password.size * 2)
        ByteBuffer.wrap(bytes).asCharBuffer().put(password)
        try {
            val store = keyStore()
            val key = store.getKey(keyAlias, null) as? SecretKey ?: KeyGenerator
                .getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
                    init(KeyGenParameterSpec.Builder(keyAlias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                        .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
                    generateKey()
                }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            cipher.updateAAD(connection.toByteArray(Charsets.UTF_8))
            return Base64.encodeToString(cipher.iv + cipher.doFinal(bytes), Base64.NO_WRAP)
        } finally {
            bytes.fill(0)
        }
    }

    private fun openPassword(sealed: String, connection: String): CharArray {
        val encoded = Base64.decode(sealed, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, keyStore().getKey(keyAlias, null), GCMParameterSpec(128, encoded, 0, 12))
        cipher.updateAAD(connection.toByteArray(Charsets.UTF_8))
        val bytes = cipher.doFinal(encoded, 12, encoded.size - 12)
        try {
            return CharArray(bytes.size / 2).also { ByteBuffer.wrap(bytes).asCharBuffer().get(it) }
        } finally {
            bytes.fill(0)
        }
    }

    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    companion object {
        private const val PERIODIC = 2401
        private const val INITIAL = 2402
        private const val DRIVE_FILE = "https://www.googleapis.com/auth/drive.file"
        const val FOLDER_MIME = "application/vnd.google-apps.folder"

        fun authorization(account: String? = null): AuthorizationRequest = AuthorizationRequest.builder()
            .setRequestedScopes(listOf(Scope(DRIVE_FILE))).setOptOutIncludingGrantedScopes(true)
            .apply {
                if (account != null) {
                    setAccount(Account(account, "com.google"))
                } else {
                    setPrompt(AuthorizationRequest.Prompt.CONSENT or AuthorizationRequest.Prompt.SELECT_ACCOUNT)
                    addResourceParameter(AuthorizationRequest.ResourceParameter.PICKER_OAUTH_TRIGGER, "true")
                    addResourceParameter(AuthorizationRequest.ResourceParameter.PICKER_ALLOW_FOLDER_SELECTION, "true")
                    addResourceParameter(AuthorizationRequest.ResourceParameter.PICKER_MIMETYPES, FOLDER_MIME)
                }
            }.build()
    }
}

class DriveBackupJob : JobService() {
    private val main = Handler(Looper.getMainLooper())
    private val active = mutableMapOf<Int, RunningJob>()

    private data class RunningJob(val params: JobParameters, val future: Future<*>)

    override fun onStartJob(params: JobParameters): Boolean {
        val id = params.jobId
        val future = worker.submit {
            val retry = try {
                DriveBackup(applicationContext).sync {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                }
            } catch (_: Exception) {
                true
            }
            if (!Thread.currentThread().isInterrupted) {
                main.post {
                    if (active[id]?.params === params) {
                        active.remove(id)
                        jobFinished(params, retry)
                    }
                }
            }
        }
        active[id] = RunningJob(params, future)
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        active.remove(params.jobId)?.future?.cancel(true)
        return true
    }

    companion object {
        private val worker = Executors.newSingleThreadExecutor()
    }
}
