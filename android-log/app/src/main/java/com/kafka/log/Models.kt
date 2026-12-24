package com.kafka.log

import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

fun obj(vararg fields: Pair<String, Any?>) =
    JSONObject().apply {
        fields.forEach { (key, value) ->
            put(
                key,
                when (value) {
                    null -> JSONObject.NULL
                    is List<*> -> JSONArray(value)
                    else -> value
                },
            )
        }
    }

fun JSONObject.optional(key: String): String? =
    if (isNull(key)) null else optString(key).takeIf { it.isNotEmpty() }

fun JSONArray.strings() = (0 until length()).map { getString(it) }

fun <T> JSONArray.mapObjects(convert: (JSONObject) -> T) =
    (0 until length()).map { convert(getJSONObject(it)) }

data class Profile(
    val id: String,
    val name: String,
    val handle: String,
    val bio: String,
    val avatar: String?,
    val revision: Int,
) {
    companion object {
        fun parse(j: JSONObject) =
            Profile(
                j.getString("id"),
                j.getString("name"),
                j.getString("handle"),
                j.optString("bio"),
                j.optional("avatar"),
                j.getInt("revision"),
            )
    }
}

data class Post(
    val id: String,
    val text: String,
    val images: List<String>,
    val createdAt: Long,
    val revision: Int,
    val replyCount: Int,
    val liked: Boolean = false,
    val saved: Boolean = false,
    val archived: Boolean = false,
    val rootId: String? = null,
) {
    companion object {
        fun parse(j: JSONObject) =
            Post(
                j.getString("id"),
                j.getString("text"),
                j.getJSONArray("images").strings(),
                j.getLong("createdAt"),
                j.getInt("revision"),
                j.optInt("replyCount"),
                j.optBoolean("liked"),
                j.optBoolean("saved"),
                j.optBoolean("archived"),
                j.optional("rootId") ?: j.optional("threadRootId"),
            )
    }
}

data class Reply(val id: String, val text: String, val createdAt: Long, val revision: Int) {
    companion object {
        fun parse(j: JSONObject) =
            Reply(
                j.getString("id"),
                j.getString("text"),
                j.getLong("createdAt"),
                j.getInt("revision"),
            )
    }
}

data class Stats(val posts: Int = 0, val media: Int = 0, val replies: Int = 0) {
    companion object {
        fun parse(j: JSONObject) = Stats(j.optInt("posts"), j.optInt("media"), j.optInt("replies"))
    }
}

data class Workspace(
    val owner: String,
    val profiles: List<Profile>,
    val active: String?,
    val maxImages: Int,
    val maxBytes: Long,
    val storage: Boolean,
    val orderRevision: Int = 0,
) {
    companion object {
        fun parse(j: JSONObject) =
            Workspace(
                j.getString("ownerId"),
                j.getJSONArray("profiles").mapObjects(Profile::parse),
                j.optional("activeProfileId"),
                j.optInt("maxImagesPerPost", 20).coerceIn(1, 100),
                j.optLong("maxImageBytes", 18L * 1024 * 1024),
                j.optBoolean("storageEnabled"),
                j.optInt("profileOrderRevision"),
            )
    }
}

data class Feed(
    val posts: List<Post>,
    val next: Int?,
    val total: Int,
    val stats: Stats,
    val replyEntries: List<ReplyEntry> = emptyList(),
    val groupOffsets: Map<String, Int> = emptyMap(),
) {
    companion object {
        fun parse(j: JSONObject) =
            Feed(
                j.optJSONArray("groups")
                    ?.mapObjects { group ->
                        group.getJSONArray("parts").mapObjects {
                            Post.parse(it).copy(rootId = group.getString("rootId"))
                        }
                    }
                    ?.flatten() ?: j.getJSONArray("posts").mapObjects(Post::parse),
                if (j.isNull("nextOffset")) null else j.getInt("nextOffset"),
                j.getInt("total"),
                Stats.parse(j.getJSONObject("stats")),
                j.optJSONArray("replyEntries")?.mapObjects(ReplyEntry::parse).orEmpty(),
                j.optJSONArray("groups")
                    ?.mapObjects { group ->
                        group.getString("rootId") to
                            (if (group.isNull("nextOffset")) null else group.getInt("nextOffset"))
                    }
                    ?.mapNotNull { (id, offset) -> offset?.let { id to it } }
                    ?.toMap()
                    .orEmpty(),
            )
    }
}

