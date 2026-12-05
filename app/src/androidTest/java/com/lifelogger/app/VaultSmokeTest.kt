package com.lifelogger.app

import android.app.Activity
import android.app.Instrumentation
import android.app.KeyguardManager
import android.content.Context
import android.content.ContextWrapper
import android.os.Bundle
import com.lifelogger.sync.WatchAudioProtocol
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile
import com.lifelogger.storage.EncryptedSpool
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator

/** Runs against Android Keystore and real app-private storage on an emulator or device. */
class VaultSmokeTest : Instrumentation() {
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        val result = runCatching { checkRecovery() }
        val report = Bundle().apply {
            putString("stream", result.exceptionOrNull()?.stackTraceToString()
                ?: "Vault smoke passed: staged recovery, damaged-record isolation, encrypted drafts, watch and widget inboxes, queued transcripts, failed writes, encrypted capture retry, and media seeks.\n")
        }
        finish(if (result.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED, report)
    }

    private fun checkRecovery() {
        val label = "vault-smoke-${UUID.randomUUID()}"
        val base = File(targetContext.cacheDir, label).apply { mkdirs() }
        val alias = "${targetContext.packageName}.$label"
        val master = "test-only recovery passphrase".toCharArray()
        val testKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        // The backup scenarios run without a system dialog. The real Keystore is checked separately below.
        fun binding() = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, testKey) }
        fun context(name: String): Context = object : ContextWrapper(targetContext) {
            override fun getApplicationContext(): Context = this
            override fun getPackageName(): String = alias
            override fun getCacheDir(): File = File(base, "$name-cache").apply { mkdirs() }
            override fun getNoBackupFilesDir(): File = File(base, "$name-data").apply { mkdirs() }
        }
        fun vault(name: String): Vault = Vault(context(name))
        try {
            val original = vault("original")
            val restored = vault("restored")
            if (targetContext.getSystemService(KeyguardManager::class.java).isDeviceSecure) {
                val unauthenticated = original.prepareDeviceBinding()
                check(runCatching { unauthenticated.doFinal(ByteArray(32)) }.isFailure) {
                    "Android Keystore allowed key wrapping without authentication"
                }
            }
            original.setup(master, binding())
            val photo = byteArrayOf(1, 2, 3, 4)
            val audio = ByteArray(150_000) { (it % 257).toByte() }
            val image = original.addAttachment(photo.inputStream(), "test.jpg", "image/jpeg")
            val voice = original.addAttachment(audio.inputStream(), "test.wav", "audio/wav")
            val first = JournalEntry(text = "Первая запись", transcript = "Расшифровка", attachments = listOf(image, voice))
            val second = JournalEntry(text = "Вторая запись")
            original.saveEntry(first)
            original.saveEntry(second)
            val draft = JournalDraft(
                first.copy(text = "Текст только в черновике", transcript = "Черновая расшифровка"),
                fromFeed = false
            )
            original.saveDraft(draft)
            val draftFile = File(base, "original-data").walkTopDown().single { it.name == "editor.draft" }
            val encryptedDraft = draftFile.readBytes()
            check(!encryptedDraft.toString(Charsets.ISO_8859_1)
                .contains(draft.entry.text.toByteArray().toString(Charsets.ISO_8859_1)))
            original.lock()
            check(runCatching { original.readDraft() }.isFailure)
            check(runCatching { original.unlockWithMaster("wrong passphrase".toCharArray()) }.isFailure)
            original.unlockWithMaster(master)
            check(original.readDraft() == draft)
            check(original.entries().toSet() == setOf(first, second))
            val interrupted = draft.copy(pendingTranscriptionId = voice.id)
            original.saveDraft(interrupted)
            original.lock()
            original.unlockWithMaster(master)
            check(original.readDraft() == interrupted)
            check(original.openAttachment(voice).use { it.readBytes() }.contentEquals(audio))
            original.saveDraft(draft)
            check(original.readDraft() == draft)
            draftFile.writeBytes(encryptedDraft.copyOf().apply { this[lastIndex] = (last().toInt() xor 1).toByte() })
            check(runCatching { original.readDraft() }.isFailure)
            check(original.entries().toSet() == setOf(first, second))
            original.saveDraft(draft)
            val backup = ByteArrayOutputStream().also { original.exportBackup(it, master) }.toByteArray()
            val clearText = first.text.toByteArray().toString(Charsets.ISO_8859_1)
            check(!backup.toString(Charsets.ISO_8859_1).contains(clearText))
            check(runCatching { restored.restoreBackup(backup.inputStream(), "wrong passphrase".toCharArray(), binding()) }.isFailure)
            check(runCatching { restored.restoreBackup(backup.copyOf(backup.size - 1).inputStream(), master, binding()) }.isFailure)
            val tampered = backup.copyOf().apply { this[size / 2] = (this[size / 2].toInt() xor 1).toByte() }
            check(runCatching { restored.restoreBackup(tampered.inputStream(), master, binding()) }.isFailure)
            check(!restored.isInitialized)
            val stagedBackup = File(base, "backup.sealed")
            EncryptedSpool.write(stagedBackup) { it.write(backup) }
            EncryptedSpool.open(stagedBackup).use { restored.restoreBackup(it, master, binding()) }
            restored.lock()
            restored.unlockWithMaster(master)
            check(restored.entries().toSet() == setOf(first, second))
            check(restored.readDraft() == null)
            original.clearDraft()
            check(original.readDraft() == null)
            check(restored.openAttachment(image).use { it.readBytes() }.contentEquals(photo))
            check(restored.openAttachment(voice).use { it.readBytes() }.contentEquals(audio))
            check(runCatching { restored.restoreBackup(backup.inputStream(), master, binding()) }.isFailure)
            val damaged = File(base, "restored-data").walkTopDown().single { it.name == "${first.id}.entry" }
            damaged.writeBytes(byteArrayOf(0))
            check(restored.readEntries() == VaultReadResult(listOf(second), 1))
            check(runCatching { restored.exportBackup(ByteArrayOutputStream()) }.isFailure)
            val watchContext = context("watch")
            val watchVault = Vault(watchContext)
            watchVault.setup(master, binding())
            watchVault.lock()
            val recordingId = UUID.randomUUID()
            val recordingTime = 1_800_000_000_000L
            val payload = audio + byteArrayOf(99)
            val incoming = payload.inputStream()
            AudioInbox.stage(watchContext, recordingId, recordingTime, audio.size.toLong(), incoming)
            check(incoming.read() == 99) { "Watch inbox consumed bytes beyond the recording" }
            val pending = File(watchContext.noBackupFilesDir, "watch-inbox/$recordingId.pending")
            check(!pending.readBytes().toString(Charsets.ISO_8859_1)
                .contains(audio.copyOfRange(0, 256).toString(Charsets.ISO_8859_1)))
            val truncatedId = UUID.randomUUID()
            check(runCatching {
                AudioInbox.stage(watchContext, truncatedId, recordingTime, audio.size.toLong(), audio.copyOf(100).inputStream())
            }.isFailure)
            check(!File(pending.parentFile, "$truncatedId.pending").exists())
            val framed = ByteArrayOutputStream().also { bytes ->
                val header = WatchAudioProtocol.Header(truncatedId, recordingTime, audio.size.toLong())
                WatchAudioProtocol.write(DataOutputStream(bytes), header, audio.inputStream())
            }.toByteArray()
            val cutChannel = DataInputStream(framed.copyOf(framed.size - 1).inputStream())
            val cutHeader = WatchAudioProtocol.readHeader(cutChannel)
            check(runCatching {
                AudioInbox.stage(
                    watchContext, cutHeader.id, cutHeader.recordedAt, cutHeader.size,
                    WatchAudioProtocol.payload(cutChannel, cutHeader.size)
                )
            }.isFailure)
            check(!File(pending.parentFile, "$truncatedId.pending").exists())
            watchVault.unlockWithMaster(master)
            check(AudioInbox.drain(watchContext, watchVault) == AudioInbox.DrainResult(1, 0))
            val received = watchVault.entries().single()
            check(received.id == recordingId.toString() && received.timestamp == recordingTime)
            check(AudioInbox.nextTranscription(watchContext, null) == null)
            check(watchVault.openAttachment(received.attachments.single()).use { it.readBytes() }.contentEquals(audio))
            watchVault.deleteEntry(received.id)
            val duplicate = payload.inputStream()
            AudioInbox.stage(watchContext, recordingId, recordingTime, audio.size.toLong(), duplicate)
            check(duplicate.read() == 99)
            check(AudioInbox.drain(watchContext, watchVault) == AudioInbox.DrainResult(0, 0))
            check(watchVault.entries().isEmpty()) { "A retried watch transfer resurrected a deleted entry" }
            val damagedId = UUID.randomUUID()
            val intactId = UUID.randomUUID()
            AudioInbox.stage(watchContext, damagedId, recordingTime, audio.size.toLong(), audio.inputStream())
            AudioInbox.stage(watchContext, intactId, recordingTime, audio.size.toLong(), audio.inputStream())
            File(pending.parentFile, "$damagedId.pending").writeBytes(byteArrayOf(0))
            check(AudioInbox.drain(watchContext, watchVault, autoTranscribe = true) == AudioInbox.DrainResult(1, 1))
            check(watchVault.entries().single().id == intactId.toString())
            val watchJob = checkNotNull(AudioInbox.nextTranscription(watchContext, null))
            check(watchJob == AudioInbox.Transcription(AudioInbox.Source.WATCH, intactId.toString()))
            watchVault.lock()
            val widgetId = UUID.randomUUID()
            AudioInbox.stage(
                watchContext, widgetId, recordingTime, audio.size.toLong(), audio.inputStream(), AudioInbox.Source.WIDGET
            )
            watchVault.unlockWithMaster(master)
            check(AudioInbox.drain(watchContext, watchVault, autoTranscribe = true) == AudioInbox.DrainResult(1, 1))
            val widgetEntry = checkNotNull(watchVault.readEntry(widgetId.toString()))
            check(widgetEntry.timestamp == recordingTime)
            val widgetAudio = widgetEntry.attachments.single()
            check(widgetAudio.mimeType == "audio/wav" && widgetAudio.name == "Быстрая запись.wav")
            check(watchVault.openAttachment(widgetAudio).use { it.readBytes() }.contentEquals(audio))
            check(AudioInbox.nextTranscription(watchContext, watchJob.entryId) ==
                AudioInbox.Transcription(AudioInbox.Source.WIDGET, widgetId.toString()))
            val watchEntry = checkNotNull(watchVault.readEntry(watchJob.entryId))
            check(watchVault.saveQueuedTranscript(watchEntry.id, watchEntry.attachments.single(), "Запись с часов")
                ?.transcript == "Запись с часов")
            AudioInbox.finishTranscription(watchContext, watchJob)
            val widgetJob = checkNotNull(AudioInbox.nextTranscription(watchContext, null))
            check(widgetJob.entryId == widgetEntry.id)
            check(watchVault.saveQueuedTranscript(widgetEntry.id, widgetAudio, "Запись из виджета")
                ?.transcript == "Запись из виджета")
            watchVault.saveEntry(widgetEntry.copy(transcript = "Введено вручную"))
            check(watchVault.saveQueuedTranscript(widgetEntry.id, widgetAudio, "Облачный текст") == null)
            check(watchVault.readEntry(widgetEntry.id)?.transcript == "Введено вручную")
            AudioInbox.finishTranscription(watchContext, widgetJob)
            check(AudioInbox.nextTranscription(watchContext, null) == null)
            AudioInbox.stage(
                watchContext, widgetId, recordingTime, audio.size.toLong(), audio.inputStream(), AudioInbox.Source.WIDGET
            )
            check(AudioInbox.drain(watchContext, watchVault, autoTranscribe = true) == AudioInbox.DrainResult(0, 1))
            check(AudioInbox.nextTranscription(watchContext, null) == null)
            val diskEntry = JournalEntry(text = "Should fail before publication")
            val entriesDirectory = File(context("watch").noBackupFilesDir, "journal-vault")
                .listFiles()!!.single { it.isDirectory }
            val blockedEntry = File(entriesDirectory, "${diskEntry.id}.entry").apply { mkdir() }
            File(blockedEntry, "occupied").writeText("Keep the existing destination")
            check(runCatching { watchVault.saveEntry(diskEntry) }.isFailure)
            check(File(blockedEntry, "occupied").isFile)
            blockedEntry.deleteRecursively()

            val sound = ByteArray(150_000) { (it % 133).toByte() }
            val seekable = restored.addAttachment(sound.inputStream(), "test.wav", "audio/wav")
            restored.attachmentSource(seekable).use { media ->
                val position = 64 * 1024 - 33
                val slice = ByteArray(257)
                check(media.readAt(position.toLong(), slice, 0, slice.size) == slice.size)
                check(slice.contentEquals(sound.copyOfRange(position, position + slice.size)))
                restored.lock()
                check(runCatching { media.readAt(position.toLong(), slice, 0, slice.size) }.isFailure)
            }
            restored.unlockWithMaster(master)

            val retryId = UUID.randomUUID()
            val retryRoot = QuickRecordingService.recordingDirectory(watchContext).apply { mkdirs() }
            val partial = File(retryRoot, "${retryId}_${recordingTime}.pcm-part")
            EncryptedSpool.write(partial) { it.write(sound) }
            val blockedPending = File(watchContext.noBackupFilesDir, "widget-inbox/$retryId.pending").apply { mkdir() }
            File(blockedPending, "occupied").writeText("A directory cannot be a committed recording")
            check(QuickRecordingService.retryRecordings(watchContext) == 1)
            val retryFile = File(retryRoot, "${retryId}_${recordingTime}.pcm")
            check(retryFile.isFile && !partial.exists())
            blockedPending.deleteRecursively()
            check(QuickRecordingService.retryRecordings(watchContext) == 0)
            check(!retryFile.exists())
            check(AudioInbox.drain(watchContext, watchVault) == AudioInbox.DrainResult(1, 1))
            val recovered = checkNotNull(watchVault.readEntry(retryId.toString())).attachments.single()
            val wav = watchVault.openAttachment(recovered).use { it.readBytes() }
            check(wav.copyOfRange(0, 4).decodeToString() == "RIFF")
            check(wav.copyOfRange(44, wav.size).contentEquals(sound))

            val truncatedSpoolId = UUID.randomUUID()
            val truncated = File(retryRoot, "${truncatedSpoolId}_${recordingTime}.pcm")
            EncryptedSpool.write(truncated) { it.write(sound) }
            RandomAccessFile(truncated, "rw").use { it.setLength(it.length() - 3) }
            check(QuickRecordingService.retryRecordings(watchContext) == 1)
            check(truncated.isFile)
            check(!File(watchContext.noBackupFilesDir, "widget-inbox/$truncatedSpoolId.pending").exists())
            watchVault.lock()
            restored.lock()
            original.lock()
        } finally {
            master.fill('\u0000')
            base.deleteRecursively()
            KeyStore.getInstance("AndroidKeyStore").apply {
                load(null)
                deleteEntry("$alias.vault.system.v1")
                deleteEntry("$alias.watch-inbox.v1")
            }
        }
    }
}
