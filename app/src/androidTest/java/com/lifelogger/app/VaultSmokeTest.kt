package com.lifelogger.app

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.ContextWrapper
import android.os.Bundle
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.KeyStore
import java.util.UUID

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
                ?: "Vault smoke passed: PIN, attachment recovery, tampering, truncation and record isolation.\n")
        }
        finish(if (result.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED, report)
    }

    private fun checkRecovery() {
        val label = "vault-smoke-${UUID.randomUUID()}"
        val base = File(targetContext.cacheDir, label).apply { mkdirs() }
        val alias = "${targetContext.packageName}.$label"
        val master = "test-only recovery passphrase".toCharArray()
        val pin = "258036".toCharArray()
        val targetPin = "975319".toCharArray()
        fun vault(name: String): Vault = Vault(object : ContextWrapper(targetContext) {
            override fun getApplicationContext(): Context = this
            override fun getPackageName(): String = alias
            override fun getCacheDir(): File = File(base, "$name-cache").apply { mkdirs() }
            override fun getNoBackupFilesDir(): File = File(base, "$name-data").apply { mkdirs() }
        })
        try {
            val original = vault("original")
            val restored = vault("restored")
            original.setup(pin, master)
            val photo = byteArrayOf(1, 2, 3, 4)
            val audio = ByteArray(150_000) { (it % 257).toByte() }
            val image = original.addAttachment(photo.inputStream(), "test.jpg", "image/jpeg")
            val voice = original.addAttachment(audio.inputStream(), "test.wav", "audio/wav")
            val first = JournalEntry(text = "Первая запись", transcript = "Расшифровка", attachments = listOf(image, voice))
            val second = JournalEntry(text = "Вторая запись")
            original.saveEntry(first)
            original.saveEntry(second)
            original.lock()
            check(runCatching { original.unlock("000000".toCharArray()) }.isFailure)
            original.unlock(pin)
            val backup = ByteArrayOutputStream().also { original.exportBackup(it, master) }.toByteArray()
            val clearText = first.text.toByteArray().toString(Charsets.ISO_8859_1)
            check(!backup.toString(Charsets.ISO_8859_1).contains(clearText))
            check(runCatching { restored.restoreBackup(backup.inputStream(), "wrong passphrase".toCharArray(), targetPin) }.isFailure)
            check(runCatching { restored.restoreBackup(backup.copyOf(backup.size - 1).inputStream(), master, targetPin) }.isFailure)
            val tampered = backup.copyOf().apply { this[size / 2] = (this[size / 2].toInt() xor 1).toByte() }
            check(runCatching { restored.restoreBackup(tampered.inputStream(), master, targetPin) }.isFailure)
            check(!restored.isInitialized)
            restored.restoreBackup(backup.inputStream(), master, targetPin)
            restored.lock()
            restored.unlock(targetPin)
            check(restored.entries().toSet() == setOf(first, second))
            check(restored.attachmentToCache(image).readBytes().contentEquals(photo))
            check(restored.attachmentToCache(voice).readBytes().contentEquals(audio))
            check(runCatching { restored.restoreBackup(backup.inputStream(), master, targetPin) }.isFailure)
            val damaged = File(base, "restored-data").walkTopDown().single { it.name == "${first.id}.entry" }
            damaged.writeBytes(byteArrayOf(0))
            check(restored.readEntries() == VaultReadResult(listOf(second), 1))
            check(runCatching { restored.exportBackup(ByteArrayOutputStream()) }.isFailure)
            restored.lock()
            original.lock()
        } finally {
            master.fill('\u0000')
            pin.fill('\u0000')
            targetPin.fill('\u0000')
            base.deleteRecursively()
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry("$alias.vault.pin.v1")
        }
    }
}