data class ReplyEntry(val post: Post, val reply: Reply) {
    companion object {
        fun parse(j: JSONObject) =
            ReplyEntry(Post.parse(j.getJSONObject("post")), Reply.parse(j.getJSONObject("reply")))
    }
}

enum class FeedTab {
    THREADS,
    REPLIES,
    MEDIA,
    SAVED,
    ARCHIVE,
}

data class ServerDraft(
    val text: String,
    val images: List<String>,
    val parts: List<String>,
    val revision: Int,
) {
    val empty
        get() = text.isBlank() && images.isEmpty() && parts.all(String::isBlank)

    companion object {
        fun parse(j: JSONObject) =
            ServerDraft(
                j.optString("text"),
                j.optJSONArray("images")?.strings().orEmpty(),
                j.optJSONArray("parts")?.strings().orEmpty(),
                j.getInt("revision"),
            )
    }
}

data class Attachment(
    val id: String = UUID.randomUUID().toString(),
    val uri: String? = null,
    val ready: Boolean = false,
    val phase: String = if (ready) "완료" else "대기",
    val error: String? = null,
    val camera: CameraPhoto? = null,
) {
    fun json() = obj("id" to id, "uri" to uri, "ready" to ready, "camera" to camera?.json())

    companion object {
        fun parse(j: JSONObject) =
            Attachment(
                j.getString("id"),
                j.optional("uri"),
                j.optBoolean("ready"),
                if (j.optBoolean("ready")) "완료" else "대기",
                camera = j.optJSONObject("camera")?.let(CameraPhoto::parse),
            )
    }
}

data class Editor(
    val profile: String,
    val id: String = UUID.randomUUID().toString(),
    val revision: Int? = null,
    val text: String = "",
    val images: List<Attachment> = emptyList(),
    val originalText: String = "",
    val originalImages: List<String> = emptyList(),
    val submitting: Boolean = false,
    val pendingPayload: String? = null,
    val conflict: Boolean = false,
    val parts: List<String> = emptyList(),
    val appendTo: String? = null,
) {
    val changed
        get() = text != originalText || images.map { it.id } != originalImages || parts.isNotEmpty()

    val valid
        get() = canSubmit && images.all(Attachment::ready)

    val canSubmit
        get() =
            text.length <= 50000 &&
                (text.isNotBlank() || (appendTo == null && images.isNotEmpty())) &&
                parts.all { it.isNotBlank() && it.length <= 50000 } &&
                !submitting

    fun json() =
        obj(
            "profile" to profile,
            "id" to id,
            "revision" to revision,
            "text" to text,
            "images" to JSONArray(images.map { it.json() }),
            "originalText" to originalText,
            "originalImages" to originalImages,
            "pendingPayload" to pendingPayload,
            "conflict" to conflict,
            "parts" to parts,
            "appendTo" to appendTo,
        )

    companion object {
        fun parse(j: JSONObject) =
            Editor(
                j.getString("profile"),
                j.getString("id"),
                if (j.isNull("revision")) null else j.getInt("revision"),
                j.getString("text"),
                j.getJSONArray("images").mapObjects(Attachment::parse),
                j.optString("originalText"),
                j.optJSONArray("originalImages")?.strings().orEmpty(),
                pendingPayload = j.optional("pendingPayload"),
                conflict = j.optBoolean("conflict"),
                parts = j.optJSONArray("parts")?.strings().orEmpty(),
                appendTo = j.optional("appendTo"),
            )
    }
}

fun <T> List<T>.move(from: Int, delta: Int): List<T> =
    toMutableList().apply {
        val to = from + delta
        if (from in indices && to in indices) add(to, removeAt(from))
    }
