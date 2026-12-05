package com.lifelogger.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG
import android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import android.hardware.biometrics.BiometricPrompt
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.lifelogger.update.ReleaseUpdater
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.Future
import javax.crypto.Cipher
import kotlin.math.max
import kotlin.math.roundToInt

class MainActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private val lockWhilePicking = Runnable { if (!foreground && picker != null) lock() }
    private lateinit var vault: Vault
    private lateinit var audio: JournalAudio
    private lateinit var updater: ReleaseUpdater
    private lateinit var page: LinearLayout
    private lateinit var content: LinearLayout
    private val preferences by lazy { getSharedPreferences("journal-ui", MODE_PRIVATE) }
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
    private var needsPinMigration = false
    private var locking = false
    private var bodyInput: EditText? = null
    private var transcriptInput: EditText? = null
    private var recorderButton: Button? = null
    private var statusText: TextView? = null
    private var importing = false
    private var busy = false
    private var picker: Int? = null
    private var generation = 0
    private var foreground = false
    private var playback: MediaPlayer? = null
    private var playbackFile: File? = null
    private var preview: AlertDialog? = null
    private var secretDialog: AlertDialog? = null
    private var devicePrompt: CancellationSignal? = null
    private var promptSecret: CharArray? = null
    private var resumeDeviceAuth: (() -> Unit)? = null
    private var lastRecording: File? = null
    private var pendingRetry: Attachment? = null
    private var transcribing = false
    private var watchInboxPending = false
    private val watchInboxListener: () -> Unit = {
        watchInboxPending = true
        drainWatchInbox()
    }

    private val backgroundColor by lazy { getColor(R.color.journal_background) }
    private val surfaceColor by lazy { getColor(R.color.journal_surface) }
    private val secondarySurfaceColor by lazy { getColor(R.color.journal_secondary_surface) }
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
        worker.execute {
            File(cacheDir, "vault-playback").deleteRecursively()
            cacheDir.listFiles { file -> file.name.startsWith("journal-recording-") }
                ?.forEach { it.delete() }
        }
        vault = Vault(applicationContext)
        needsPinMigration = vault.needsPinMigration()
        audio = JournalAudio(applicationContext)
        updater = ReleaseUpdater(this, BuildConfig.GITHUB_REPOSITORY)
        WatchInbox.addListener(watchInboxListener)
        showGate()
    }

    override fun onResume() {
        super.onResume()
        foreground = true
        handler.removeCallbacks(lockWhilePicking)
        resumeDeviceAuth?.invoke()
        updater.resumePendingInstall()
        drainWatchInbox()
    }

    override fun onStop() {
        super.onStop()
        foreground = false
        // Android may place the credential screen above this locked activity.
        if (devicePrompt != null) return
        if (picker == null) {
            lock()
        } else {
            captureDraft()?.let { entry ->
                val checkpoint = JournalDraft(entry, returnToFeed)
                worker.execute { checkpointDraft(checkpoint) }
            }
            handler.postDelayed(lockWhilePicking, 120_000L)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        clearDevicePrompt()
        WatchInbox.removeListener(watchInboxListener)
        handler.removeCallbacks(lockWhilePicking)
        stopPlayback()
        audio.close()
        lastRecording?.delete()
        worker.execute { vault.lock() }
    }

    @Deprecated("Back navigation for platform Views")
    override fun onBackPressed() {
        if (busy) return
        when (screen) {
            Screen.EDITOR -> confirmDiscard()
            Screen.SETTINGS, Screen.ENTRY -> showFeed()
            Screen.FEED -> lock()
            Screen.LOCK -> super.onBackPressed()
        }
    }

    private fun layout(newScreen: Screen) {
        screen = newScreen
        bodyInput = null
        transcriptInput = null
        recorderButton = null
        statusText = null
        page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(backgroundColor)
            setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                val keyboard = insets.getInsets(WindowInsets.Type.ime())
                view.setPadding(bars.left, bars.top, bars.right, max(bars.bottom, keyboard.bottom))
                insets
            }
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
        }
        content = column().apply { setPadding(dp(24), dp(28), dp(24), dp(28)) }
        scroll.addView(content, FrameLayout.LayoutParams(-1, -2))
        page.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(page)
        page.requestApplyInsets()
    }

    private fun showGate() {
        layout(Screen.LOCK)
        add(heading("Личный дневник", 38), 10)
        if (vault.isInitialized) {
            if (needsPinMigration) {
                add(text("Для перехода на вход через Android один раз введите прежний PIN дневника или мастер-пароль.", 16, mutedColor), 26)
                val pin = field("Прежний PIN дневника", pin = true)
                add(pin, 12)
                add(button("Перейти на системный вход", true) {
                    rebindDevice(takeSecret(pin), legacyPin = true)
                }, 12)
            } else {
                add(text("Откройте дневник отпечатком пальца или кодом блокировки телефона.", 16, mutedColor), 26)
                add(button("Открыть дневник", true) {
                    authenticateDevice { cipher -> vault.unlockWithDevice(cipher) }
                }, 12)
            }
            add(button("Восстановить вход мастер-паролем") {
                askForMaster("Восстановление входа") { password -> rebindDevice(password) }
            })
            return
        }

        add(text("Создайте мастер-пароль для восстановления дневника. Для обычного входа используйте блокировку Android.", 16, mutedColor), 26)
        val master = field("Мастер-пароль · от 12 символов", secret = true)
        val confirmation = field("Повторите мастер-пароль", secret = true)
        add(master, 12)
        add(confirmation, 18)
        val validationError = text("", 14, textColor).apply {
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        add(validationError, 12)
        add(button("Создать дневник", true) {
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
        }, 12)
        add(button("Восстановить из копии") { launchPicker(RESTORE, "application/octet-stream") })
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
                                }) {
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
        watchInboxPending = true
        work({
            val saved = vault.readDraft()
            val original = if (saved != null && !saved.fromFeed) {
                runCatching { vault.readEntry(saved.entry.id) }.getOrNull()
            } else null
            saved to original
        }, onFailure = { showFeed() }) { (saved, original) ->
            if (saved == null) showFeed() else openEditor(saved.entry, saved.fromFeed, original)
            draftSaveError?.let(::message)
            draftSaveError = null
            if (!BuildConfig.DEBUG && foreground) updater.checkForUpdates()
        }
    }

    private fun drainWatchInbox() {
        if (!watchInboxPending || busy || !foreground || screen == Screen.LOCK || isDestroyed ||
            picker != null || secretDialog != null
        ) return
        watchInboxPending = false
        work({ WatchInbox.drain(applicationContext, vault) }) { result ->
            if (result.failed > 0) message("Не удалось прочитать некоторые записи с часов. Они сохранены для повторной попытки.")
            if (result.imported > 0 && screen == Screen.FEED) showFeed()
        }
    }

    private fun showFeed() {
        stopPlayback()
        layout(Screen.FEED)
        val titleRow = row()
        titleRow.addView(heading("Дневник", 36), LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
        titleRow.addView(button("Настройки") { showSettings() })
        add(titleRow, 20)
        add(button("+ Новая запись", true) { openEditor(JournalEntry(), fromFeed = true) }, 24)
        work({ vault.readEntries() }) { result ->
            if (screen != Screen.FEED) return@work
            if (result.corruptEntryCount > 0) {
                add(text("Повреждённые записи · ${result.corruptEntryCount}", 15, textColor), 16)
            }
            val entries = result.entries
            if (entries.isEmpty()) {
                add(text("Записей пока нет", 16, mutedColor))
                return@work
            }
            if (System.currentTimeMillis() - preferences.getLong("export_time", 0) > 7 * 86_400_000L) {
                add(button("Сделать резервную копию") { launchPicker(EXPORT, "application/octet-stream") }, 20)
            }
            val groups = entries.sortedByDescending { it.timestamp }
                .groupBy { Instant.ofEpochMilli(it.timestamp).atZone(ZoneId.systemDefault()).toLocalDate() }
            for ((day, values) in groups) {
                add(heading(dayName(day), 24), 10)
                for (entry in values) {
                    val tile = card(clickable = true)
                    tile.addView(label(time(entry)))
                    val excerpt = text(entry.text.ifBlank { entry.transcript.ifBlank { attachmentSummary(entry) } },
                        18, textColor)
                    excerpt.maxLines = 5
                    excerpt.ellipsize = android.text.TextUtils.TruncateAt.END
                    tile.addView(excerpt)
                    if (entry.attachments.isNotEmpty() && (entry.text.isNotBlank() || entry.transcript.isNotBlank())) {
                        tile.addView(text(attachmentSummary(entry), 13, mutedColor))
                    }
                    tile.isFocusable = true
                    tile.setOnClickListener { if (!busy) showEntry(entry) }
                    add(tile, 12)
                }
                add(View(this).apply { minimumHeight = dp(12) })
            }
        }
    }

    private fun showEntry(entry: JournalEntry) {
        stopPlayback()
        layout(Screen.ENTRY)
        add(button("‹ Лента") { showFeed() }, 12, width = LinearLayout.LayoutParams.WRAP_CONTENT)
        val date = Instant.ofEpochMilli(entry.timestamp).atZone(ZoneId.systemDefault()).toLocalDate()
        add(heading(date.format(fullDateFormat), 34), 4)
        add(text(time(entry), 14, mutedColor), 18)
        if (entry.text.isNotBlank()) add(text(entry.text, 20, textColor).apply {
            setTextIsSelectable(true)
        }, 20)
        if (entry.transcript.isNotBlank()) {
            add(label("Расшифровка"), 6)
            add(text(entry.transcript, 16, textColor).apply { setTextIsSelectable(true) }, 18)
        }
        addTranscriptionAvailability(entry)
        entry.attachments.forEach { attachment ->
            add(button(attachment.name) { showAttachment(attachment) }, 8)
            addRetryButton(attachment, entry)
        }
        add(button("Редактировать", true) { openEditor(entry, fromFeed = false) }, 8)
        add(button("Удалить запись") {
            AlertDialog.Builder(this).setTitle("Удалить запись?")
                .setMessage("Запись останется в ранее сохранённых резервных копиях.")
                .setNegativeButton("Отмена", null)
                .setPositiveButton("Удалить") { _, _ ->
                    work({ vault.deleteEntry(entry.id) }) { showFeed() }
                }.show()
        })
    }

    private fun openEditor(entry: JournalEntry, fromFeed: Boolean, original: JournalEntry? = entry) {
        draft = entry
        returnToFeed = fromFeed
        editorOriginal = if (fromFeed) null else original
        draftCompletion = null
        renderEditor()
    }

    private fun renderEditor() {
        val entry = draft ?: return
        layout(Screen.EDITOR)
        add(button("‹ Назад") { confirmDiscard() }, 10, width = LinearLayout.LayoutParams.WRAP_CONTENT)
        add(heading(if (returnToFeed) "Новая запись" else "Редактирование", 32), 16)
        bodyInput = field("Что хочется запомнить?", multiline = true).apply { setText(entry.text) }
        add(requireNotNull(bodyInput), 12)
        val tools = row()
        tools.addView(button("+ Фото") {
            captureDraft()
            launchPicker(IMAGE, "image/*")
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(6) })
        recorderButton = button(if (audio.isRecording) "■ Стоп" else "● Запись") { toggleRecording() }
        tools.addView(recorderButton, LinearLayout.LayoutParams(0, -2, 1f))
        add(tools, 8)
        add(button("+ Аудиофайл") {
            captureDraft()
            launchPicker(AUDIO, "audio/*")
        }, 8)
        for (attachment in entry.attachments) {
            val item = row()
            item.addView(text(attachment.name, 15, textColor), LinearLayout.LayoutParams(0, -2, 1f))
            item.addView(button("Убрать") {
                if (audio.isRecording || importing || busy || transcribing) return@button
                val current = captureDraft() ?: return@button
                draft = current.copy(attachments = current.attachments.filterNot { it.id == attachment.id })
                renderEditor()
            })
            add(item, 6)
            addRetryButton(attachment, entry)
        }
        transcriptInput = field("Расшифровка аудио", multiline = true).apply {
            minLines = 2
            setText(entry.transcript)
        }
        add(requireNotNull(transcriptInput), 10)
        addTranscriptionAvailability(entry)
        statusText = text("", 14, mutedColor)
        add(requireNotNull(statusText), 8)
        add(button("Сохранить запись", true) {
            if (audio.isRecording || importing) {
                message("Дождитесь сохранения аудио.")
                return@button
            }
            val updated = captureDraft() ?: return@button
            if (updated.text.isBlank() && updated.transcript.isBlank() && updated.attachments.isEmpty()) {
                message("Добавьте текст, фото или аудио.")
                return@button
            }
            if (transcribing) {
                preview = AlertDialog.Builder(this).setTitle("Расшифровка ещё идёт")
                    .setMessage("Можно дождаться результата или сохранить аудио сейчас.")
                    .setNegativeButton("Подождать", null)
                    .setPositiveButton("Сохранить сейчас") { _, _ ->
                        audio.cancelTranscription()
                        transcribing = false
                        saveDraft(updated)
                    }.show()
                return@button
            }
            saveDraft(updated)
        })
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
        return entry.copy(
            text = bodyInput?.text?.toString() ?: entry.text,
            transcript = transcriptInput?.text?.toString() ?: entry.transcript
        ).also { draft = it }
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
            lastRecording?.delete()
            lastRecording = null
            draft = null
            editorOriginal = null
            if (returnToFeed || original == null) showFeed() else showEntry(original)
        }
    }

    private fun toggleRecording() {
        if (busy || importing) return
        if (transcribing) {
            message("Дождитесь окончания распознавания.")
            return
        }
        if (!audio.isRecording) {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MICROPHONE)
                return
            }
            startRecording()
            return
        }
        recorderButton?.text = "Сохраняем…"
        importMedia(null, RECORDING_NAME, RECORDING_MIME, recording = audio.finishRecording())
    }

    private fun startRecording() {
        runCatching { audio.startRecording() }
            .onSuccess {
                recorderButton?.text = "■ Стоп"
                statusText?.text = "Идёт запись"
            }
            .onFailure { message(it.message ?: "Микрофон недоступен.") }
    }

    @Deprecated("Platform permission callback")
    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code == RETRY_PERMISSION) {
            val attachment = pendingRetry ?: return
            pendingRetry = null
            val entry = draft ?: return
            if (screen == Screen.EDITOR && entry.attachments.contains(attachment)) {
                if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) retryAttachment(attachment, entry.id)
                else message("Для локального распознавания нужен доступ к микрофону.")
            }
            return
        }
        if (code == MICROPHONE && screen == Screen.EDITOR && results.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            startRecording()
        }
    }

    private fun importMedia(uri: Uri?, name: String, mime: String, recording: Future<File>? = null) {
        importing = true
        draftImport = work({
            val file = recording?.get()
            try {
                val source = if (file != null) file.inputStream() else input(requireNotNull(uri))
                ImportedMedia(source.use { vault.addAttachment(it, name, mime) }, file)
            } catch (error: Exception) {
                file?.delete()
                throw error
            }
        }, onFailure = {
            draftImport = null
            importing = false
            recorderButton?.text = "● Запись"
        }, onStale = { it.recording?.delete() }) { (attachment, file) ->
            draftImport = null
            val current = captureDraft() ?: run { file?.delete(); return@work }
            draft = current.copy(attachments = current.attachments + attachment)
            renderEditor()
            importing = false
            if (file != null && (polza.connected || audio.supportsTranscription)) {
                recognize(file, attachment, current.id, retry = false)
            } else {
                file?.delete()
            }
        }
    }

    private fun addTranscriptionAvailability(entry: JournalEntry) {
        if (entry.attachments.none { it.mimeType.startsWith("audio/") } || polza.connected || audio.supportsTranscription) return
        add(text(
            "Локальное распознавание недоступно. Расшифровку можно ввести вручную или подключить Polza.ai в настройках.",
            14, mutedColor
        ), 12)
    }

    private fun addRetryButton(attachment: Attachment, entry: JournalEntry) {
        if (!attachment.mimeType.startsWith("audio/") || (!polza.connected && !audio.supportsTranscription)) return
        val label = if (polza.connected) "Распознать повторно · Polza.ai" else "Распознать повторно"
        add(button(label) {
            if (busy || importing || transcribing || audio.isRecording) {
                message("Дождитесь окончания текущей операции.")
                return@button
            }
            if (!polza.connected && !audio.supportsTranscription) {
                message("Локальное распознавание недоступно. Можно подключить Polza.ai в настройках.")
                return@button
            }
            if (screen == Screen.ENTRY) openEditor(entry, fromFeed = false)
            if (!polza.connected && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                pendingRetry = attachment
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), RETRY_PERMISSION)
            } else {
                retryAttachment(attachment, entry.id)
            }
        }, 8)
    }

    private fun retryAttachment(attachment: Attachment, entryId: String) {
        importing = true
        statusText?.text = "Открываем аудио…"
        work({ vault.attachmentToCache(attachment) }, onFailure = {
            importing = false
            statusText?.text = "Не удалось открыть аудио."
        }, onStale = { it.delete() }) { file ->
            importing = false
            recognize(file, attachment, entryId, retry = true)
        }
    }

    private fun recognize(file: File, attachment: Attachment, entryId: String, retry: Boolean) {
        lastRecording = file
        val online = polza.connected
        val expected = generation
        transcribing = true
        statusText?.text = if (online) "Распознаём речь через Polza.ai…" else "Распознаём речь на устройстве…"
        val completed: (Result<String>) -> Unit = { result ->
            file.delete()
            if (generation == expected && screen == Screen.EDITOR && draft?.id == entryId) {
                transcribing = false
                result.onSuccess { recognized ->
                    val field = transcriptInput ?: return@onSuccess
                    statusText?.text = "Расшифровка готова"
                    if (retry && field.text.isNotBlank()) {
                        preview = AlertDialog.Builder(this).setTitle("Новая расшифровка")
                            .setMessage(recognized)
                            .setNeutralButton("Отмена", null)
                            .setNegativeButton("Добавить") { _, _ -> field.append("\n\n$recognized") }
                            .setPositiveButton("Заменить весь текст") { _, _ -> field.setText(recognized) }
                            .show()
                        preview?.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    } else {
                        field.append(if (field.text.isEmpty()) recognized else "\n\n$recognized")
                    }
                }.onFailure { statusText?.text = it.message ?: "Не удалось распознать речь." }
            }
        }
        try {
            if (online) audio.transcribeOnline(file, polza, attachment, completed)
            else audio.transcribe(file, completed)
        } catch (e: Exception) {
            completed(Result.failure(e))
        }
    }

    private fun showAttachment(attachment: Attachment) {
        stopPlayback()
        work({ vault.attachmentToCache(attachment) }) { file ->
            if (attachment.mimeType.startsWith("image/")) {
                try {
                    val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
                        val longest = max(info.size.width, info.size.height)
                        decoder.setTargetSampleSize((longest / 1600).coerceAtLeast(1))
                    }
                    val image = ImageView(this).apply {
                        adjustViewBounds = true
                        contentDescription = attachment.name
                        setImageBitmap(bitmap)
                    }
                    preview = AlertDialog.Builder(this).setTitle(attachment.name).setView(image)
                        .setPositiveButton("Закрыть", null).show()
                    preview?.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                } catch (_: Exception) {
                    message("Не удалось открыть изображение.")
                } finally { file.delete() }
            } else {
                try {
                    playbackFile = file
                    val player = MediaPlayer().apply { setDataSource(file.path) }
                    playback = player
                    val dialog = AlertDialog.Builder(this).setTitle(attachment.name)
                        .setMessage("Подготовка аудио…").setPositiveButton("Закрыть", null).show()
                    preview = dialog
                    dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    dialog.setOnDismissListener { stopPlayback() }
                    player.setOnPreparedListener {
                        dialog.setMessage("Воспроизведение")
                        it.start()
                    }
                    player.setOnCompletionListener { dialog.setMessage("Воспроизведение завершено") }
                    player.setOnErrorListener { _, _, _ ->
                        dialog.setMessage("Не удалось воспроизвести аудио.")
                        true
                    }
                    player.prepareAsync()
                } catch (_: Exception) {
                    stopPlayback()
                    message("Не удалось открыть аудио.")
                }
            }
        }
    }

    private fun stopPlayback() {
        val dialog = preview
        preview = null
        dialog?.setOnDismissListener(null)
        dialog?.dismiss()
        playback?.release()
        playback = null
        playbackFile?.delete()
        playbackFile = null
    }

    private fun showSettings() {
        layout(Screen.SETTINGS)
        add(button("‹ Лента") { showFeed() }, 10, width = LinearLayout.LayoutParams.WRAP_CONTENT)
        add(heading("Настройки", 34), 24)
        val speech = card()
        speech.addView(heading("Распознавание речи", 22))
        speech.addView(text(if (polza.connected) "Новые голосовые записи отправляются в Polza.ai для расшифровки GPT-4o Mini Transcribe."
            else "На устройстве. Для GPT-4o Mini Transcribe отсканируйте QR-код ключа с компьютера.", 15, mutedColor))
        speech.addView(button(if (polza.connected) "Заменить ключ по QR" else "Подключить по QR") {
            if (busy) return@button
            AlertDialog.Builder(this).setTitle("Подключить Polza.ai?")
                .setMessage("После сканирования новые записи с микрофона будут автоматически отправляться в Polza.ai. Распознавание оплачивается с вашего аккаунта.")
                .setNegativeButton("Отмена", null)
                .setPositiveButton("Сканировать") { _, _ ->
                    picker = POLZA_QR
                    val options = com.journeyapps.barcodescanner.ScanOptions()
                        .setDesiredBarcodeFormats("QR_CODE").setBeepEnabled(false)
                        .setCaptureActivity(KeyScanner::class.java)
                        .setPrompt("Наведите камеру на QR-код с компьютера")
                    startActivityForResult(options.createScanIntent(this), POLZA_QR)
                }.show()
        })
        if (polza.connected) speech.addView(button("Отключить и удалить ключ") {
            work({ polza.disconnect() }) { showSettings() }
        })
        add(speech, 12)
        val backups = card()
        backups.addView(heading("Резервная копия", 22))
        val last = preferences.getLong("export_time", 0)
        backups.addView(text(
            if (last == 0L) "Копия ещё не сохранена."
            else "Последняя копия · ${dayName(Instant.ofEpochMilli(last).atZone(ZoneId.systemDefault()).toLocalDate())}",
            15, mutedColor
        ))
        backups.addView(text(
            "Сохраните файл в Google Drive, если он доступен в списке, или скопируйте его с телефона.",
            15, mutedColor
        ))
        backups.addView(button("Экспортировать копию", true) { launchPicker(EXPORT, "application/octet-stream") })
        add(backups, 12)
        add(button("Проверить обновления") { updater.checkForUpdates(manual = true) }, 12)
        add(button("Заблокировать") { lock() }, 12)
        add(text("Версия ${BuildConfig.VERSION_NAME}", 14, mutedColor))
    }

    private fun launchPicker(code: Int, mime: String) {
        if (busy || importing || transcribing || audio.isRecording) return
        val action = if (code == EXPORT) Intent.ACTION_CREATE_DOCUMENT else Intent.ACTION_OPEN_DOCUMENT
        val request = Intent(action).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = if (code == RESTORE) "*/*" else mime
            if (code == EXPORT) {
                val stamp = java.time.LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HHmmss"))
                putExtra(Intent.EXTRA_TITLE, "Дневник_$stamp.lifelog")
            }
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
        if (code == POLZA_QR && screen == Screen.SETTINGS) {
            val payload = data?.getStringExtra("SCAN_RESULT") ?: return
            work({ polza.connect(payload) }) { showSettings() }
            return
        }
        val uri = data?.data ?: return
        when (code) {
            EXPORT -> if (screen == Screen.FEED || screen == Screen.SETTINGS) exportBackup(uri)
            RESTORE -> if (screen == Screen.LOCK && !vault.isInitialized) {
                askForMaster("Восстановление дневника") { password ->
                    authenticateDevice(binding = true, secret = password, successMessage = "Дневник восстановлен.") { cipher ->
                        input(uri).use { vault.restoreBackup(it, password, cipher) }
                    }
                }
            }
            IMAGE, AUDIO -> if (screen == Screen.EDITOR) {
                val group = if (code == IMAGE) "image/" else "audio/"
                val mime = contentResolver.getType(uri)?.takeIf { it.startsWith(group) } ?: "$group*"
                val fallback = if (code == IMAGE) "Изображение" else "Аудио"
                val name = runCatching {
                    contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                        ?.use { if (it.moveToFirst()) it.getString(0) else null }
                }.getOrNull()?.take(160)?.ifBlank { fallback } ?: fallback
                importMedia(uri, name, mime)
            }
        }
    }

    private fun exportBackup(uri: Uri) {
        val origin = screen
        askForMaster("Экспорт дневника", onAbandoned = { worker.execute { deleteBackupDocument(uri) } }) { password ->
            work({
                try {
                    requireNotNull(contentResolver.openOutputStream(uri, "wt")) {
                        "Не удалось открыть файл копии."
                    }.use { vault.exportBackup(it, password) }
                    preferences.edit().putLong("export_time", System.currentTimeMillis()).apply()
                } catch (error: Exception) {
                    deleteBackupDocument(uri)
                    throw error
                } finally { wipe(password) }
            }) {
                if (origin == Screen.FEED) showFeed() else showSettings()
                message("Копия сохранена.")
            }
        }
    }

    private fun deleteBackupDocument(uri: Uri) {
        runCatching { DocumentsContract.deleteDocument(contentResolver, uri) }
    }

    private fun input(uri: Uri) = requireNotNull(contentResolver.openInputStream(uri)) {
        "Не удалось открыть файл."
    }

    private fun askForMaster(title: String, onAbandoned: () -> Unit = {}, action: (CharArray) -> Unit) {
        val fields = column().apply { setPadding(dp(20), 0, dp(20), 0) }
        val password = field("Мастер-пароль", secret = true)
        var submitted = false
        fields.addView(password)
        secretDialog = AlertDialog.Builder(this).setTitle(title).setView(fields)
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
                    drainWatchInbox()
                }
            }
    }

    private fun lock() {
        clearDevicePrompt()
        if (locking) return
        if (screen == Screen.LOCK && !busy) {
            secretDialog?.dismiss()
            picker = null
            page.clearFocus()
            showGate()
            return
        }
        val checkpoint = captureDraft()?.let { JournalDraft(it, returnToFeed) }
        val pendingImport = draftImport
        val pendingCompletion = draftCompletion
        val recording = if (checkpoint != null && audio.isRecording) audio.finishRecording() else null
        generation++
        pendingRetry = null
        picker = null
        busy = false
        importing = false
        secretDialog?.dismiss()
        stopPlayback()
        audio.close()
        audio = JournalAudio(applicationContext)
        transcribing = false
        lastRecording?.delete()
        lastRecording = null
        draft = null
        editorOriginal = null
        draftImport = null
        draftCompletion = null
        locking = true
        worker.execute {
            try {
                if (checkpoint != null && pendingCompletion?.get()?.isSuccess != true) {
                    val imported = pendingImport?.get()
                    val media = imported?.getOrNull()
                    media?.recording?.delete()
                    val finishedRecording = recording?.let { pending ->
                        runCatching {
                            val file = pending.get()
                            try {
                                file.inputStream().use { vault.addAttachment(it, RECORDING_NAME, RECORDING_MIME) }
                            } finally { file.delete() }
                        }
                    }
                    if (imported?.isFailure == true || finishedRecording?.isFailure == true) {
                        handler.post { draftSaveError = "Не удалось сохранить вложение в черновике." }
                    }
                    val entry = checkpoint.entry
                    val attachments = entry.attachments + listOfNotNull(media?.attachment, finishedRecording?.getOrNull())
                    checkpointDraft(checkpoint.copy(entry = entry.copy(attachments = attachments)))
                }
            } finally {
                vault.lock()
                handler.post { locking = false }
            }
        }
        showGate()
    }

    private fun checkpointDraft(checkpoint: JournalDraft) {
        runCatching { vault.saveDraft(checkpoint) }.onFailure {
            handler.post { draftSaveError = "Не удалось сохранить изменения черновика." }
        }
    }

    private fun <T> work(
        block: () -> T,
        onFailure: () -> Unit = {},
        onStale: (T) -> Unit = {},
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
                    message(it.message?.take(180) ?: "Не удалось выполнить операцию.")
                }
                drainWatchInbox()
            }
            result
        }
    }

    private fun attachmentSummary(entry: JournalEntry): String {
        val photos = entry.attachments.count { it.mimeType.startsWith("image/") }
        val audios = entry.attachments.size - photos
        return listOfNotNull("Фото · $photos".takeIf { photos > 0 },
            "Аудио · $audios".takeIf { audios > 0 }).joinToString("   ")
    }

    private fun dayName(day: LocalDate): String {
        val today = LocalDate.now()
        return when (day) {
            today -> "Сегодня, ${day.format(dayFormat)}"
            today.minusDays(1) -> "Вчера, ${day.format(dayFormat)}"
            else -> day.format(fullDateFormat)
        }
    }

    private fun time(entry: JournalEntry) =
        Instant.ofEpochMilli(entry.timestamp).atZone(ZoneId.systemDefault()).format(timeFormat)

    private fun card(clickable: Boolean = false) = column().apply {
        val surface = rounded(surfaceColor, 20)
        background = if (clickable) RippleDrawable(rippleColor, surface, null) else surface
        setPadding(dp(16), dp(14), dp(16), dp(14))
        showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
        dividerDrawable = GradientDrawable().apply { setSize(1, dp(6)); setColor(Color.TRANSPARENT) }
    }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun row() = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }

    private fun add(view: View, after: Int = 0, width: Int = LinearLayout.LayoutParams.MATCH_PARENT) {
        content.addView(view, LinearLayout.LayoutParams(width, -2).apply { bottomMargin = dp(after) })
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
        setTextColor(if (primary) Color.WHITE else textColor)
        background = RippleDrawable(
            rippleColor,
            rounded(if (primary) primaryColor else secondarySurfaceColor, 24),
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

    private enum class Screen { LOCK, FEED, ENTRY, EDITOR, SETTINGS }

    private data class ImportedMedia(val attachment: Attachment, val recording: File?)

    private companion object {
        // A recreated activity must wait for the previous one to checkpoint and lock.
        val worker = Executors.newSingleThreadExecutor()
        const val RECORDING_NAME = "Голосовая запись.wav"
        const val RECORDING_MIME = "audio/wav"
        const val RETRY_PERMISSION = 16
        const val POLZA_QR = 15
        const val EXPORT = 10
        const val RESTORE = 11
        const val IMAGE = 12
        const val AUDIO = 13
        const val MICROPHONE = 14
    }
}
