package com.kafka.log

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URLEncoder
import java.time.Instant
import java.time.ZoneOffset
import org.json.JSONObject

enum class CameraSource(val label: String) {
    DAILY("일상"),
    DIET("다이어트");

    fun url(api: String, id: String? = null, thumb: Boolean = true, older: String? = null): String {
        val photo = id?.let { URLEncoder.encode(it, "UTF-8") }
        return when (this) {
            DAILY ->
                BuildConfig.WEB_URL +
                    "/api/log-camera/daily" +
                    when {
                        photo != null -> "?id=$photo&view=${if (thumb) "thumb" else "image"}"
                        older != null -> "?older=${URLEncoder.encode(older, "UTF-8")}"
                        else -> ""
                    }
            DIET ->
                api +
                    "/api/diet/camera-media" +
                    when {
                        photo == null -> "/picker" +
                            (older?.let { "?older=" + URLEncoder.encode(it, "UTF-8") } ?: "")
                        thumb -> "/$photo/thumbnail?edge=400"
                        else -> "/$photo/image"
                    }
        }
    }
}

data class CameraPhoto(
    val source: CameraSource,
    val id: String,
    val date: String,
    val time: String,
) {
    val key
        get() = "${source.name}:$id"

    fun json() = obj("source" to source.name, "id" to id, "date" to date, "time" to time)

    companion object {
        fun parse(j: JSONObject) =
            CameraPhoto(
                CameraSource.valueOf(j.getString("source").uppercase()),
                j.getString("id"),
                j.getString("date"),
                j.getString("time"),
            )

        fun diet(j: JSONObject): CameraPhoto? {
            if (
                j.optional("imageRef") == null ||
                    j.optional("deletedAt") != null ||
                    j.optional("purgedAt") != null ||
                    j.optBoolean("purgeRequested")
            )
                return null
            return runCatching {
                    val offset = ZoneOffset.ofTotalSeconds(j.getInt("offsetMinutes") * 60)
                    val time =
                        Instant.parse(j.getString("capturedAt")).atOffset(offset).toLocalTime()
                    CameraPhoto(
                        CameraSource.DIET,
                        j.getString("clientMediaId"),
                        j.getString("capturedDate"),
                        time.toString(),
                    )
                }
                .getOrNull()
        }
    }
}

data class CameraPage(val photos: List<CameraPhoto>, val older: String?)

internal fun InputStream.readLimited(maxBytes: Long): ByteArray {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = read(buffer)
        if (count < 0) break
        require(out.size().toLong() + count <= maxBytes) { "사진 크기 한도를 초과했습니다." }
        out.write(buffer, 0, count)
    }
    return out.toByteArray()
}
