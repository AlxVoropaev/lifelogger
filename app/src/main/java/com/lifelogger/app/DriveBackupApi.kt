package com.lifelogger.app

import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.time.YearMonth

internal class DriveRequestException(val status: Int) : IOException("Google Drive HTTP $status")

internal data class DriveMonthArchive(val id: String, val month: YearMonth, val closed: Boolean, val fingerprint: String, val publisher: String)

internal class DriveBackupApi(private val token: String) {
    fun folder(id: String, account: String?): DriveFolder {
        val url = endpoint("/files/${id.encodedId()}", "fields" to "id,name,mimeType,trashed,capabilities(canAddChildren)",
            "supportsAllDrives" to "true")
        val data = jsonRequest("GET", url)
        require(data.getString("mimeType") == DriveBackup.FOLDER_MIME && !data.optBoolean("trashed") &&
            data.getJSONObject("capabilities").optBoolean("canAddChildren")) { "Выберите папку с правом записи" }
        val accountName = account ?: jsonRequest("GET", endpoint("/about", "fields" to "user/emailAddress"))
            .getJSONObject("user").getString("emailAddress")
        require(accountName.isNotBlank())
        return DriveFolder(data.getString("id"), data.getString("name"), accountName)
    }

    fun archives(folder: String, journal: String): List<DriveMonthArchive> {
        val result = mutableListOf<DriveMonthArchive>()
        var page: String? = null
        do {
            val url = endpoint("/files", "q" to "'${folder.encodedId()}' in parents and trashed = false and " +
                "appProperties has { key='lifeloggerJournal' and value='$journal' }",
                "fields" to "nextPageToken,files(id,appProperties)", "pageSize" to "1000", "pageToken" to page,
                "supportsAllDrives" to "true", "includeItemsFromAllDrives" to "true")
            val listing = jsonRequest("GET", url)
            val files = listing.getJSONArray("files")
            for (index in 0 until files.length()) {
                val file = files.getJSONObject(index)
                val properties = file.getJSONObject("appProperties")
                result += DriveMonthArchive(file.getString("id"), YearMonth.parse(properties.getString("month")),
                    properties.getString("closed").toBooleanStrict(), properties.getString("fingerprint"),
                    properties.getString("publisher"))
            }
            page = listing.optString("nextPageToken").takeIf { it.isNotEmpty() }
        } while (page != null)
        return result
    }

    fun closeMonth(id: String, month: YearMonth) {
        jsonRequest("PATCH", endpoint("/files/${id.encodedId()}", "fields" to "id", "supportsAllDrives" to "true"),
            JSONObject().put("name", "$month.zip").put("appProperties", JSONObject().put("closed", "true")))
    }

    fun upload(
        folder: String, previous: String?, journal: String, month: YearMonth, closed: Boolean,
        fingerprint: String, publisher: String, zip: File, checkActive: () -> Unit
    ) {
        val path = if (previous == null) "/files" else "/files/${previous.encodedId()}"
        val start = endpoint(path, "uploadType" to "resumable", "fields" to "id", "supportsAllDrives" to "true", upload = true)
        val filename = if (closed) "$month.zip" else "$month-current.zip"
        val properties = JSONObject().put("lifeloggerJournal", journal).put("month", month.toString())
            .put("closed", closed.toString()).put("fingerprint", fingerprint).put("publisher", publisher)
        val metadata = JSONObject().put("name", filename).put("mimeType", "application/zip")
            .put("appProperties", properties)
        if (previous == null) metadata.put("parents", JSONArray().put(folder))
        val size = zip.length()
        val initial = connection(if (previous == null) "POST" else "PATCH", start)
        val uploadUrl = try {
            initial.setRequestProperty("X-Upload-Content-Type", "application/zip")
            initial.setRequestProperty("X-Upload-Content-Length", size.toString())
            initial.sendJson(metadata)
            initial.requireSuccess()
            val location = URL(checkNotNull(initial.getHeaderField("Location")))
            require(location.protocol == "https" && location.host == "www.googleapis.com")
            location
        } finally {
            initial.disconnect()
        }

        RandomAccessFile(zip, "r").use { input ->
            val buffer = ByteArray(256 * 1024)
            var position = 0L
            while (position < size) {
                checkActive()
                val count = minOf(size - position, 8L * 1024 * 1024)
                val end = position + count
                val request = connection("PUT", uploadUrl)
                try {
                    request.setRequestProperty("Content-Type", "application/zip")
                    request.setRequestProperty("Content-Range", "bytes $position-${end - 1}/$size")
                    request.setFixedLengthStreamingMode(count)
                    request.doOutput = true
                    input.seek(position)
                    request.outputStream.use { out ->
                        var remaining = count
                        while (remaining > 0) {
                            checkActive()
                            val length = minOf(remaining, buffer.size.toLong()).toInt()
                            input.readFully(buffer, 0, length)
                            out.write(buffer, 0, length)
                            remaining -= length
                        }
                    }
                    when (val status = request.responseCode) {
                        200, 201 -> {
                            check(end == size)
                            return
                        }
                        308 -> {
                            val received = request.getHeaderField("Range")?.removePrefix("bytes=0-")?.toLongOrNull()
                            val next = received?.plus(1) ?: 0L
                            if (next <= position || next > end || next >= size) throw IOException("Google Drive upload stalled")
                            position = next
                        }
                        else -> throw DriveRequestException(status)
                    }
                } finally {
                    request.disconnect()
                }
            }
        }
        throw IOException("Google Drive did not confirm the upload")
    }

    private fun jsonRequest(method: String, url: URL, payload: JSONObject? = null): JSONObject {
        val request = connection(method, url)
        try {
            if (payload != null) request.sendJson(payload)
            request.requireSuccess()
            return request.inputStream.bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText()) }
        } finally {
            request.disconnect()
        }
    }

    private fun connection(method: String, url: URL) = (url.openConnection() as HttpURLConnection).apply {
        requestMethod = method
        instanceFollowRedirects = false
        connectTimeout = 20_000
        readTimeout = 30_000
        setRequestProperty("Authorization", "Bearer $token")
    }

    private fun HttpURLConnection.sendJson(value: JSONObject) {
        val bytes = value.toString().toByteArray(Charsets.UTF_8)
        setRequestProperty("Content-Type", "application/json; charset=UTF-8")
        setFixedLengthStreamingMode(bytes.size)
        doOutput = true
        outputStream.use { it.write(bytes) }
    }

    private fun HttpURLConnection.requireSuccess() {
        val status = responseCode
        if (status !in 200..299) throw DriveRequestException(status)
    }

    private fun endpoint(path: String, vararg parameters: Pair<String, String?>, upload: Boolean = false): URL {
        val base = if (upload) "https://www.googleapis.com/upload/drive/v3" else "https://www.googleapis.com/drive/v3"
        val uri = Uri.parse(base + path).buildUpon()
        parameters.forEach { (key, value) -> if (value != null) uri.appendQueryParameter(key, value) }
        return URL(uri.toString())
    }

    private fun String.encodedId(): String = also { require(it.matches(Regex("[A-Za-z0-9_-]+"))) }
}
