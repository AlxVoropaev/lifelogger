package com.lifelogger.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class PolzaSettings(context: Context) {
    private val prefs = context.getSharedPreferences("polza", Context.MODE_PRIVATE)
    private val alias = "lifelogger.polza"
    val connected get() = prefs.contains("key")

    private fun deviceKey(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        check(create) { "Отсканируйте ключ Polza.ai ещё раз." }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }

    fun connect(payload: String) {
        val prefix = "lifelogger:polza:v1:"
        require(payload.startsWith(prefix)) { "Нужен QR-код Polza.ai для Lifelogger." }
        val key = payload.removePrefix(prefix)
        require(key.matches(Regex("[A-Za-z0-9._~-]{12,512}"))) { "Неверный формат ключа." }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, deviceKey(true))
        val encrypted = cipher.doFinal(key.toByteArray())
        check(prefs.edit().putString("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .putString("key", Base64.encodeToString(encrypted, Base64.NO_WRAP)).commit())
    }

    fun disconnect() { check(prefs.edit().clear().commit()) }

    fun key(): String {
        fun bytes(name: String) = Base64.decode(requireNotNull(prefs.getString(name, null)), Base64.DEFAULT)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, deviceKey(false), GCMParameterSpec(128, bytes("iv")))
        return String(cipher.doFinal(bytes("key")), Charsets.UTF_8)
    }
}

internal fun polzaConnection() =
    URL("https://polza.ai/api/v1/audio/transcriptions").openConnection() as HttpURLConnection

internal fun transcribeWithPolza(connection: HttpURLConnection, key: String, attachment: Attachment, openAudio: () -> InputStream): String {
    val boundary = UUID.randomUUID().toString()
    val mime = attachment.mimeType.lowercase().takeIf { it.matches(Regex("audio/[a-z0-9.+-]+")) }
        ?: "application/octet-stream"
    val extension = attachment.name.substringAfterLast('.', "").lowercase()
        .takeIf { it.matches(Regex("[a-z0-9]{1,8}")) }
        ?: android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: "bin"
    val header = ("--$boundary\r\nContent-Disposition: form-data; name=\"model\"\r\n\r\nopenai/gpt-4o-mini-transcribe\r\n" +
        "--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"recording.$extension\"\r\n" +
        "Content-Type: $mime\r\n\r\n").toByteArray()
    val end = "\r\n--$boundary--\r\n".toByteArray()
    connection.apply {
        requestMethod = "POST"
        instanceFollowRedirects = false
        connectTimeout = 15_000
        readTimeout = 180_000
        doOutput = true
        setRequestProperty("Authorization", "Bearer $key")
        setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        setFixedLengthStreamingMode(header.size + attachment.size + end.size)
    }
    connection.outputStream.use { output ->
        output.write(header)
        openAudio().use { it.copyTo(output) }
        output.write(end)
    }
    val status = connection.responseCode
    check(status in 200..299) { "Polza.ai вернул HTTP $status. Можно ввести текст вручную." }
    return JSONObject(connection.inputStream.use { input ->
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            check(output.size() + count <= MAX_RESPONSE_BYTES) { "Слишком большой ответ Polza.ai." }
            output.write(buffer, 0, count)
        }
        output.toString("UTF-8")
    })
        .getString("text").trim().also { check(it.isNotBlank()) { "Речь не распознана." } }
}

private const val MAX_RESPONSE_BYTES = 1024 * 1024
