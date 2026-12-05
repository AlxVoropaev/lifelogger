package com.lifelogger.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.app.KeyguardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG
import android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import android.hardware.biometrics.BiometricPrompt
import android.media.ExifInterface
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.view.Gravity
import android.view.View
import android.view.Window
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.lifelogger.update.ReleaseUpdater
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import com.lifelogger.storage.EncryptedRecorder
import com.lifelogger.storage.EncryptedSpool
import com.lifelogger.storage.Mp3Encoder
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import javax.crypto.Cipher
import kotlin.math.max
import kotlin.math.roundToInt

internal fun feedExcerpt(value: String): String {
    if (value.codePointCount(0, value.length) <= 1000) return value
    return value.substring(0, value.offsetByCodePoints(0, 1000)) + "…"
}

class MainActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private val lockWhilePicking = Runnable { if (!foreground && picker != null) lock() }
    private lateinit var vault: Vault
    private lateinit var audio: JournalAudio
    private lateinit var updater: ReleaseUpdater
    private lateinit var page: LinearLayout
    private lateinit var content: LinearLayout
    private lateinit var scroll: ScrollView
    private var feedScroll = 0
    private val driveBackup by lazy { DriveBackup(applicationContext) }
    private val polza by lazy { PolzaSettings(applicationContext) }
    private val locale = Locale.forLanguageTag("ru-RU")
    private val dayFormat = DateTimeFormatter.ofPattern("d MMMM", locale)
    private val fullDateFormat = DateTimeFormatter.ofPattern("d MMMM yyyy", locale)
    private val timeFormat = DateTimeFormatter.ofPattern("HH:mm", locale)
    private var screen = Screen.LOCK
    private var draft: JournalEntry? = null
    private var returnToFeed = false
    private var editorOriginal: JournalEntry? = null
    private var draftImport: Future<Result<ImportedMedia>>? = null
    private var draftCompletion: Future<Result<Unit>>? = null
    private var draftSaveError: String? = null
    private var pendingDraftTranscriptionId: String? = null
    private var needsPinMigration = false
    private var locking = false
    private var bodyInput: EditText? = null
    private var transcriptView: TextView? = null
    private var recordingStop: Button? = null
    private val waveformWorker = Executors.newSingleThreadExecutor()
    private val waveformJobs = mutableListOf<Future<*>>()
    private var recordTimer: TextView? = null
    private val recordingTick = object : Runnable {
        private var startedAt = 0L

        fun start() {
            startedAt = SystemClock.elapsedRealtime()
            run()
        }

        override fun run() {
            if (!audio.isRecording || screen != Screen.RECORD) return
            val seconds = (SystemClock.elapsedRealtime() - startedAt) / 1000
            recordTimer?.text = String.format(locale, "%02d:%02d", seconds / 60, seconds % 60)
            handler.postDelayed(this, 250)
        }
    }
    private var statusText: TextView? = null
    private var importing = false
    private var busy = false
    private var picker: Int? = null
    private var documentTransfer: DocumentTransfer? = null
    private var restoreSelection: List<File> = emptyList()
    @Volatile private var generation = 0
    private var foreground = false
    private var playback: MediaPlayer? = null
    private var playbackSource: MediaDataSource? = null
    private var playbackButton: ImageButton? = null
    private var playbackStatus: TextView? = null
    private var playbackReady = false
    private var preview: Dialog? = null
    private var secretDialog: AlertDialog? = null
    private var devicePrompt: CancellationSignal? = null
    private var promptSecret: CharArray? = null
    private var resumeDeviceAuth: (() -> Unit)? = null
    private var transcribing = false
    private var audioInboxPending = false
    private var audioQueueCount: TextView? = null
    private var inboxTranscriptionPending = false
    private var inboxUpload: AudioInbox.Transcription? = null
    private var inboxTranscript: InboxTranscript? = null
    private var viewedEntryId: String? = null
    private val inboxAudio by lazy { JournalAudio(applicationContext) }
    private val audioInboxListener: () -> Unit = {
        audioInboxPending = true
        refreshAudioQueueCount()
        drainAudioInbox()
    }

    private val backgroundColor by lazy { getColor(R.color.journal_background) }
    private val surfaceColor by lazy { getColor(R.color.journal_surface) }
    private val secondarySurfaceColor by lazy { getColor(R.color.journal_secondary_surface) }
    private val dividerColor by lazy { getColor(R.color.journal_divider) }
    private val onPrimaryColor by lazy { getColor(R.color.journal_on_primary) }
    private val dangerColor by lazy { getColor(R.color.journal_danger) }
    private val dangerSurface by lazy { getColor(R.color.journal_danger_surface) }
    private val outlineColor by lazy { getColor(R.color.journal_outline) }
    private val primaryColor by lazy { getColor(R.color.journal_primary) }
    private val accentColor by lazy { getColor(R.color.journal_accent) }
    private val textColor by lazy { getColor(R.color.journal_text) }
    private val mutedColor by lazy { getColor(R.color.journal_muted) }
    private val rippleColor by lazy { ColorStateList.valueOf(getColor(R.color.journal_ripple)) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.setDecorFitsSystemWindows(false)
        if (!startupCleanupScheduled) {
            startupCleanupScheduled = true
            worker.execute {
                File(cacheDir, "vault-playback").deleteRecursively()
                File(cacheDir, "widget-recordings").deleteRecursively()
                cacheDir.listFiles { file ->
                    file.name.startsWith("journal-recording-") ||
                        (file.extension == "sealed" && file.name.startsWith("lifelogger-document-")) ||
                        file.name.startsWith("journal-restore-")
                }?.forEach { it.delete() }
            }
        }
        vault = Vault(applicationContext)
        worker.execute { runCatching { driveBackup.schedule() } }
        needsPinMigration = vault.needsPinMigration()
        audio = JournalAudio(applicationContext)
        updater = ReleaseUpdater(this, BuildConfig.GITHUB_REPOSITORY)
        AudioInbox.addListener(audioInboxListener)
        showGate()
    }

    override fun onResume() {
        super.onResume()
        foreground = true
        CompactRecordingWidget.refresh(this)
        handler.removeCallbacks(lockWhilePicking)
        resumeDeviceAuth?.invoke()
        updater.resumePendingInstall()
        drainAudioInbox()
    }

    override fun onStop() {
        super.onStop()
        foreground = false
        // Android may place the credential screen above this locked activity.
        if (devicePrompt != null) return
        if (picker == null) {
            lock()
        } else {
            captureDraftCheckpoint()?.let { checkpoint ->
                worker.execute { checkpointDraft(checkpoint) }
            }
            handler.postDelayed(lockWhilePicking, 120_000L)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        generation++
        clearDevicePrompt()
        cancelDocumentTransfer()
        restoreSelection.forEach { it.delete() }
        AudioInbox.removeListener(audioInboxListener)
        waveformWorker.shutdownNow()
        handler.removeCallbacks(lockWhilePicking)
        handler.removeCallbacks(recordingTick)
        stopPlayback()
        audio.close()
        cancelInboxTranscription()
        inboxAudio.close()
        worker.execute { vault.lock() }
    }

    @Deprecated("Back navigation for platform Views")
    override fun onBackPressed() {
        if (documentTransfer != null) {
            cancelDocumentTransfer()
            busy = false
            message("Операция с файлом отменена.")
            return
        }
        if (busy) return
        when (screen) {
            Screen.EDITOR -> confirmDiscard()
            Screen.RECORD -> stopRecording()
            Screen.SETTINGS, Screen.ENTRY -> showFeed()
            Screen.SPEECH -> showSettings()
            Screen.BACKUP -> showSettings()
            Screen.RESTORE -> closeRestore()
            Screen.FEED -> lock()
            Screen.LOCK -> super.onBackPressed()
        }
    }

    private fun layout(newScreen: Screen) {
        if (::scroll.isInitialized && screen == Screen.FEED && newScreen != Screen.LOCK) feedScroll = scroll.scrollY
        if (screen == Screen.EDITOR && newScreen != Screen.EDITOR) inboxTranscriptionPending = true
        screen = newScreen
        bodyInput = null
        transcriptView = null
        recordingStop = null
        waveformJobs.forEach { it.cancel(true) }
        waveformJobs.clear()
        recordTimer = null
        audioQueueCount = null
        handler.removeCallbacks(recordingTick)
        statusText = null
        page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(backgroundColor)
            isFocusableInTouchMode = true
            setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                val keyboard = insets.getInsets(WindowInsets.Type.ime())
                view.setPadding(bars.left, bars.top, bars.right, max(bars.bottom, keyboard.bottom))
                insets
            }
        }
        scroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
        }
        content = column().apply { setPadding(dp(20), dp(8), dp(20), dp(20)) }
        scroll.addView(content, FrameLayout.LayoutParams(-1, -2))
        page.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(page)
        page.requestFocus()
        page.requestApplyInsets()
    }

    private fun showGate() {
        feedScroll = 0
        layout(Screen.LOCK)
        if (vault.isInitialized) add(View(this), height = dp(32))
        add(brandIcon(), 16, width = dp(56), height = dp(56))
        if (vault.isInitialized) {
            add(label("LIFELOGGER"), 6)
            add(display("Личный дневник", 32), 12)
            addAudioQueueCount()
            val actions = column()
            if (needsPinMigration) {
                add(text("Для перехода на вход через Android один раз введите прежний PIN дневника или мастер-пароль.", 16, mutedColor), 26)
                val pin = field("Прежний PIN дневника", pin = true)
                addPasswordField(content, "Прежний PIN дневника", pin)
                actions.addView(button("Перейти на системный вход", true) {
                    rebindDevice(takeSecret(pin), legacyPin = true)
                })
            } else {
                add(text("Откройте дневник отпечатком пальца или кодом блокировки телефона.", 16, mutedColor), 26)
                actions.addView(button("Открыть дневник", true) {
                    authenticateDevice { cipher -> vault.unlockWithDevice(cipher) }
                })
            }
            actions.addView(button("Восстановить вход мастер-паролем") {
                askForMaster("Восстановление входа") { password -> rebindDevice(password) }
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            addFooter(actions)
            return
        }

        add(label("ПЕРВЫЙ ЗАПУСК"), 6)
        add(display("Создать дневник", 32), 12)
        addAudioQueueCount()
        add(text("Мастер-пароль нужен для восстановления входа и открытия резервных копий. Для обычного входа используйте блокировку Android.", 16, mutedColor), 16)
        val master = field("", secret = true)
        val confirmation = field("", secret = true)
        addPasswordField(content, "Мастер-пароль", master)
        add(text("От 12 символов", 14, mutedColor), 12)
        addPasswordField(content, "Повторите пароль", confirmation)
        val validationError = text("", 14, textColor).apply {
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        add(validationError, 12)
        val actions = column()
        actions.addView(button("Создать дневник", true) {
            if (master.length() !in 12..1024) {
                validationError.text = "Введите мастер-пароль длиной от 12 до 1024 символов."
                validationError.visibility = View.VISIBLE
                master.requestFocus()
                return@button
            }
            val matches = master.length() == confirmation.length() &&
                master.text.indices.all { master.text[it] == confirmation.text[it] }
            if (!matches) {
                validationError.text = "Мастер-пароли не совпадают. Исправьте повторный ввод."
                validationError.visibility = View.VISIBLE
                confirmation.requestFocus()
                return@button
            }
            validationError.text = ""
            validationError.visibility = View.GONE
            val password = takeSecret(master)
            confirmation.text.clear()
            authenticateDevice(binding = true, secret = password) { cipher -> vault.setup(password, cipher) }
        })
        actions.addView(button("Восстановить из копии") { showRestore() },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        addFooter(actions)
    }

    private fun rebindDevice(secret: CharArray, legacyPin: Boolean = false) {
        authenticateDevice(binding = true, secret = secret) { cipher ->
            if (legacyPin) vault.unlockWithLegacyPin(secret) else vault.unlockWithMaster(secret)
            try {
                vault.bindDevice(cipher)
            } catch (error: Exception) {
                vault.lock()
                throw error
            }
        }
    }

    private fun authenticateDevice(
        binding: Boolean = false,
        secret: CharArray? = null,
        successMessage: String? = null,
        onFailure: (() -> Unit)? = null,
        action: (Cipher) -> Unit
    ) {
        if (!foreground || devicePrompt != null || busy || locking) {
            wipe(secret)
            return
        }
        if (!getSystemService(KeyguardManager::class.java).isDeviceSecure) {
            wipe(secret)
            message("Настройте PIN, пароль или графический ключ в настройках блокировки Android.")
            return
        }

        val signal = CancellationSignal()
        devicePrompt = signal
        promptSecret = secret
        try {
            val cipher = if (binding) vault.prepareDeviceBinding() else vault.prepareDeviceUnlock()
            BiometricPrompt.Builder(this)
                .setTitle(if (binding) "Настроить вход в дневник" else "Открыть дневник")
                .setAllowedAuthenticators(BIOMETRIC_STRONG or DEVICE_CREDENTIAL)
                .build()
                .authenticate(BiometricPrompt.CryptoObject(cipher), signal, mainExecutor,
                    object : BiometricPrompt.AuthenticationCallback() {
                        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                            if (devicePrompt !== signal) return
                            val authenticatedCipher = result.cryptoObject?.cipher
                            if (authenticatedCipher == null) {
                                clearDevicePrompt()
                                message("Android не подтвердил доступ к ключу. Попробуйте снова.")
                                return
                            }
                            resumeDeviceAuth = {
                                // The worker now owns the secret and clears it even if the screen closes.
                                promptSecret = null
                                devicePrompt = null
                                resumeDeviceAuth = null
                                work({
                                    try { action(authenticatedCipher) } finally { wipe(secret) }
                                }, onFailure = { onFailure?.invoke() }, showErrorToast = onFailure == null) {
                                    afterUnlock()
                                    successMessage?.let(::message)
                                }
                            }
                            if (foreground) resumeDeviceAuth?.invoke()
                        }

                        override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                            if (devicePrompt !== signal) return
                            clearDevicePrompt()
                            if (foreground && errorCode != BiometricPrompt.BIOMETRIC_ERROR_CANCELED &&
                                errorCode != BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED) {
                                message(errString.toString())
                            }
                        }
                    })
        } catch (_: Exception) {
            clearDevicePrompt()
            message(if (binding) "Не удалось настроить вход через Android. Попробуйте снова."
                else "Ключ устройства недоступен. Восстановите вход мастер-паролем.")
        }
    }

    private fun clearDevicePrompt() {
        val signal = devicePrompt
        devicePrompt = null
        resumeDeviceAuth = null
        wipe(promptSecret)
        promptSecret = null
        signal?.cancel()
    }

    private fun afterUnlock() {
        needsPinMigration = false
        audioInboxPending = true
        work({
            val recovered = JournalAudio.retryEditorRecordings(applicationContext, vault)
            val saved = vault.readDraft()
            val original = if (saved != null && !saved.fromFeed) {
                runCatching { vault.readEntry(saved.entry.id) }.getOrNull()
            } else null
            Triple(saved, original, recovered)
        }, onFailure = { showFeed() }) { (saved, original, recoveryFailures) ->
            if (saved == null) {
                showFeed()
            } else {
                openEditor(saved.entry, saved.fromFeed, original)
                val pending = saved.entry.attachments.firstOrNull {
                    it.id == saved.pendingTranscriptionId && it.mimeType.startsWith("audio/")
                }
                pendingDraftTranscriptionId = pending?.id
                if (pending != null && polza.connected) {
                    recognize(pending, saved.entry.id, retry = false)
                }
            }
            if (recoveryFailures > 0) message("Не удалось восстановить некоторые аудиозаписи из редактора.")
            draftSaveError?.let(::message)
            draftSaveError = null
            if (!BuildConfig.DEBUG && foreground) updater.checkForUpdates()
        }
    }

    private fun addAudioQueueCount() {
        val countView = text("", 14, mutedColor).apply {
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        audioQueueCount = countView
        add(countView, 8)
        refreshAudioQueueCount()
    }

    private fun refreshAudioQueueCount() {
        val countView = audioQueueCount ?: return
        worker.execute {
            val count = AudioInbox.pendingCount(applicationContext)
            runOnUiThread {
                if (!isDestroyed && audioQueueCount === countView) {
                    val message = if (count > 0) "Аудиозаписей в очереди: $count" else ""
                    if (countView.text != message) countView.text = message
                    countView.visibility = if (count > 0) View.VISIBLE else View.GONE
                }
            }
        }
    }

    private fun drainAudioInbox() {
        if (busy || !foreground || screen == Screen.LOCK || screen == Screen.RECORD || isDestroyed ||
            picker != null || secretDialog != null
        ) return
        if (audioInboxPending) {
            audioInboxPending = false
            work({
                val pending = QuickRecordingService.retryRecordings(applicationContext)
                val result = AudioInbox.drain(applicationContext, vault, autoTranscribe = polza.connected)
                result.copy(failed = result.failed + pending)
            }) { result ->
                inboxTranscriptionPending = true
                if (result.failed > 0) message("Не удалось прочитать некоторые входящие аудиозаписи. Они сохранены для повторной попытки.")
                if (result.imported > 0 && screen == Screen.FEED) showFeed()
            }
        } else if (polza.connected) {
            processInboxTranscription()
        }
    }

    private fun processInboxTranscription() {
        val editingId = draft?.id
        val completed = inboxTranscript
        if (completed != null) {
            if (completed.job.entryId != editingId) saveInboxTranscript(completed)
            return
        }
        if (inboxUpload != null || !inboxTranscriptionPending) return
        inboxTranscriptionPending = false
        work({
            val job = AudioInbox.nextTranscription(applicationContext, editingId) ?: return@work null
            val prepared = runCatching {
                val entry = vault.readEntry(job.entryId)?.takeIf { it.transcript.isBlank() }
                entry?.attachments?.firstOrNull(job.source::owns)
            }
            job to prepared
        }) { next ->
            if (next != null) {
                val (job, prepared) = next
                prepared.fold({ media ->
                    if (media == null) inboxTranscript = InboxTranscript(job, null, Result.success(null))
                    else uploadInboxAudio(job, media)
                }, { inboxTranscript = InboxTranscript(job, null, Result.failure(it)) })
            }
        }
    }

    private fun uploadInboxAudio(job: AudioInbox.Transcription, attachment: Attachment) {
        inboxUpload = job
        val complete: (Result<String>) -> Unit = { result ->
            if (inboxUpload == job) {
                inboxUpload = null
                inboxTranscript = InboxTranscript(job, attachment, result)
                drainAudioInbox()
            }
        }
        runCatching { inboxAudio.transcribeOnline(polza, attachment, { vault.openAttachment(attachment) }, complete) }
            .onFailure { complete(Result.failure(it)) }
    }

    private fun saveInboxTranscript(completed: InboxTranscript) {
        inboxTranscript = null
        work({
            val updated = completed.result.getOrNull()?.let { transcript ->
                vault.saveQueuedTranscript(completed.job.entryId, requireNotNull(completed.attachment), transcript)
            }
            AudioInbox.finishTranscription(applicationContext, completed.job)
            updated
        }) { entry ->
            inboxTranscriptionPending = true
            if (completed.result.isFailure) message("Не удалось распознать входящую запись. Аудио сохранено, распознавание можно повторить вручную.")
            if (entry != null) {
                if (screen == Screen.FEED) showFeed()
                if (screen == Screen.ENTRY && viewedEntryId == entry.id) showEntry(entry)
            }
        }
    }

    private fun cancelInboxTranscription() {
        inboxUpload = null
        inboxTranscript = null
        inboxAudio.cancelTranscription()
    }

    private fun showFeed() {
        stopPlayback()
        layout(Screen.FEED)
        val feed = scroll
        addBar("Lifelogger", showBrand = true,
            action = iconButton(R.drawable.ic_journal_settings, "Настройки") { showSettings() })
        addFooter(row().apply {
            addView(button("+  Новая запись", true) { openEditor(JournalEntry(), fromFeed = true) },
                LinearLayout.LayoutParams(0, -2, 1f))
            addView(iconButton(R.drawable.ic_journal_mic, "Быстрая голосовая заметка", outlined = true) {
                openEditor(JournalEntry(), fromFeed = true)
                requestRecording()
            }, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(8) })
        })
        work({ vault.readEntries() }) { result ->
            if (screen != Screen.FEED || scroll !== feed) return@work
            val missing = result.corruptEntryCount
            if (missing > 0) {
                add(info("Не удалось открыть: $missing", "Другие записи доступны. Полная копия не создаётся, пока есть повреждённые записи.", error = true), 16)
            }
            val entries = result.entries
            if (entries.isEmpty() && missing == 0) {
                add(heading("Здесь будут ваши дни", 20), 8)
                add(text("Начните с пары строк, фотографии или голосовой заметки.", 16, mutedColor))
            }
            val groups = entries.sortedByDescending { it.timestamp }
                .groupBy { Instant.ofEpochMilli(it.timestamp).atZone(ZoneId.systemDefault()).toLocalDate() }
            var month: YearMonth? = null
            val monthFormat = DateTimeFormatter.ofPattern("LLLL", locale)
            val weekdayFormat = DateTimeFormatter.ofPattern("EEEE", locale)
            val today = LocalDate.now()
            for ((day, values) in groups) {
                val entryMonth = YearMonth.from(day)
                if (month != entryMonth) {
                    month = entryMonth
                    add(label("Личный дневник · ${day.year}"), 4)
                    add(display(day.format(monthFormat).replaceFirstChar { it.uppercase(locale) }, 32), 16)
                }
                val weekday = day.format(weekdayFormat)
                val dayLabel = when (day) {
                    today -> "Сегодня, $weekday"
                    today.minusDays(1) -> "Вчера, $weekday"
                    else -> weekday.replaceFirstChar { it.uppercase(locale) }
                }
                add(row().apply {
                    isAccessibilityHeading = true
                    contentDescription = "${day.format(fullDateFormat)}, $dayLabel"
                    addView(display(day.dayOfMonth.toString(), 23))
                    addView(text(dayLabel, 14, mutedColor), LinearLayout.LayoutParams(-2, -2).apply {
                        marginStart = dp(10)
                    })
                }, 6)
                for (entry in values) {
                    add(divider(), height = dp(1))
                    val tile = row().apply {
                        gravity = Gravity.TOP
                        minimumHeight = dp(52)
                        setPadding(0, dp(10), 0, dp(10))
                        background = RippleDrawable(rippleColor, null, rounded(Color.WHITE, 8))
                        isFocusable = true
                        setOnClickListener { if (!busy) showEntry(entry) }
                    }
                    tile.addView(label(time(entry)), LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(12) })
                    val summary = column()
                    val excerpt = entry.text.ifBlank { entry.transcript }
                    if (excerpt.isNotBlank()) summary.addView(text(feedExcerpt(excerpt), 16, textColor))
                    if (entry.attachments.isNotEmpty()) {
                        summary.addView(attachmentIcons(entry), LinearLayout.LayoutParams(-1, -2).apply {
                            if (excerpt.isNotBlank()) topMargin = dp(5)
                        })
                    }
                    tile.addView(summary, LinearLayout.LayoutParams(0, -2, 1f))
                    add(tile)
                }
                add(View(this), height = dp(16))
            }
            val previousScroll = feedScroll
            feed.post { if (scroll === feed) feed.scrollTo(0, previousScroll) }
        }
    }

    private fun showEntry(entry: JournalEntry) {
        stopPlayback()
        layout(Screen.ENTRY)
        viewedEntryId = entry.id
        val more = iconButton(R.drawable.ic_journal_more, "Действия с записью") { }
        more.setOnClickListener {
            if (busy) return@setOnClickListener
            PopupMenu(this, more).apply {
                val delete = menu.add("Удалить запись")
                setOnMenuItemClickListener {
                    if (it !== delete) return@setOnMenuItemClickListener false
                    preview = AlertDialog.Builder(this@MainActivity).setTitle("Удалить запись?")
                        .setMessage("Запись останется в ранее сохранённых резервных копиях.")
                        .setNegativeButton("Отмена", null)
                        .setPositiveButton("Удалить") { _, _ ->
                            work({ vault.deleteEntry(entry.id) }) { showFeed() }
                        }.show().also { dialog -> dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE) }
                    true
                }
                show()
            }
        }
        addBar("Запись", ::showFeed, more)
        val date = Instant.ofEpochMilli(entry.timestamp).atZone(ZoneId.systemDefault()).toLocalDate()
        val dateLabel = if (date.year == LocalDate.now().year) date.format(dayFormat) else date.format(fullDateFormat)
        add(label(date.format(DateTimeFormatter.ofPattern("EEEE", locale)).replaceFirstChar { it.uppercase(locale) } + " · ${time(entry)}"), 4)
        add(display(dateLabel, 24), 12)
        if (entry.text.isNotBlank()) add(text(entry.text, 17, textColor).apply { setTextIsSelectable(true) }, 16)
        entry.attachments.filter { it.mimeType.startsWith("image/") }.forEachIndexed { index, attachment ->
            if (index < 3) addPhotoPreview(attachment)
            else add(button(attachment.name) { showAttachment(attachment) }, 8)
        }
        val recordings = entry.attachments.filterNot { it.mimeType.startsWith("image/") }
        if (recordings.isNotEmpty()) add(heading("Аудио", 19), 8)
        recordings.forEach { attachment ->
            addAudio(attachment)
            addRetryButton(attachment, entry)
        }
        if (entry.transcript.isNotBlank()) {
            add(heading("Расшифровка", 19), 6)
            add(text(entry.transcript, 16, textColor).apply { setTextIsSelectable(true) }, 18)
        }
        addFooter(button("Редактировать", true) { openEditor(entry, fromFeed = false) })
    }

    private fun openEditor(entry: JournalEntry, fromFeed: Boolean, original: JournalEntry? = entry) {
        draft = entry
        pendingDraftTranscriptionId = null
        returnToFeed = fromFeed
        editorOriginal = if (fromFeed) null else original
        draftCompletion = null
        renderEditor()
    }

    private fun renderEditor() {
        val entry = draft ?: return
        stopPlayback()
        layout(Screen.EDITOR)
        addBar("Дневник", ::confirmDiscard)
        val date = Instant.ofEpochMilli(entry.timestamp).atZone(ZoneId.systemDefault()).toLocalDate()
        add(label(date.format(DateTimeFormatter.ofPattern("d MMMM · EEEE", locale))), 4)
        add(display(if (returnToFeed) "Новая запись" else "Редактирование", 24), 12)
        bodyInput = field("Что хочется запомнить?", multiline = true).apply {
            minLines = 7
            minHeight = dp(184)
            setText(entry.text)
        }
        addLabeledField("Текст записи", requireNotNull(bodyInput), 12)
        val tools = row()
        addTool(tools, iconButton(R.drawable.ic_journal_photo, "Добавить фото", outlined = true) {
            captureDraft()
            launchPicker(IMAGE, "image/*")
        })
        addTool(tools, iconButton(R.drawable.ic_journal_mic, "Записать аудио", outlined = true, click = ::requestRecording))
        addTool(tools, iconButton(R.drawable.ic_journal_clip, "Добавить аудиофайл", outlined = true) {
            captureDraft()
            launchPicker(AUDIO, "audio/*")
        })
        add(tools, 8)
        statusText = text("", 14, mutedColor).apply {
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        add(requireNotNull(statusText), 8)
        for (attachment in entry.attachments) {
            val item = row()
            val media = if (attachment.mimeType.startsWith("image/")) {
                button(attachment.name) { showAttachment(attachment) }
            } else audioCard(attachment)
            item.addView(media, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
            item.addView(button("Убрать") {
                if (audio.isRecording || importing || busy || transcribing) return@button
                val current = captureDraft() ?: return@button
                draft = current.copy(attachments = current.attachments.filterNot { it.id == attachment.id })
                renderEditor()
            }.apply { contentDescription = "Убрать ${attachment.name}" })
            add(item, 6)
            addRetryButton(attachment, entry)
        }
        transcriptView = text(entry.transcript, 16, textColor).apply { setTextIsSelectable(true) }
        val transcriptSection = column().apply {
            visibility = if (entry.transcript.isBlank()) View.GONE else View.VISIBLE
            addView(heading("Расшифровка", 19), LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
            addView(requireNotNull(transcriptView))
        }
        add(transcriptSection, 12)
        addFooter(button("Сохранить", true) {
            if (audio.isRecording || importing) {
                updateEditorStatus("Остановите запись и дождитесь сохранения аудио.")
                return@button
            }
            val updated = captureDraft() ?: return@button
            if (updated.text.isBlank() && updated.transcript.isBlank() && updated.attachments.isEmpty()) {
                bodyInput?.error = "Добавьте текст, фото или аудио."
                return@button
            }
            if (transcribing) {
                preview = AlertDialog.Builder(this).setTitle("Расшифровка ещё идёт")
                    .setMessage("Аудио уже в черновике. Можно сохранить запись без расшифровки.")
                    .setNegativeButton("Подождать", null)
                    .setPositiveButton("Сохранить без расшифровки") { _, _ ->
                        audio.cancelTranscription()
                        transcribing = false
                        saveDraft(updated)
                    }.show()
                return@button
            }
            saveDraft(updated)
        })
    }

    private fun updateEditorStatus(value: String) {
        statusText?.apply {
            text = value
            visibility = View.VISIBLE
        }
    }

    private fun saveDraft(updated: JournalEntry) {
        draftCompletion = work({
            vault.saveEntry(updated)
            vault.clearDraft()
        }) {
            draft = null
            editorOriginal = null
            if (returnToFeed) showFeed() else showEntry(updated)
        }
    }

    private fun captureDraft(): JournalEntry? {
        val entry = draft ?: return null
        return entry.copy(text = bodyInput?.text?.toString() ?: entry.text).also { draft = it }
    }

    private fun captureDraftCheckpoint(): JournalDraft? = captureDraft()?.let { entry ->
        val pending = pendingDraftTranscriptionId?.takeIf { id -> entry.attachments.any { it.id == id } }
        JournalDraft(entry, returnToFeed, pending)
    }

    private fun confirmDiscard() {
        if (busy || importing) return
        val current = captureDraft() ?: return
        val changed = if (returnToFeed) {
            current.text.isNotEmpty() || current.transcript.isNotEmpty() || current.attachments.isNotEmpty()
        } else current != editorOriginal
        if (!changed && !audio.isRecording && !transcribing) {
            closeEditor()
            return
        }
        preview = AlertDialog.Builder(this).setTitle("Закрыть редактор?")
            .setMessage("Несохранённые изменения будут потеряны.")
            .setNegativeButton("Продолжить", null)
            .setPositiveButton("Закрыть") { _, _ -> closeEditor() }.show()
    }

    private fun closeEditor() {
        val original = editorOriginal
        draftCompletion = work({ vault.clearDraft() }) {
            audio.close()
            audio = JournalAudio(applicationContext)
            transcribing = false
            draft = null
            editorOriginal = null
            if (returnToFeed || original == null) showFeed() else showEntry(original)
        }
    }

    private fun requestRecording() {
        if (busy || importing || audio.isRecording) return
        if (transcribing) {
            message("Дождитесь окончания распознавания.")
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MICROPHONE)
            return
        }
        startRecording()
    }

    private fun stopRecording() {
        if (busy || importing || !audio.isRecording) return
        handler.removeCallbacks(recordingTick)
        recordingStop?.isEnabled = false
        updateEditorStatus("Сохраняем аудио…")
        importMedia(RECORDING_NAME, RECORDING_MIME, audio.finishRecording(), captured = true)
    }

    private fun startRecording() {
        val entry = captureDraft() ?: return
        val id = "${UUID.randomUUID()}_${System.currentTimeMillis()}_${entry.id}"
        runCatching { audio.startRecording(id, ::stopRecording) }
            .onSuccess {
                (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                    .hideSoftInputFromWindow(page.windowToken, 0)
                stopPlayback()
                layout(Screen.RECORD)
                addBar("Голосовая заметка", ::stopRecording)
                add(display("Запись звука", 32), 16)
                add(heading("Идёт запись", 16), 6)
                recordTimer = display("00:00", 44)
                add(requireNotNull(recordTimer), 16)
                statusText = text("", 14, mutedColor).apply {
                    accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                }
                add(requireNotNull(statusText), 8)
                recordingStop = button("Остановить", true, ::stopRecording).apply {
                    backgroundTintList = ColorStateList.valueOf(dangerColor)
                }
                addFooter(requireNotNull(recordingStop))
                recordingTick.start()
            }
            .onFailure { updateEditorStatus(it.message ?: "Микрофон недоступен.") }
    }

    @Deprecated("Platform permission callback")
    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        CompactRecordingWidget.refresh(this)
        if (code == MICROPHONE && screen == Screen.EDITOR) {
            if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) startRecording()
            else updateEditorStatus("Разрешите доступ к микрофону в настройках Android или добавьте аудиофайл.")
        }
    }

    private fun importMedia(name: String, mime: String, source: Future<File>, captured: Boolean) {
        importing = true
        val checkActive = sessionCheck()
        draftImport = work({
            val file = source.get()
            try {
                val attachment = if (captured) addEditorRecording(file) else {
                    EncryptedSpool.open(file).use {
                        if (mime.startsWith("audio/")) vault.addAudioAttachment(it, name, checkActive = checkActive)
                        else vault.addAttachment(it, name, mime)
                    }
                }
                ImportedMedia(attachment, file.takeIf { captured })
            } finally {
                if (!captured) file.delete()
            }
        }, onFailure = {
            draftImport = null
            importing = false
            if (captured) renderEditor()
            updateEditorStatus("Не удалось сохранить вложение. Попробуйте ещё раз.")
        }) { (attachment, recording) ->
            draftImport = null
            val current = captureDraft() ?: return@work
            draft = current.copy(attachments = current.attachments + attachment)
            if (recording != null && polza.connected) pendingDraftTranscriptionId = attachment.id
            if (recording != null) {
                val checkpoint = checkNotNull(captureDraftCheckpoint())
                worker.execute { if (checkpointDraft(checkpoint)) recording.delete() }
            }
            renderEditor()
            importing = false
            if (recording != null && polza.connected) {
                recognize(attachment, current.id, retry = false)
            } else if (recording != null) {
                updateEditorStatus("Аудио в черновике.")
            }
        }
    }

    private fun addEditorRecording(file: File): Attachment = EncryptedRecorder.open(file).use {
        val id = file.name.substringBefore('_')
        if (file.extension == "mp3") vault.addAttachment(it, RECORDING_NAME, RECORDING_MIME, id)
        else vault.addAudioAttachment(it, RECORDING_NAME, id)
    }

    private fun addRetryButton(attachment: Attachment, entry: JournalEntry) {
        if (!attachment.mimeType.startsWith("audio/") || !polza.connected) return
        add(button("Распознать повторно · Polza.ai") {
            if (busy || importing || transcribing || audio.isRecording) {
                message("Дождитесь окончания текущей операции.")
                return@button
            }
            if (screen == Screen.ENTRY) openEditor(entry, fromFeed = false)
            recognize(attachment, entry.id, retry = true)
        }, 8)
    }

    private fun finishDraftTranscription(attachment: Attachment) {
        if (pendingDraftTranscriptionId != attachment.id) return
        pendingDraftTranscriptionId = null
        val checkpoint = captureDraftCheckpoint() ?: return
        worker.execute { checkpointDraft(checkpoint) }
    }

    private fun recognize(attachment: Attachment, entryId: String, retry: Boolean) {
        val expected = generation
        transcribing = true
        updateEditorStatus("Аудио в черновике · распознаём речь через Polza.ai…")
        val completed: (Result<String>) -> Unit = { result ->
            if (generation == expected && screen == Screen.EDITOR && draft?.id == entryId) {
                transcribing = false
                result.onSuccess { recognized ->
                    updateEditorStatus("Расшифровка готова")
                    val previous = draft?.transcript.orEmpty()
                    val appended = if (previous.isBlank()) recognized else "$previous\n\n$recognized"
                    if (retry && previous.isNotBlank()) {
                        preview = AlertDialog.Builder(this).setTitle("Новая расшифровка")
                            .setMessage(recognized)
                            .setNeutralButton("Отмена", null)
                            .setNegativeButton("Добавить") { _, _ -> setDraftTranscript(appended) }
                            .setPositiveButton("Заменить весь текст") { _, _ -> setDraftTranscript(recognized) }
                            .show()
                        preview?.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    } else {
                        setDraftTranscript(appended)
                    }
                }.onFailure {
                    updateEditorStatus("Аудио в черновике. Не удалось распознать речь. Можно повторить распознавание.")
                }
                finishDraftTranscription(attachment)
            }
        }
        try {
            audio.transcribeOnline(polza, attachment, { vault.openAttachment(attachment) }, completed)
        } catch (e: Exception) {
            completed(Result.failure(e))
        }
    }

    private fun setDraftTranscript(value: String) {
        draft = draft?.copy(transcript = value)
        transcriptView?.let { view ->
            view.text = value
            (view.parent as View).visibility = View.VISIBLE
        }
    }

    private fun decodePhoto(attachment: Attachment, maxSize: Int): Bitmap {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        vault.openAttachment(attachment).use { BitmapFactory.decodeStream(it, null, options) }
        val longest = max(options.outWidth, options.outHeight)
        require(longest > 0) { "Не удалось открыть фото." }
        var sample = 1
        while (longest.toLong() > maxSize * 2L * sample) sample *= 2
        options.inJustDecodeBounds = false
        options.inSampleSize = sample
        val bitmap = vault.openAttachment(attachment).use { BitmapFactory.decodeStream(it, null, options) }
            ?: error("Не удалось открыть фото.")
        val orientation = vault.openAttachment(attachment).use { input ->
            runCatching { ExifInterface(input).getAttributeInt(ExifInterface.TAG_ORIENTATION, 0) }
                .getOrDefault(0)
        }
        val transform = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> transform.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> transform.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> transform.setScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                transform.setRotate(90f)
                transform.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> transform.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                transform.setRotate(270f)
                transform.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> transform.setRotate(270f)
        }
        val scale = (maxSize.toFloat() / max(bitmap.width, bitmap.height)).coerceAtMost(1f)
        transform.postScale(scale, scale)
        if (transform.isIdentity) return bitmap
        val corrected = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, transform, true)
        if (corrected !== bitmap) bitmap.recycle()
        return corrected
    }

    private fun addPhotoPreview(attachment: Attachment) {
        val placeholder = button(attachment.name) { showAttachment(attachment) }
        val host = FrameLayout(this)
        host.addView(placeholder, FrameLayout.LayoutParams(-1, -2))
        add(host, 12)
        worker.execute {
            val bitmap = runCatching { decodePhoto(attachment, 720) }.getOrNull()
            if (bitmap != null) handler.post {
                if (!host.isAttachedToWindow || isDestroyed) return@post
                host.removeAllViews()
                val image = ImageView(this).apply {
                    setImageBitmap(bitmap)
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    background = rounded(secondarySurfaceColor, 14)
                    clipToOutline = true
                    contentDescription = "Открыть фото: ${attachment.name}"
                    isFocusable = true
                    setOnClickListener { if (!busy) showAttachment(attachment) }
                }
                host.addView(image, FrameLayout.LayoutParams(-1, dp(138)))
            }
        }
    }

    private fun showAttachment(attachment: Attachment) {
        stopPlayback()
        work({ decodePhoto(attachment, 1600) }) { bitmap ->
            val dialog = Dialog(this).apply { requestWindowFeature(Window.FEATURE_NO_TITLE) }
            val backdrop = FrameLayout(this).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                setOnClickListener { dialog.dismiss() }
            }
            val photo = FrameLayout(this).apply {
                background = rounded(Color.BLACK, 16)
                clipToOutline = true
                isClickable = true
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val image = ImageView(this).apply {
                adjustViewBounds = true
                maxHeight = (page.height - dp(48)).coerceAtLeast(dp(96))
                scaleType = ImageView.ScaleType.FIT_CENTER
                contentDescription = "Фотография"
                setImageBitmap(bitmap)
            }
            photo.addView(image, FrameLayout.LayoutParams(-1, -2))
            val close = iconButton(R.drawable.ic_journal_close, "Закрыть фото", click = dialog::dismiss).apply {
                imageTintList = ColorStateList.valueOf(Color.WHITE)
                background = RippleDrawable(
                    ColorStateList.valueOf(0x33FFFFFF),
                    rounded(0xB3000000.toInt(), 24),
                    rounded(Color.WHITE, 24)
                )
            }
            photo.minimumHeight = dp(64)
            photo.addView(close, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.END).apply {
                topMargin = dp(8)
                marginEnd = dp(8)
            })
            val photoWidth = (page.width - dp(32)).coerceIn(dp(120), dp(720))
            backdrop.addView(photo, FrameLayout.LayoutParams(photoWidth, -2, Gravity.CENTER))
            dialog.setContentView(backdrop)
            dialog.setCanceledOnTouchOutside(true)
            dialog.window?.apply {
                addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            }
            preview = dialog
            dialog.setOnDismissListener { if (preview === dialog) preview = null }
            dialog.show()
            dialog.window?.setLayout(-1, -1)
        }
    }

    private fun addAudio(attachment: Attachment) {
        add(audioCard(attachment), 8)
    }

    private fun audioCard(attachment: Attachment): View {
        val status = text("", 13, mutedColor).apply { visibility = View.GONE }
        lateinit var control: ImageButton
        control = iconButton(R.drawable.ic_journal_play, "Воспроизвести ${attachment.name}") {
            if (!audio.isRecording && !importing) togglePlayback(attachment, control, status)
        }
        stylePlaybackButton(control, false)
        val waveform = WaveformView(this, primaryColor).apply {
            visibility = View.GONE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val duration = text("", 13, mutedColor).apply { visibility = View.GONE }
        val description = column().apply {
            addView(text(attachment.name.substringBeforeLast('.'), 15, textColor))
            addView(waveform, LinearLayout.LayoutParams(-1, dp(26)))
            addView(duration)
            addView(status)
        }
        val parent = content
        val checkSession = sessionCheck()
        waveformJobs += waveformWorker.submit {
            val result = runCatching {
                val checkActive = {
                    check(!Thread.currentThread().isInterrupted)
                    checkSession()
                }
                checkActive()
                vault.attachmentSource(attachment).use { AudioWaveform.read(it, checkActive) }
            }.getOrNull()
            if (result != null && result.peaks.isNotEmpty()) handler.post {
                if (content !== parent || isDestroyed) return@post
                waveform.show(result)
                waveform.visibility = View.VISIBLE
                duration.text = String.format(locale, "%d:%02d", result.seconds / 60, result.seconds % 60)
                duration.visibility = View.VISIBLE
            }
        }
        return row().apply {
            background = rounded(secondarySurfaceColor, 14)
            setPadding(dp(6), dp(6), dp(10), dp(6))
            addTool(this, control)
            addView(description, LinearLayout.LayoutParams(0, -2, 1f))
        }
    }

    private fun stylePlaybackButton(control: ImageButton, playing: Boolean, label: String? = null) {
        control.setImageResource(if (playing) R.drawable.ic_journal_pause else R.drawable.ic_journal_play)
        control.imageTintList = ColorStateList.valueOf(onPrimaryColor)
        control.background = RippleDrawable(rippleColor, rounded(primaryColor, 28), null)
        if (label != null) control.contentDescription = if (playing) "Пауза: $label" else "Воспроизвести $label"
    }

    private fun togglePlayback(attachment: Attachment, control: ImageButton, status: TextView) {
        val current = playback
        if (playbackButton === control && current != null) {
            if (!playbackReady) return
            val play = !current.isPlaying
            if (play) current.start() else current.pause()
            stylePlaybackButton(control, play, attachment.name)
            playbackFeedback(status, if (play) "Воспроизведение" else "Пауза")
            return
        }

        stopPlayback()
        playbackButton = control
        playbackStatus = status
        playbackFeedback(status, "Открываем аудио…")
        work({ vault.attachmentSource(attachment) }, onFailure = {
            stopPlayback()
            playbackFeedback(status, "Не удалось открыть аудио")
        }, onStale = { it.close() }) { source ->
            playbackSource = source
            runCatching {
                val player = MediaPlayer()
                playback = player
                player.setDataSource(source)
                player.setOnPreparedListener {
                    if (playback !== it) return@setOnPreparedListener
                    playbackReady = true
                    it.start()
                    stylePlaybackButton(control, true, attachment.name)
                    playbackFeedback(status, "Воспроизведение")
                }
                player.setOnCompletionListener {
                    if (playback === it) {
                        stylePlaybackButton(control, false, attachment.name)
                        playbackFeedback(status, "")
                    }
                }
                player.setOnErrorListener { failed, _, _ ->
                    if (playback === failed) {
                        stopPlayback()
                        playbackFeedback(status, "Не удалось воспроизвести аудио")
                    }
                    true
                }
                player.prepareAsync()
            }.onFailure {
                stopPlayback()
                playbackFeedback(status, "Не удалось открыть аудио")
            }
        }
    }

    private fun stopPlayback() {
        val dialog = preview
        preview = null
        dialog?.dismiss()
        playback?.release()
        playback = null
        playbackSource?.close()
        playbackSource = null
        playbackReady = false
        playbackButton?.let {
            val name = it.contentDescription.toString().removePrefix("Пауза: ").removePrefix("Воспроизвести ")
            stylePlaybackButton(it, false, name)
        }
        playbackButton = null
        playbackStatus?.let { playbackFeedback(it, "") }
        playbackStatus = null
    }

    private fun playbackFeedback(status: TextView, value: String) {
        status.text = value
        status.visibility = if (value.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun showSettings() {
        layout(Screen.SETTINGS)
        addBar("Дневник", ::showFeed)
        add(display("Настройки", 32), 20)
        add(heading("Данные и доступ", 19), 8)
        add(settingsRow("Резервное копирование", driveBackup.folderName ?: "Google Drive не подключён", ::showBackup), 8)
        add(settingsRow("Заблокировать дневник", action = ::lock), 16)
        add(heading("Голосовые заметки", 19), 8)
        add(settingsRow("Распознавание речи", if (polza.connected) "Polza.ai · облако" else "Polza.ai не подключён", ::showSpeech), 16)
        add(settingsRow("Перевести старое аудио в MP3", action = ::confirmAudioMigration), 16)
        add(heading("Приложение", 19), 8)
        add(settingsRow("Проверить обновления", "Версия ${BuildConfig.VERSION_NAME}") {
            updater.checkForUpdates(manual = true)
        })
    }

    private fun confirmAudioMigration() {
        if (busy) return
        preview = AlertDialog.Builder(this).setTitle("Перевести старое аудио в MP3?")
            .setMessage("Поддерживаемые старые аудиофайлы будут заменены на MP3. Кодирование с потерями может изменить качество звука.")
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Перевести") { _, _ ->
                if (busy || inboxUpload != null || inboxTranscript != null) {
                    message("Дождитесь окончания обработки входящих записей.")
                    return@setPositiveButton
                }
                val checkActive = sessionCheck()
                message("Переводим аудио в MP3. Оставьте дневник открытым.")
                work({ vault.migrateAudio(checkActive) }) { result ->
                    message("В MP3 переведено ${result.converted} · ошибок ${result.failed}")
                }
            }.show()
    }

    private fun showBackup() {
        layout(Screen.BACKUP)
        addBar("Настройки", ::showSettings)
        add(display("Резервное копирование", 32), 16)
        val folder = driveBackup.folderName
        if (folder != null) {
            add(info("Папка в Google Drive", folder), 12)
            val stamp = driveBackup.lastUpload
            if (stamp != 0L) {
                val date = Instant.ofEpochMilli(stamp).atZone(ZoneId.systemDefault())
                add(info("Последняя выгрузка", "${date.format(fullDateFormat)}, ${date.format(timeFormat)}"), 12)
            }
        }
        driveBackup.status?.let { add(info("Состояние", it, error = true), 12) }
        add(text("Дневник сохраняется в фоне по месяцам. Для открытия ZIP нужен мастер-пароль.", 16, mutedColor), 16)
        if (folder == null) {
            add(text("Для выгрузки при закрытом дневнике мастер-пароль хранится на этом телефоне в зашифрованном виде.",
                14, mutedColor), 12)
        }
        add(button(if (folder == null) "Подключить Google Drive" else "Выбрать другую папку", true, ::pickDriveFolder))
        if (folder != null) {
            add(button("Отключить Google Drive") {
                work({ driveBackup.disconnect() }) { showBackup() }
            }, 8)
        }
    }

    private fun pickDriveFolder() {
        if (busy) return
        val expected = generation
        busy = true
        Identity.getAuthorizationClient(this).authorize(DriveBackup.authorization())
            .addOnCompleteListener(this) { task ->
                if (expected != generation || screen != Screen.BACKUP) return@addOnCompleteListener
                busy = false
                val result = task.takeIf { it.isSuccessful }?.result
                if (result == null) {
                    message("Не удалось подключить Google Drive.")
                } else if (result.hasResolution()) {
                    try {
                        picker = DRIVE_FOLDER
                        startIntentSenderForResult(checkNotNull(result.pendingIntent).intentSender,
                            DRIVE_FOLDER, null, 0, 0, 0)
                    } catch (_: Exception) {
                        picker = null
                        message("Не удалось открыть выбор папки Google Drive.")
                    }
                } else {
                    selectDriveFolder(result)
                }
            }
    }

    @Suppress("DEPRECATION")
    private fun selectDriveFolder(result: AuthorizationResult) {
        val picked = result.tokenResponseParams?.getString("picked_file_ids")
        val account = result.toGoogleSignInAccount()?.account?.name
        val token = result.accessToken
        if (picked.isNullOrBlank() || token.isNullOrBlank()) {
            message("Не удалось получить доступ к выбранной папке.")
            return
        }
        work({ DriveBackupApi(token).folder(picked, account) }) { folder ->
            askForMaster("Мастер-пароль для ZIP-копий") { password ->
                work({
                    try {
                        vault.checkMasterPassword(password)
                        driveBackup.connect(folder, password, vault.backupZone())
                    } finally { wipe(password) }
                }) { showBackup() }
            }
        }
    }

    private fun showSpeech() {
        layout(Screen.SPEECH)
        addBar("Настройки", ::showSettings)
        add(display("Распознавание речи", 32), 16)
        if (polza.connected) {
            add(info("Polza.ai подключён", "Новые записи с микрофона, часов и виджета автоматически отправляются в Polza.ai для расшифровки."), 16)
            add(settingsRow("Заменить ключ по QR") { askPolzaConsent() }, 8)
            add(settingsRow("Отключить и удалить ключ") {
                cancelInboxTranscription()
                work({ polza.disconnect() }) { showSpeech() }
            })
        } else {
            add(info("Polza.ai не подключён", "Аудио сохраняется в дневнике без автоматической расшифровки."), 16)
            addFooter(button("Настроить Polza.ai", true) { askPolzaConsent() })
        }
    }

    private fun askPolzaConsent() {
        preview = AlertDialog.Builder(this).setTitle("Подключить Polza.ai?")
            .setMessage("Новые записи с микрофона, часов и виджета будут автоматически отправляться в Polza.ai для расшифровки. Оплата — с вашего аккаунта.")
            .setNegativeButton("Не подключать", null)
            .setPositiveButton("Согласен, открыть сканер") { _, _ ->
                picker = POLZA_QR
                val options = com.journeyapps.barcodescanner.ScanOptions()
                    .setDesiredBarcodeFormats("QR_CODE").setBeepEnabled(false)
                    .setCaptureActivity(KeyScanner::class.java)
                    .setPrompt("Наведите камеру на QR-код с компьютера")
                try {
                    startActivityForResult(options.createScanIntent(this), POLZA_QR)
                } catch (_: Exception) {
                    picker = null
                    message("Не удалось открыть сканер QR-кодов.")
                }
            }.show()
    }

    private fun showRestore(files: List<File> = emptyList(), failed: Boolean = false) {
        if (vault.isInitialized) {
            showGate()
            return
        }
        if (restoreSelection != files) restoreSelection.forEach { it.delete() }
        restoreSelection = files
        layout(Screen.RESTORE)
        addBar("Первый запуск", ::closeRestore)
        add(display("Восстановить дневник", 32), 12)
        add(text("Выберите ZIP-архивы нужных месяцев или один файл .lifelog. Дневник откроется после проверки копии.", 16, mutedColor), 16)
        if (files.isEmpty()) {
            addFooter(button("Выбрать копии", true) { launchPicker(RESTORE, "application/zip") })
            return
        }
        add(info("Выбрано файлов", files.size.toString()), 16)
        val field = field("", secret = true)
        addPasswordField(content, "Мастер-пароль", field)
        if (failed) add(info("Копия не открылась", "Проверьте мастер-пароль и выберите по одному ZIP-архиву каждого месяца или один файл .lifelog.", error = true), 12)
        val actions = column()
        actions.addView(button("Проверить и восстановить", true) {
            if (field.length() == 0) {
                field.error = "Введите мастер-пароль."
                return@button
            }
            val password = takeSecret(field)
            val checkActive = sessionCheck()
            authenticateDevice(binding = true, secret = password, successMessage = "Дневник восстановлен.",
                onFailure = { showRestore(files, failed = true) }) { cipher ->
                vault.restoreBackups(files, password, cipher, checkActive)
                files.forEach { it.delete() }
            }
        })
        actions.addView(button("Выбрать другие файлы") { launchPicker(RESTORE, "application/zip") },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        addFooter(actions)
    }

    private fun closeRestore() {
        restoreSelection.forEach { it.delete() }
        restoreSelection = emptyList()
        showGate()
    }

    private fun launchPicker(code: Int, mime: String) {
        if (busy || importing || transcribing || audio.isRecording) return
        val request = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = if (code == RESTORE) "*/*" else mime
            if (code == RESTORE) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        try {
            picker = code
            startActivityForResult(request, code)
        } catch (_: Exception) {
            picker = null
            message("Системный выбор файлов недоступен.")
        }
    }

    @Deprecated("Storage Access Framework result")
    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        super.onActivityResult(code, result, data)
        if (picker != code) return
        picker = null
        if (result != RESULT_OK) return
        if (code == POLZA_QR && screen == Screen.SPEECH) {
            val payload = data?.getStringExtra("SCAN_RESULT") ?: return
            work({ polza.connect(payload) }) {
                inboxTranscriptionPending = true
                showSpeech()
            }
            return
        }
        if (code == DRIVE_FOLDER && screen == Screen.BACKUP) {
            val authorization = runCatching { Identity.getAuthorizationClient(this)
                .getAuthorizationResultFromIntent(data) }.getOrNull()
            if (authorization == null) message("Не удалось получить доступ к папке.")
            else selectDriveFolder(authorization)
            return
        }
        if (code == RESTORE && screen == Screen.RESTORE && !vault.isInitialized) {
            val clips = data?.clipData
            val uris = if (clips != null) List(clips.itemCount) { clips.getItemAt(it).uri }.distinct()
                else listOfNotNull(data?.data)
            if (uris.isNotEmpty()) stageRestoreArchives(uris)
            return
        }
        val uri = data?.data ?: return
        when (code) {
            IMAGE, AUDIO -> if (screen == Screen.EDITOR) {
                val group = if (code == IMAGE) "image/" else "audio/"
                val fallback = if (code == IMAGE) "Изображение" else "Аудио"
                readDocument(uri, Vault.MAX_ATTACHMENT_BYTES, fallback, group) {
                    importMedia(it.name, checkNotNull(it.mimeType),
                        CompletableFuture.completedFuture(it.file), captured = false)
                }
            }
        }
    }

    private fun readDocument(uri: Uri, maxBytes: Long, fallback: String, mimeGroup: String?,
                             completed: (StagedDocument) -> Unit) {
        documentWork({ transfer ->
            val file = File.createTempFile("lifelogger-document-", ".sealed", cacheDir)
            try {
                val name = transfer.name(uri) ?: fallback
                val mime = mimeGroup?.let { group ->
                    transfer.mimeType(uri)?.takeIf { it.startsWith(group) } ?: "$group*"
                }
                transfer.receive(uri, file, maxBytes)
                StagedDocument(file, name, mime)
            } catch (error: Throwable) {
                file.delete()
                throw error
            }
        }, onStale = { it.file.delete() }, onFailure = {
            message("Не удалось прочитать выбранный документ.")
        }, completed = completed)
    }

    private fun stageRestoreArchives(uris: List<Uri>) {
        documentWork({ transfer ->
            val files = mutableListOf<File>()
            try {
                for (uri in uris) {
                    val file = File.createTempFile("journal-restore-", ".zip", cacheDir)
                    files += file
                    transfer.receiveArchive(uri, file, MAX_BACKUP_DOCUMENT)
                }
                files.toList()
            } catch (error: Throwable) {
                files.forEach { it.delete() }
                throw error
            }
        }, onStale = { files -> files.forEach { it.delete() } }, onFailure = {
            message("Не удалось прочитать выбранные файлы.")
        }) { showRestore(it) }
    }

    private fun sessionCheck(): () -> Unit {
        val expected = generation
        return { check(expected == generation) { "Операция отменена при блокировке дневника." } }
    }

    private fun cancelDocumentTransfer() {
        val transfer = documentTransfer ?: return
        documentTransfer = null
        transfer.cancel(::stopProvider)
    }

    private fun <T> documentWork(
        block: (DocumentTransfer) -> T,
        onStale: (T) -> Unit = {},
        onRejected: () -> Unit = {},
        onFailure: () -> Unit,
        completed: (T) -> Unit
    ) {
        check(!busy)
        val transfer = DocumentTransfer(contentResolver)
        documentTransfer = transfer
        busy = true
        val deadline = object : Runnable {
            override fun run() {
                if (documentTransfer !== transfer) return
                if (transfer.expired()) {
                    cancelDocumentTransfer()
                    busy = false
                    onFailure()
                } else handler.postDelayed(this, 5_000)
            }
        }
        try {
            documents.execute {
                val result = runCatching { block(transfer) }
                handler.post {
                    handler.removeCallbacks(deadline)
                    if (documentTransfer !== transfer || isDestroyed) {
                        result.onSuccess(onStale)
                        return@post
                    }
                    documentTransfer = null
                    busy = false
                    result.fold(completed) { onFailure() }
                    drainAudioInbox()
                }
            }
            handler.postDelayed(deadline, 5_000)
        } catch (_: RejectedExecutionException) {
            documentTransfer = null
            busy = false
            onRejected()
            onFailure()
        }
    }

    private fun stopProvider(action: () -> Unit) {
        try {
            providerCleanup.execute(action)
        } catch (_: RejectedExecutionException) {
            // An unresponsive provider cannot block vault operations or the UI.
        }
    }

    private fun askForMaster(title: String, onAbandoned: () -> Unit = {}, action: (CharArray) -> Unit) {
        val fields = column().apply {
            setPadding(dp(24), dp(20), dp(24), 0)
            addView(heading(title, 20), LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(14) })
        }
        val password = field("", secret = true)
        var submitted = false
        addPasswordField(fields, "Мастер-пароль", password)
        secretDialog = AlertDialog.Builder(this).setView(fields)
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Продолжить") { _, _ ->
                submitted = true
                action(takeSecret(password))
            }
            .show().also {
                it.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                it.setOnDismissListener {
                    password.text.clear()
                    secretDialog = null
                    if (!submitted) onAbandoned()
                    drainAudioInbox()
                }
            }
    }

    private fun lock() {
        clearDevicePrompt()
        cancelDocumentTransfer()
        restoreSelection.forEach { it.delete() }
        restoreSelection = emptyList()
        if (locking) return
        if (screen == Screen.LOCK && !busy) {
            secretDialog?.dismiss()
            picker = null
            page.clearFocus()
            showGate()
            return
        }
        val checkpoint = captureDraftCheckpoint()
        val pendingImport = draftImport
        val pendingCompletion = draftCompletion
        val recording = if (checkpoint != null && audio.isRecording) audio.finishRecording() else null
        generation++
        cancelInboxTranscription()
        picker = null
        busy = false
        importing = false
        secretDialog?.dismiss()
        stopPlayback()
        audio.close()
        audio = JournalAudio(applicationContext)
        transcribing = false
        draft = null
        pendingDraftTranscriptionId = null
        editorOriginal = null
        draftImport = null
        draftCompletion = null
        locking = true
        worker.execute {
            try {
                if (checkpoint != null && pendingCompletion?.get()?.isSuccess != true) {
                    val imported = pendingImport?.get()
                    val media = imported?.getOrNull()
                    val finishedRecording = recording?.let { pending ->
                        runCatching {
                            val file = pending.get()
                            ImportedMedia(addEditorRecording(file), file)
                        }
                    }
                    if (imported?.isFailure == true || finishedRecording?.isFailure == true) {
                        handler.post { draftSaveError = "Не удалось сохранить вложение в черновике." }
                    }
                    val entry = checkpoint.entry
                    val finished = finishedRecording?.getOrNull()
                    val attachments = entry.attachments + listOfNotNull(media?.attachment, finished?.attachment)
                    val interruptedAudio = finished?.attachment ?: media?.attachment?.takeIf { media.recording != null }
                    if (checkpointDraft(checkpoint.copy(
                            entry = entry.copy(attachments = attachments),
                            pendingTranscriptionId = interruptedAudio?.id ?: checkpoint.pendingTranscriptionId
                        ))) {
                        media?.recording?.delete()
                        finished?.recording?.delete()
                    }
                }
            } finally {
                vault.lock()
                handler.post { locking = false }
            }
        }
        showGate()
    }

    private fun checkpointDraft(checkpoint: JournalDraft): Boolean =
        runCatching { vault.saveDraft(checkpoint) }.onFailure {
            handler.post { draftSaveError = "Не удалось сохранить изменения черновика." }
        }.isSuccess

    private fun <T> work(
        block: () -> T,
        onFailure: () -> Unit = {},
        onStale: (T) -> Unit = {},
        showErrorToast: Boolean = true,
        completed: (T) -> Unit
    ): Future<Result<T>>? {
        if (busy) return null
        busy = true
        val expected = generation
        return worker.submit<Result<T>> {
            val result = runCatching(block)
            runOnUiThread {
                if (expected != generation || isDestroyed) {
                    result.onSuccess(onStale)
                    return@runOnUiThread
                }
                busy = false
                result.fold(completed) {
                    onFailure()
                    if (showErrorToast) message(it.message?.take(180) ?: "Не удалось выполнить операцию.")
                }
                drainAudioInbox()
            }
            result
        }
    }

    private fun attachmentIcons(entry: JournalEntry): View = row().apply {
        val photos = entry.attachments.count { it.mimeType.startsWith("image/") }
        val sounds = entry.attachments.size - photos
        listOf(
            Triple(photos, R.drawable.ic_journal_photo, "Фото"),
            Triple(sounds, R.drawable.ic_journal_mic, "Аудио")
        ).filter { it.first > 0 }.forEach { (count, resource, label) ->
            addView(ImageView(this@MainActivity).apply {
                setImageResource(resource)
                imageTintList = ColorStateList.valueOf(mutedColor)
                contentDescription = "$label: $count"
            }, LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(8) })
        }
    }

    private fun time(entry: JournalEntry) =
        Instant.ofEpochMilli(entry.timestamp).atZone(ZoneId.systemDefault()).format(timeFormat)

    private fun addBar(title: String, back: (() -> Unit)? = null, action: View? = null, showBrand: Boolean = false) {
        val bar = row().apply {
            setPadding(dp(12), 0, dp(12), 0)
            minimumHeight = dp(56)
        }
        if (back != null) bar.addView(iconButton(R.drawable.ic_journal_back, "Назад", click = back), LinearLayout.LayoutParams(dp(48), dp(48)))
        if (showBrand) bar.addView(brandIcon(), LinearLayout.LayoutParams(dp(32), dp(32)))
        bar.addView(heading(title, 15).apply { setPadding(dp(8), 0, 0, 0) }, LinearLayout.LayoutParams(0, -2, 1f))
        if (action != null) bar.addView(action, LinearLayout.LayoutParams(dp(48), dp(48)))
        page.addView(bar, 0, LinearLayout.LayoutParams(-1, -2))
    }

    private fun brandIcon() = ImageView(this).apply {
        setImageResource(R.mipmap.lifelogger_icon)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun addFooter(actions: View) {
        page.addView(divider(), LinearLayout.LayoutParams(-1, dp(1)))
        page.addView(column().apply {
            setPadding(dp(20), dp(10), dp(20), dp(8))
            addView(actions, LinearLayout.LayoutParams(-1, -2))
        }, LinearLayout.LayoutParams(-1, -2))
    }

    private fun divider() = View(this).apply {
        minimumHeight = dp(1)
        setBackgroundColor(dividerColor)
    }

    private fun display(value: String, size: Int) = heading(value, size).apply {
        typeface = Typeface.create("serif", Typeface.NORMAL)
    }

    private fun iconButton(icon: Int, name: String, outlined: Boolean = false, click: () -> Unit) =
        ImageButton(this).apply {
            setImageResource(icon)
            imageTintList = ColorStateList.valueOf(textColor)
            contentDescription = name
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            scaleType = ImageView.ScaleType.CENTER
            val radius = if (outlined) 12 else 24
            val base = if (outlined) rounded(backgroundColor, radius, outlineColor) else null
            background = RippleDrawable(rippleColor, base, rounded(Color.WHITE, radius))
            setOnClickListener { if (!busy && !locking && devicePrompt == null) click() }
        }

    private fun addTool(row: LinearLayout, view: View) {
        row.addView(view, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(8) })
    }

    private fun info(title: String, body: String, error: Boolean = false) = column().apply {
        background = rounded(if (error) dangerSurface else secondarySurfaceColor, 14)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        if (error) accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        addView(heading(title, 16).apply { if (error) setTextColor(dangerColor) })
        addView(text(body, 15, if (error) dangerColor else mutedColor))
    }

    private fun settingsRow(title: String, description: String? = null, action: () -> Unit) =
        button(if (description == null) title else "$title\n$description", click = action).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }

    private fun addLabeledField(title: String, input: EditText, after: Int, showLabel: Boolean = true) {
        input.id = View.generateViewId()
        if (showLabel) add(heading(title, 15).apply { labelFor = input.id }, 6)
        else input.contentDescription = title
        add(input, after)
    }

    private fun addPasswordField(parent: LinearLayout, title: String, input: EditText) {
        input.id = View.generateViewId()
        parent.addView(heading(title, 15).apply { labelFor = input.id },
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
        val controls = row()
        controls.addView(input, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
        lateinit var toggle: ImageButton
        toggle = iconButton(R.drawable.ic_journal_eye, "Показать пароль") {
            val show = input.transformationMethod != null
            val selection = input.selectionEnd
            input.transformationMethod = if (show) null else PasswordTransformationMethod.getInstance()
            if (selection >= 0) input.setSelection(selection)
            toggle.contentDescription = if (show) "Скрыть пароль" else "Показать пароль"
        }
        controls.addView(toggle, LinearLayout.LayoutParams(dp(48), dp(48)))
        parent.addView(controls, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
    }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun row() = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }

    private fun add(
        view: View,
        after: Int = 0,
        width: Int = LinearLayout.LayoutParams.MATCH_PARENT,
        height: Int = LinearLayout.LayoutParams.WRAP_CONTENT
    ) {
        content.addView(view, LinearLayout.LayoutParams(width, height).apply { bottomMargin = dp(after) })
    }

    private fun text(value: String, size: Int, color: Int) = TextView(this).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(color)
        setLineSpacing(dp(2).toFloat(), 1f)
    }

    private fun heading(value: String, size: Int) = text(value, size, textColor).apply {
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
        isAccessibilityHeading = true
    }

    private fun label(value: String) = text(value, 13, accentColor).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    private fun button(label: String, primary: Boolean = false, click: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 15f
        minHeight = dp(48)
        minimumHeight = dp(48)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(if (primary) onPrimaryColor else textColor)
        background = RippleDrawable(
            rippleColor,
            rounded(if (primary) primaryColor else secondarySurfaceColor, 14),
            null
        )
        stateListAnimator = null
        setPadding(dp(12), dp(8), dp(12), dp(8))
        setOnClickListener { if (!busy && !locking && devicePrompt == null) click() }
    }

    private fun field(hintText: String, pin: Boolean = false, secret: Boolean = false, multiline: Boolean = false) =
        EditText(this).apply {
            hint = hintText
            setTextColor(textColor)
            setHintTextColor(mutedColor)
            textSize = 16f
            background = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), rounded(surfaceColor, 16, accentColor))
                addState(intArrayOf(), rounded(surfaceColor, 16, outlineColor))
            }
            setPadding(dp(14), dp(12), dp(14), dp(12))
            minHeight = dp(48)
            inputType = when {
                pin -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
                secret -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                multiline -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                    InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                else -> InputType.TYPE_CLASS_TEXT
            }
            isSaveEnabled = false
            if (pin || secret) {
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
                imeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            }
            if (multiline) {
                minLines = 5
                gravity = Gravity.TOP or Gravity.START
                imeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            }
        }

    private fun rounded(color: Int, radius: Int, stroke: Int? = null) = GradientDrawable().apply {
        setColor(color)
        if (stroke != null) setStroke(dp(1), stroke)
        cornerRadius = dp(radius).toFloat()
    }

    private fun takeSecret(field: EditText): CharArray {
        val value = field.text
        return CharArray(value.length) { value[it] }.also { value.clear() }
    }

    private fun wipe(vararg values: CharArray?) = values.forEach { it?.fill('\u0000') }

    private fun message(value: String) {
        Toast.makeText(this, value, Toast.LENGTH_LONG).show()
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

    private enum class Screen { LOCK, FEED, ENTRY, EDITOR, RECORD, SETTINGS, BACKUP, SPEECH, RESTORE }

    private data class StagedDocument(val file: File, val name: String, val mimeType: String?)
    private data class ImportedMedia(val attachment: Attachment, val recording: File?)
    private data class InboxTranscript(
        val job: AudioInbox.Transcription,
        val attachment: Attachment?,
        val result: Result<String?>
    )

    private companion object {
        // A recreated activity must wait for the previous one to checkpoint and lock.
        val worker = Executors.newSingleThreadExecutor()
        var startupCleanupScheduled = false
        val documents = ThreadPoolExecutor(0, 2, 30, TimeUnit.SECONDS, SynchronousQueue())
        val providerCleanup = ThreadPoolExecutor(0, 4, 30, TimeUnit.SECONDS, SynchronousQueue())
        const val MAX_BACKUP_DOCUMENT = 2L * 1024 * 1024 * 1024 * 1024
        const val RECORDING_NAME = "Голосовая запись.mp3"
        const val RECORDING_MIME = Mp3Encoder.MIME
        const val POLZA_QR = 15
        const val DRIVE_FOLDER = 16
        const val RESTORE = 11
        const val IMAGE = 12
        const val AUDIO = 13
        const val MICROPHONE = 14
    }
}
