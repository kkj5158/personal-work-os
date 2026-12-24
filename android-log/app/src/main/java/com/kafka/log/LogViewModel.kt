package com.kafka.log

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

data class UiState(
    val signedIn: Boolean = false,
    val workspace: Workspace? = null,
    val profile: Profile? = null,
    val posts: List<Post> = emptyList(),
    val next: Int? = null,
    val stats: Stats = Stats(),
    val loading: Boolean = false,
    val busy: Boolean = false,
    val error: String? = null,
    val search: String = "",
    val photoFilter: Boolean = false,
    val results: List<Post> = emptyList(),
    val searchNext: Int? = null,
    val searching: Boolean = false,
    val editor: Editor? = null,
    val replies: List<Reply> = emptyList(),
    val repliesNext: Int? = null,
    val commentsPost: Post? = null,
    val commentsLoading: Boolean = false,
    val commentText: String = "",
    val commentEditing: Reply? = null,
    val jumpId: String? = null,
    val message: String? = null,
    val tab: FeedTab = FeedTab.THREADS,
    val replyEntries: List<ReplyEntry> = emptyList(),
    val startProfile: String? = null,
    val hasDraft: Boolean = false,
    val groupOffsets: Map<String, Int> = emptyMap(),
)

class LogViewModel(
    val repository: LogRepository,
    private val auth: AuthSession,
    private val store: PrivateStore,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {
    private val mutable = MutableStateFlow(UiState(signedIn = auth.owner != null))
    val state = mutable.asStateFlow()
    private var generation = 0
    private var searchJob: Job? = null
    private var searchVersion = 0
    private var feedJob: Job? = null
    private var draftJob: Job? = null
    private val draftLock = Mutex()
    private var commentId = UUID.randomUUID().toString()
    private var profileCreateId = UUID.randomUUID().toString()
    private var partialProfile: Profile? = null
    private var partialAvatar: Attachment? = null
    private var commentPayload: Triple<String, String, Int?>? = null

    private fun update(f: (UiState) -> UiState) {
        mutable.update(f)
    }

    init {
        if (auth.owner != null) refresh()
    }

    private fun fail(e: Throwable) {
        if (e is CancellationException) return
        update {
            it.copy(
                error =
                    if (e is ApiFailure) e.message
                    else e.message?.takeIf { text -> text.length < 200 } ?: "연결을 확인하고 다시 시도해주세요.",
                signedIn = if (e is ApiFailure && e.code == 401) false else it.signedIn,
            )
        }
    }

    fun dismissError() {
        update { it.copy(error = null) }
    }

    fun clearMessage() {
        update { it.copy(message = null) }
    }

    fun login(email: String, password: String) {
        if (state.value.busy) return
        update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            try {
                auth.signIn(email, password)
                repository.clearImages()
                update { UiState(signedIn = true) }
                refresh()
            } catch (e: Exception) {
                fail(e)
            } finally {
                update { it.copy(busy = false) }
            }
        }
    }

    fun logout() {
        if (state.value.busy || state.value.editor != null) return
        generation++
        update { it.copy(busy = true) }
        searchJob?.cancel()
        feedJob?.cancel()
        viewModelScope.launch {
            try {
                auth.signOut()
            } catch (_: Exception) {} finally {
                partialProfile = null
                partialAvatar = null
                profileCreateId = UUID.randomUUID().toString()
                commentPayload = null
                commentId = UUID.randomUUID().toString()
                repository.clearImages()
                update { UiState() }
            }
        }
    }

    fun refresh() {
        if (state.value.editor != null) return
        val token = ++generation
        feedJob?.cancel()
        searchJob?.cancel()
        update { it.copy(loading = true, error = null) }
        feedJob =
            viewModelScope.launch {
                try {
                    val w = repository.state()
                    if (token != generation || auth.owner != w.owner) return@launch
                    val before = state.value
                    val selection = store.read(selectionKey(w.owner))
                    fun valid(id: String?) = w.profiles.find { it.id == id }
                    val fixed = valid(selection?.optional("start"))
                    val p =
                        valid(before.profile?.id)
                            ?: fixed?.takeIf { before.workspace == null }
                            ?: valid(selection?.optional("last"))
                            ?: valid(w.active)
                            ?: w.profiles.firstOrNull()
                    rememberSelection(w.owner, fixed?.id, p?.id)
                    val f = p?.let { repository.timeline(it.id, before.tab) }
                    if (token != generation) return@launch
                    update {
                        it.copy(
                            workspace = w,
                            profile = p,
                            posts = f?.posts.orEmpty(),
                            next = f?.next,
                            stats = f?.stats ?: Stats(),
                            replyEntries = f?.replyEntries.orEmpty(),
                            groupOffsets = f?.groupOffsets.orEmpty(),
                            startProfile = fixed?.id,
                            hasDraft = p?.let { profile -> hasDraft(profile.id, false) } ?: false,
                            results = emptyList(),
                            searchNext = null,
                            searching = false,
                        )
                    }
                    if (state.value.search.isNotEmpty())
                        search(state.value.search, state.value.photoFilter)
                } catch (e: Exception) {
                    if (token == generation) fail(e)
                } finally {
                    if (token == generation) update { it.copy(loading = false) }
                }
            }
    }

    private fun selectionKey(owner: String) = "profile-selection/$owner"

    private fun rememberSelection(owner: String, start: String?, last: String?) {
        store.write(selectionKey(owner), obj("start" to start, "last" to last))
    }

    fun startWith(id: String?) {
        val s = state.value
        val w = s.workspace ?: return
        require(id == null || w.profiles.any { it.id == id })
        rememberSelection(w.owner, id, s.profile?.id)
        update { it.copy(startProfile = id) }
    }

    fun selectProfile(p: Profile) {
        if (state.value.busy || state.value.editor != null || p.id == state.value.profile?.id)
            return
        val s = state.value
        val w = s.workspace ?: return
        if (w.profiles.none { it.id == p.id }) return
        rememberSelection(w.owner, s.startProfile, p.id)
        generation++
        feedJob?.cancel()
        searchJob?.cancel()
        repository.clearImages()
        update {
            it.copy(
                profile = p,
                posts = emptyList(),
                results = emptyList(),
                stats = Stats(),
                next = null,
                searchNext = null,
                replyEntries = emptyList(),
                groupOffsets = emptyMap(),
                hasDraft = hasDraft(p.id, false),
                replies = emptyList(),
                commentsPost = null,
                commentText = "",
                commentEditing = null,
                repliesNext = null,
                commentsLoading = false,
                search = "",
                searching = false,
                photoFilter = false,
                jumpId = null,
            )
        }
        commentPayload = null
        commentId = UUID.randomUUID().toString()
        refresh()
    }

    fun tab(tab: FeedTab) {
        if (state.value.tab == tab) return
        update {
            it.copy(
                tab = tab,
                posts = emptyList(),
                replyEntries = emptyList(),
                groupOffsets = emptyMap(),
                next = null,
            )
        }
        refresh()
    }

    suspend fun webDraft(profile: String): ServerDraft = repository.draft(profile)

    fun useWebDraft(draft: ServerDraft) {
        val e = state.value.editor ?: return
        if (e.changed || e.pendingPayload != null || e.appendTo != null || e.revision != null)
            return
        edit {
            it.copy(
                text = draft.text,
                images = draft.images.map { id -> Attachment(id = id, ready = true) },
                parts = draft.parts,
            )
        }
    }

    fun moreThread(root: String) {
        val s = state.value
        val p = s.profile ?: return
        val offset = s.groupOffsets[root] ?: return
        if (s.loading) return
        val token = generation
        update { it.copy(loading = true) }
        feedJob =
            viewModelScope.launch {
                try {
                    val (parts, next) = repository.group(p.id, root, offset)
                    if (token != generation) return@launch
                    update {
                        val end = it.posts.indexOfLast { post -> post.rootId == root } + 1
                        it.copy(
                            posts =
                                (it.posts.take(end) + parts + it.posts.drop(end)).distinctBy(
                                    Post::id
                                ),
                            groupOffsets =
                                if (next == null) it.groupOffsets - root
                                else it.groupOffsets + (root to next),
                        )
                    }
                } catch (e: Exception) {
                    if (token == generation) fail(e)
                } finally {
                    if (token == generation) update { it.copy(loading = false) }
                }
            }
    }

    fun more() {
        val s = state.value
        val p = s.profile ?: return
        val offset = s.next ?: return
        if (s.loading) return
        val token = generation
        update { it.copy(loading = true) }
        feedJob =
            viewModelScope.launch {
                try {
                    val f = repository.timeline(p.id, s.tab, offset)
                    if (token == generation)
                        update {
                            it.copy(
                                posts = (it.posts + f.posts).distinctBy(Post::id),
                                next = f.next,
                                stats = f.stats,
                                replyEntries =
                                    (it.replyEntries + f.replyEntries).distinctBy { entry ->
                                        entry.reply.id
                                    },
                                groupOffsets = it.groupOffsets + f.groupOffsets,
                            )
                        }
                } catch (e: Exception) {
                    if (token == generation) fail(e)
                } finally {
                    if (token == generation) update { it.copy(loading = false) }
                }
            }
    }

    fun search(query: String, photos: Boolean = state.value.photoFilter, more: Boolean = false) {
        val request = ++searchVersion
        searchJob?.cancel()
        val p = state.value.profile ?: return
        val token = generation
        val offset = if (more) state.value.searchNext ?: return else 0
        update {
            it.copy(
                search = query.take(200),
                photoFilter = photos,
                searching = true,
                results = if (more) it.results else emptyList(),
                searchNext = if (more) it.searchNext else null,
            )
        }
        searchJob =
            viewModelScope.launch {
                try {
                    if (!more) delay(300)
                    val f = repository.feed(p.id, query.take(200), photos, offset)
                    if (token == generation && request == searchVersion)
                        update {
                            it.copy(
                                results =
                                    (if (more) it.results + f.posts else f.posts).distinctBy(
                                        Post::id
                                    ),
                                searchNext = f.next,
                            )
                        }
                } catch (e: Exception) {
                    if (token == generation && request == searchVersion) fail(e)
                } finally {
                    if (token == generation && request == searchVersion)
                        update { it.copy(searching = false) }
                }
            }
    }

    fun jump(post: Post) {
        update {
            it.copy(
                posts =
                    if (it.posts.any { p -> p.id == post.id }) it.posts
                    else (it.posts + post).sortedByDescending(Post::createdAt),
                jumpId = post.id,
            )
        }
    }

    fun jumped() {
        update { it.copy(jumpId = null) }
    }

    fun saveProfile(
        id: String?,
        name: String,
        handle: String,
        bio: String,
        avatar: String?,
        done: () -> Unit,
        photoUri: String? = null,
        expectedRevision: Int? = null,
    ) {
        if (state.value.busy) return
        val old = state.value.workspace?.profiles?.find { it.id == id }
        update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            try {
                val recovered = partialProfile?.takeIf { id == null || it.id == id }
                var saved =
                    recovered
                        ?: repository.profile(
                            id ?: profileCreateId,
                            name,
                            handle,
                            bio,
                            expectedRevision ?: old?.revision,
                            avatar,
                        )
                partialProfile = saved
                if (photoUri != null) {
                    val attachment =
                        partialAvatar?.takeIf { it.uri == photoUri } ?: Attachment(uri = photoUri)
                    partialAvatar = attachment
                    val imageId =
                        repository.upload(
                            saved.id,
                            attachment,
                            state.value.workspace?.maxBytes ?: 18L * 1024 * 1024,
                        ) {}
                    saved = repository.profile(saved.id, name, handle, bio, saved.revision, imageId)
                } else if (
                    recovered != null &&
                        (saved.name != name ||
                            saved.handle != handle ||
                            saved.bio != bio ||
                            saved.avatar != avatar)
                ) {
                    saved = repository.profile(saved.id, name, handle, bio, saved.revision, avatar)
                }
                partialProfile = null
                partialAvatar = null
                profileCreateId = UUID.randomUUID().toString()
                update {
                    it.copy(
                        profile =
                            if (old == null || it.profile?.id == saved.id) saved else it.profile,
                        workspace =
                            it.workspace?.let { w ->
                                w.copy(
                                    profiles =
                                        if (old == null) w.profiles + saved
                                        else
                                            w.profiles.map { p ->
                                                if (p.id == saved.id) saved else p
                                            }
                                )
                            },
                    )
                }
                done()
                refresh()
            } catch (e: Exception) {
                fail(e)
            } finally {
                update { it.copy(busy = false) }
            }
        }
    }

    fun resetProfileForm() {
        if (state.value.busy) return
        if (partialProfile != null) refresh()
        partialProfile = null
        partialAvatar = null
        profileCreateId = UUID.randomUUID().toString()
    }

    fun reorder(ids: List<String>, revision: Int, done: (Boolean) -> Unit) =
        changeWorkspace(done) { repository.order(ids, revision) }

    fun removeProfile(p: Profile) {
        if (hasDraft(p.id, true)) {
            update { it.copy(error = "이 프로필에 기기 임시저장 또는 전송 대기 기록이 있습니다.") }
            return
        }
        changeWorkspace({}) { repository.removeProfile(p) }
    }

    private fun changeWorkspace(done: (Boolean) -> Unit, change: suspend () -> Workspace) {
        if (state.value.busy) return
        update { it.copy(busy = true) }
        viewModelScope.launch {
            try {
                val w = change()
                update { it.copy(workspace = w) }
                done(true)
                refresh()
            } catch (e: Exception) {
                if (e is ApiFailure && e.code == 409) {
                    runCatching { repository.state() }
                        .onSuccess { latest -> update { it.copy(workspace = latest) } }
                }
                done(false)
                fail(e)
            } finally {
                update { it.copy(busy = false) }
            }
        }
    }

    fun flag(post: Post, action: String, value: Boolean) {
        val p = state.value.profile ?: return
        if (state.value.busy) return
        update { it.copy(busy = true) }
        viewModelScope.launch {
            try {
                repository.flag(p.id, post, action, value)
                refresh()
            } catch (e: Exception) {
                fail(e)
            } finally {
                update { it.copy(busy = false) }
            }
        }
    }

    private fun draftKey(profile: String, post: String? = null) =
        "draft/${auth.owner}/$profile/${post?:"new"}"

    private fun draftKey(editor: Editor) =
        draftKey(
            editor.profile,
            editor.appendTo?.let { "append/$it" } ?: editor.id.takeIf { editor.revision != null },
        )

    private fun hasDraft(profile: String, anyTarget: Boolean): Boolean {
        val key = draftKey(profile)
        val keys = if (anyTarget) store.names("draft/${auth.owner}/$profile/") + key else setOf(key)
        if (anyTarget && store.names("reply/${auth.owner}/$profile/").isNotEmpty()) return true
        return keys.any { name ->
            store.read(name)?.let { data ->
                runCatching { Editor.parse(data).let { it.changed || it.pendingPayload != null } }
                    .getOrDefault(true)
            } == true
        }
    }

    fun openEditor(post: Post? = null, appendTo: String? = null) {
        val p = state.value.profile ?: return
        if (state.value.editor != null) return
        val saved =
            store.read(draftKey(p.id, appendTo?.let { "append/$it" } ?: post?.id))?.let {
                runCatching { Editor.parse(it) }.getOrNull()
            }
        val editor =
            if (post != null)
                saved
                    ?: Editor(
                        p.id,
                        post.id,
                        post.revision,
                        post.text,
                        post.images.map { Attachment(id = it, ready = true, phase = "완료") },
                        post.text,
                        post.images,
                    )
            else saved ?: Editor(p.id, appendTo = appendTo)
        update { it.copy(editor = editor, error = null) }
    }

    fun parts(parts: List<String>) {
        if (state.value.editor?.pendingPayload == null)
            edit { it.copy(parts = parts.take(19).map { part -> part.take(50000) }) }
    }

    private fun edit(f: (Editor) -> Editor) {
        update { s -> s.editor?.let { s.copy(editor = f(it)) } ?: s }
        draftJob?.cancel()
        draftJob =
            viewModelScope.launch {
                delay(150)
                persistDraft()
            }
    }

    suspend fun persistDraft() {
        val editor = state.value.editor ?: return
        val key = draftKey(editor)
        withContext(io) {
            draftLock.withLock {
                state.value.editor
                    ?.takeIf { it.id == editor.id }
                    ?.let { store.write(key, it.json()) }
            }
        }
    }

    fun text(text: String) {
        if (state.value.editor?.pendingPayload == null) edit { it.copy(text = text.take(50000)) }
    }

    fun addPhotos(uris: List<String>) {
        addAttachments(uris.distinct().map { Attachment(uri = it) })
    }

    fun makePhotoSelection(selection: List<Attachment>) {
        val e = state.value.editor ?: return
        val w = state.value.workspace ?: return
        if (e.submitting || e.pendingPayload != null) return
        if (selection.size > w.maxImages) {
            update { it.copy(error = "사진은 최대 ${w.maxImages}장까지 첨부할 수 있습니다. 선택한 사진을 줄여주세요.") }
            return
        }
        edit { it.copy(images = selection) }
    }

    private fun addAttachments(attachments: List<Attachment>) {
        val e = state.value.editor ?: return
        val existing = e.images.mapNotNull { it.uri }.toSet()
        makePhotoSelection(e.images + attachments.filterNot { it.uri in existing })
    }

    private fun editAttachment(editorId: String, id: String, f: (Attachment) -> Attachment) {
        edit { e ->
            if (e.id != editorId) e
            else e.copy(images = e.images.map { if (it.id == id) f(it) else it })
        }
    }

    fun retry(id: String) {
        if (state.value.editor?.submitting == true) return
        edit { e ->
            e.copy(
                images =
                    e.images.map { if (it.id == id) it.copy(error = null, phase = "대기") else it }
            )
        }
    }

    fun removePhoto(id: String) {
        val e = state.value.editor ?: return
        if (e.submitting || e.pendingPayload != null) return
        edit { it.copy(images = it.images.filterNot { a -> a.id == id }) }
    }

    fun movePhoto(index: Int, delta: Int) {
        if (state.value.editor?.pendingPayload == null)
            edit { it.copy(images = it.images.move(index, delta)) }
    }

    fun closeEditor(discard: Boolean = false) {
        val e = state.value.editor ?: return
        if (e.submitting || (discard && e.pendingPayload != null)) return
        val key = draftKey(e)
        draftJob?.cancel()
        viewModelScope.launch {
            withContext(io) {
                draftLock.withLock {
                    store.write(
                        key,
                        if (discard || (!e.changed && e.pendingPayload == null)) null else e.json(),
                    )
                    update { it.copy(editor = null, hasDraft = hasDraft(e.profile, false)) }
                }
            }
        }
    }

    fun publish() {
        val e = state.value.editor ?: return
        if (!e.canSubmit) return
        val key = draftKey(e)
        val maxBytes = state.value.workspace?.maxBytes ?: return
        val owner = auth.owner ?: return
        val payload =
            e.pendingPayload
                ?: if (e.appendTo != null)
                    obj("requestId" to e.id, "parts" to (listOf(e.text) + e.parts)).toString()
                else
                    obj(
                            "id" to e.id,
                            "text" to e.text,
                            "images" to e.images.map { it.id },
                            "revision" to e.revision,
                        )
                        .apply {
                            if (e.parts.isNotEmpty()) {
                                put("parts", org.json.JSONArray(e.parts))
                                put("localDraft", true)
                            }
                        }
                        .toString()
        edit { it.copy(submitting = true, pendingPayload = payload) }
        viewModelScope.launch {
            try {
                persistDraft() // Stable ID and immutable retry payload survive process death before
                // send.
                for (photo in e.images.filterNot { it.ready }) {
                    try {
                        check(auth.owner == owner)
                        repository.upload(e.profile, photo, maxBytes) { phase ->
                            editAttachment(e.id, photo.id) { it.copy(phase = phase, error = null) }
                        }
                        editAttachment(e.id, photo.id) {
                            it.copy(ready = true, phase = "완료", error = null)
                        }
                        persistDraft()
                    } catch (ex: Exception) {
                        if (ex is CancellationException) throw ex
                        editAttachment(e.id, photo.id) { it.copy(phase = "실패", error = ex.message) }
                        edit { it.copy(submitting = false, pendingPayload = null) }
                        persistDraft()
                        fail(ex)
                        return@launch
                    }
                }
                check(auth.owner == owner)
                if (e.appendTo != null)
                    repository.append(e.profile, e.appendTo, JSONObject(payload))
                else repository.publish(e.profile, JSONObject(payload), e.revision != null)
                draftJob?.cancel()
                withContext(io) {
                    draftLock.withLock {
                        store.write(key, null)
                        update { it.copy(editor = null) }
                    }
                }
                update {
                    it.copy(
                        editor = null,
                        message = if (e.revision == null) "기록을 게시했습니다." else "기록을 수정했습니다.",
                    )
                }
                refresh()
            } catch (ex: Exception) {
                if (ex is CancellationException) throw ex
                edit {
                    it.copy(
                        submitting = false,
                        pendingPayload =
                            if (ex is ApiFailure && ex.code in listOf(400, 404, 409, 410, 413, 422))
                                null
                            else it.pendingPayload,
                        conflict = ex is ApiFailure && ex.code == 409,
                    )
                }
                fail(ex)
                persistDraft()
            }
        }
    }

    fun reloadEditor() {
        val e = state.value.editor ?: return
        if (e.revision == null || e.submitting) return
        viewModelScope.launch {
            try {
                val post = repository.post(e.profile, e.id)
                edit {
                    Editor(
                        e.profile,
                        post.id,
                        post.revision,
                        post.text,
                        post.images.map { Attachment(id = it, ready = true) },
                        post.text,
                        post.images,
                    )
                }
            } catch (ex: Exception) {
                fail(ex)
            }
        }
    }

    fun delete(post: Post) {
        val p = state.value.profile ?: return
        if (state.value.busy) return
        update { it.copy(busy = true) }
        viewModelScope.launch {
            try {
                repository.delete(p.id, post)
                update { it.copy(message = "기록을 삭제했습니다.") }
                refresh()
            } catch (e: Exception) {
                fail(e)
            } finally {
                update { it.copy(busy = false) }
            }
        }
    }

    fun comments(post: Post, more: Boolean = false) {
        val p = state.value.profile ?: return
        val token = generation
        val offset = if (more) state.value.repliesNext ?: return else 0
        if (state.value.commentsPost?.id != post.id) {
            val pending = store.read(replyKey(p.id, post.id))
            commentPayload =
                pending?.let {
                    Triple(
                        it.getString("id"),
                        it.getString("text"),
                        if (it.isNull("revision")) null else it.getInt("revision"),
                    )
                }
            commentId = commentPayload?.first ?: UUID.randomUUID().toString()
            update {
                it.copy(commentText = commentPayload?.second.orEmpty(), commentEditing = null)
            }
        }
        update {
            it.copy(
                commentsPost = post,
                replies = if (more) it.replies else emptyList(),
                commentsLoading = true,
            )
        }
        viewModelScope.launch {
            try {
                val (replies, next) = repository.replies(p.id, post.id, offset)
                if (token == generation && state.value.commentsPost?.id == post.id)
                    update {
                        it.copy(
                            replies =
                                if (more) (it.replies + replies).distinctBy(Reply::id) else replies,
                            repliesNext = next,
                        )
                    }
            } catch (e: Exception) {
                if (token == generation) fail(e)
            } finally {
                if (token == generation) update { it.copy(commentsLoading = false) }
            }
        }
    }

    fun closeComments() {
        if (state.value.busy) return
        update {
            it.copy(
                commentsPost = null,
                replies = emptyList(),
                commentText = "",
                commentEditing = null,
            )
        }
        commentId = UUID.randomUUID().toString()
        commentPayload = null
    }

    fun commentText(text: String) {
        if (commentPayload != null) return
        update { it.copy(commentText = text.take(3000)) }
    }

    fun editReply(reply: Reply?) {
        if (commentPayload != null) return
        update { it.copy(commentEditing = reply, commentText = reply?.text.orEmpty()) }
    }

    fun sendComment(delete: Reply? = null) {
        val s = state.value
        val p = s.profile ?: return
        val post = s.commentsPost ?: return
        if (
            s.busy ||
                (delete == null && s.commentText.isBlank()) ||
                (delete != null && commentPayload != null)
        )
            return
        val editing = delete ?: s.commentEditing
        val payload =
            commentPayload ?: Triple(editing?.id ?: commentId, s.commentText, editing?.revision)
        val key = replyKey(p.id, post.id)
        if (delete == null) commentPayload = payload
        update { it.copy(busy = true) }
        viewModelScope.launch {
            try {
                if (delete == null)
                    store.write(
                        key,
                        obj(
                            "id" to payload.first,
                            "text" to payload.second,
                            "revision" to payload.third,
                        ),
                    )
                repository.reply(
                    p.id,
                    post.id,
                    payload.first,
                    payload.second,
                    payload.third,
                    delete != null,
                )
                commentId = UUID.randomUUID().toString()
                commentPayload = null
                if (delete == null) store.write(key, null)
                update { it.copy(commentText = "", commentEditing = null) }
                refresh()
                comments(post)
            } catch (e: Exception) {
                if (delete == null && e is ApiFailure && e.code in listOf(400, 404, 409, 422)) {
                    commentPayload = null
                    store.write(key, null)
                }
                fail(e)
            } finally {
                update { it.copy(busy = false) }
            }
        }
    }

    private fun replyKey(profile: String, post: String) = "reply/${auth.owner}/$profile/$post"
}
