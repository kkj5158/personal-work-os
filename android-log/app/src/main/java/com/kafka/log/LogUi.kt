@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.kafka.log

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.pager.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.compose.*
import coil.compose.AsyncImage
import coil.request.CachePolicy
import coil.request.ImageRequest
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.launch

val Ink = Color(0xff16191d)
val Sub = Color(0xff707783)
val Light = Color(0xff9da4ad)
val Line = Color(0xffe8eaee)
val Soft = Color(0xfff7f8fa)
val Green = Color(0xff728777)

@Composable
fun LogTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme =
            lightColorScheme(
                primary = Ink,
                onPrimary = Color.White,
                secondary = Green,
                background = Color.White,
                surface = Color.White,
                onSurface = Ink,
                surfaceContainer = Soft,
            ),
        typography =
            Typography(
                bodyMedium =
                    androidx.compose.ui.text.TextStyle(fontSize = 13.sp, lineHeight = 23.sp),
                bodySmall = androidx.compose.ui.text.TextStyle(fontSize = 12.sp, lineHeight = 20.sp),
            ),
        content = content,
    )
}

@Composable
fun Glyph(icon: ImageVector, label: String?, modifier: Modifier = Modifier, tint: Color = Sub) {
    Icon(icon, label, modifier.size(21.dp), tint = tint)
}

@Composable
fun IconTap(icon: ImageVector, label: String, onClick: () -> Unit, enabled: Boolean = true) {
    IconButton(onClick, enabled = enabled) { Glyph(icon, label) }
}

@Composable
fun Wordmark() {
    Row {
        Text("LOG", fontSize = 21.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = (-1).sp)
        Text(".", color = Green, fontSize = 22.sp, fontWeight = FontWeight.ExtraBold)
    }
}

@Composable
fun LogApp(vm: LogViewModel) {
    val s by vm.state.collectAsStateWithLifecycle()
    var sheet by rememberSaveable { mutableStateOf<String?>(null) }
    var delete by remember { mutableStateOf<Post?>(null) }
    var replyDelete by remember { mutableStateOf<Reply?>(null) }
    var viewer by remember { mutableStateOf<Pair<List<String>, Int>?>(null) }
    var editingProfile by remember { mutableStateOf<Profile?>(null) }
    val nav = rememberNavController()
    val route = nav.currentBackStackEntryAsState().value?.destination?.route ?: "feed"
    var mainTab by rememberSaveable { mutableStateOf(FeedTab.THREADS) }
    LaunchedEffect(s.profile?.id, s.signedIn) {
        viewer = null
        delete = null
        replyDelete = null
        if (!s.signedIn) sheet = null
    }
    fun feed(tab: FeedTab = mainTab) {
        vm.tab(tab)
        nav.navigate("feed") {
            popUpTo("feed")
            launchSingleTop = true
        }
    }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    LaunchedEffect(s.message) {
        s.message?.let {
            if (it == "기록을 게시했습니다." || it == "기록을 수정했습니다.") {
                feed()
            }
            snackbar.showSnackbar(it)
            vm.clearMessage()
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        if (s.signedIn && s.editor == null && s.commentsPost == null) vm.refresh()
    }
    if (!s.signedIn) {
        LoginScreen(s, vm::login)
    } else {
        Scaffold(
            containerColor = Color.White,
            snackbarHost = { SnackbarHost(snackbar) },
            topBar = {
                Column(Modifier.statusBarsPadding()) {
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 54.dp).padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Wordmark()
                        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.Center) {
                            s.workspace?.profiles?.take(5)?.forEach { p ->
                                val selected = p.id == s.profile?.id
                                Box(
                                    Modifier.size(40.dp)
                                        .semantics { contentDescription = "${p.name} 바로가기" }
                                        .selectable(selected) { vm.selectProfile(p) },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Box(
                                        Modifier.size(35.dp)
                                            .border(
                                                if (selected) 2.dp else 0.dp,
                                                if (selected) Ink else Color.Transparent,
                                                CircleShape,
                                            )
                                            .padding(3.dp)
                                    ) {
                                        Avatar(p, vm.repository, 29)
                                    }
                                }
                            }
                        }
                        IconTap(Icons.Outlined.Tune, "LOG 설정", { sheet = "settings" })
                    }
                    s.profile
                        ?.takeIf { selected ->
                            s.workspace?.profiles?.take(5)?.none { it.id == selected.id } == true
                        }
                        ?.let {
                            TextButton(
                                { sheet = "profiles" },
                                Modifier.align(Alignment.CenterHorizontally),
                            ) {
                                Text(
                                    "${it.name} · @${it.handle}",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    HorizontalDivider(color = Line.copy(alpha = .6f))
                }
            },
            bottomBar = {
                Column(Modifier.navigationBarsPadding()) {
                    HorizontalDivider(color = Line.copy(alpha = .6f))
                    Row(
                        Modifier.fillMaxWidth().height(66.dp).padding(horizontal = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceAround,
                    ) {
                        NavItem(
                            "피드",
                            Icons.Outlined.Home,
                            route == "feed" && s.tab != FeedTab.SAVED,
                            Modifier.weight(1f),
                        ) {
                            feed()
                        }
                        NavItem(
                            "검색",
                            Icons.Outlined.Search,
                            route == "search",
                            Modifier.weight(1f),
                        ) {
                            nav.navigate("search") { launchSingleTop = true }
                            vm.search(s.search)
                        }
                        FilledIconButton(
                            { vm.openEditor() },
                            Modifier.size(47.dp, 44.dp).testTag("compose"),
                            enabled = s.profile != null && !s.busy,
                            shape = RoundedCornerShape(16.dp),
                        ) {
                            Glyph(Icons.Outlined.Add, "새 기록", tint = Color.White)
                        }
                        NavItem(
                            "저장됨",
                            Icons.Outlined.BookmarkBorder,
                            route == "feed" && s.tab == FeedTab.SAVED,
                            Modifier.weight(1f),
                        ) {
                            feed(FeedTab.SAVED)
                        }
                        NavItem(
                            "프로필",
                            Icons.Outlined.PersonOutline,
                            sheet == "profiles",
                            Modifier.weight(1f),
                        ) {
                            sheet = "profiles"
                        }
                    }
                }
            },
        ) { padding ->
            Box(Modifier.padding(padding)) {
                NavHost(nav, startDestination = "feed") {
                    composable("feed") {
                        FeedScreen(
                            s,
                            vm,
                            {
                                sheet = "editProfile"
                                editingProfile = s.profile
                            },
                            { sheet = "profiles" },
                            { photos, i -> viewer = photos to i },
                            { tab ->
                                mainTab = tab
                                vm.tab(tab)
                            },
                            { delete = it },
                            {
                                sheet = "createProfile"
                                editingProfile = null
                            },
                        )
                    }
                    composable("search") {
                        SearchScreen(s, vm) {
                            if (s.tab != FeedTab.THREADS) {
                                mainTab = FeedTab.THREADS
                                vm.tab(FeedTab.THREADS)
                            }
                            vm.jump(it)
                            nav.popBackStack("feed", false)
                        }
                    }
                }
            }
        }
        s.editor?.let { Composer(it, s.profile, s.workspace, vm) }
        if (sheet != null && s.editor == null)
            ModalBottomSheet(
                onDismissRequest = {
                    if (!s.busy) {
                        vm.resetProfileForm()
                        sheet = null
                    }
                },
                containerColor = Color.White,
            ) {
                Column(
                    Modifier.fillMaxWidth()
                        .padding(horizontal = 20.dp)
                        .navigationBarsPadding()
                        .imePadding()
                        .verticalScroll(rememberScrollState())
                ) {
                    when (sheet) {
                        "profiles" ->
                            ProfileManager(
                                s,
                                vm,
                                { sheet = null },
                                { sheet = "start" },
                                { p ->
                                    vm.resetProfileForm()
                                    editingProfile = p
                                    sheet = if (p == null) "createProfile" else "editProfile"
                                },
                            )
                        "start" -> StartProfile(s, vm) { sheet = "profiles" }
                        "settings" -> {
                            SheetTitle("LOG 설정") { sheet = null }
                            ListItem(
                                headlineContent = { Text("프로필 관리") },
                                leadingContent = { Glyph(Icons.Outlined.Person, null) },
                                modifier = Modifier.clickable { sheet = "profiles" },
                            )
                            ListItem(
                                headlineContent = { Text("시작 프로필") },
                                supportingContent = {
                                    Text(
                                        s.workspace
                                            ?.profiles
                                            ?.find { it.id == s.startProfile }
                                            ?.name ?: "마지막 사용 프로필"
                                    )
                                },
                                modifier = Modifier.clickable { sheet = "start" },
                            )
                            ListItem(
                                headlineContent = { Text("보관한 글") },
                                modifier =
                                    Modifier.clickable {
                                        sheet = null
                                        feed(FeedTab.ARCHIVE)
                                    },
                            )
                            OutlineAction("로그아웃") {
                                sheet = null
                                vm.logout()
                            }
                        }
                        "editProfile",
                        "createProfile" ->
                            ProfileForm(
                                editingProfile,
                                s.busy,
                                vm,
                                {
                                    vm.resetProfileForm()
                                    sheet = null
                                },
                            )
                    }
                    Spacer(Modifier.height(28.dp))
                }
            }
        if (s.commentsPost != null && s.editor == null)
            ModalBottomSheet(onDismissRequest = vm::closeComments, containerColor = Color.White) {
                Column(
                    Modifier.fillMaxWidth()
                        .padding(horizontal = 20.dp)
                        .imePadding()
                        .navigationBarsPadding()
                ) {
                    SheetTitle("댓글") { vm.closeComments() }
                    Text(
                        s.commentsPost!!.text,
                        color = Sub,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                    HorizontalDivider(Modifier.padding(vertical = 12.dp), color = Line)
                    LazyColumn(Modifier.weight(1f, false).heightIn(max = 320.dp)) {
                        if (s.replies.isEmpty() && !s.commentsLoading)
                            item {
                                Text(
                                    "첫 댓글을 남겨보세요.",
                                    color = Light,
                                    modifier = Modifier.padding(vertical = 22.dp),
                                )
                            }
                        items(s.replies, key = { it.id }) { r ->
                            Column(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        s.profile?.name.orEmpty(),
                                        fontWeight = FontWeight.Bold,
                                        modifier = Modifier.weight(1f),
                                    )
                                    TextButton({ vm.editReply(r) }, enabled = !s.busy) {
                                        Text("수정", fontSize = 11.sp)
                                    }
                                    TextButton({ replyDelete = r }, enabled = !s.busy) {
                                        Text("삭제", fontSize = 11.sp)
                                    }
                                }
                                Text(r.text)
                                Text(timestamp(r.createdAt), fontSize = 10.sp, color = Light)
                                HorizontalDivider(
                                    Modifier.padding(top = 10.dp),
                                    color = Line.copy(alpha = .6f),
                                )
                            }
                        }
                        if (s.repliesNext != null)
                            item {
                                TextButton(
                                    { vm.comments(s.commentsPost!!, true) },
                                    enabled = !s.commentsLoading,
                                ) {
                                    Text("댓글 더 보기")
                                }
                            }
                    }
                    if (s.commentsLoading) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (s.commentEditing != null)
                        TextButton({ vm.editReply(null) }) { Text("댓글 수정 취소") }
                    OutlinedTextField(
                        s.commentText,
                        vm::commentText,
                        Modifier.fillMaxWidth().testTag("comment-input"),
                        placeholder = { Text("댓글 작성...") },
                        maxLines = 5,
                        enabled = !s.busy,
                        shape = RoundedCornerShape(10.dp),
                    )
                    Button(
                        { vm.sendComment() },
                        Modifier.fillMaxWidth().padding(vertical = 12.dp),
                        enabled = s.commentText.isNotBlank() && !s.busy,
                        shape = RoundedCornerShape(11.dp),
                    ) {
                        Text(if (s.commentEditing == null) "댓글 등록" else "댓글 저장")
                    }
                }
            }
        viewer?.let { (photos, index) ->
            s.profile?.let { p ->
                MediaViewer(photos, index, p.id, vm.repository) { viewer = null }
            }
        }
        delete?.let { post ->
            Confirm("이 기록을 삭제할까요?", "삭제한 기록은 되돌릴 수 없습니다.", { delete = null }) {
                vm.delete(post)
                delete = null
            }
        }
        replyDelete?.let { reply ->
            Confirm("댓글을 삭제할까요?", "삭제한 댓글은 되돌릴 수 없습니다.", { replyDelete = null }) {
                vm.sendComment(reply)
                replyDelete = null
            }
        }
    }
    s.error?.let { error ->
        AlertDialog(
            onDismissRequest = vm::dismissError,
            title = { Text("확인해주세요") },
            text = { Text(error) },
            confirmButton = { TextButton(vm::dismissError) { Text("확인") } },
        )
    }
}

@Composable
fun LoginScreen(s: UiState, login: (String, String) -> Unit) {
    var email by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    Column(
        Modifier.fillMaxSize()
            .background(Color.White)
            .safeDrawingPadding()
            .imePadding()
            .padding(28.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.Center,
    ) {
        Wordmark()
        Spacer(Modifier.height(28.dp))
        Text("나의 일상을 기록합니다.", fontSize = 24.sp, fontWeight = FontWeight.Bold)
        Text("기존 POS 계정으로 로그인하세요.", color = Sub, modifier = Modifier.padding(vertical = 16.dp))
        OutlinedTextField(
            email,
            { email = it },
            Modifier.fillMaxWidth().testTag("email"),
            label = { Text("이메일") },
            singleLine = true,
            keyboardOptions =
                androidx.compose.foundation.text.KeyboardOptions(
                    keyboardType = androidx.compose.ui.text.input.KeyboardType.Email
                ),
        )
        Spacer(Modifier.height(12.dp))
        OutlinedTextField(
            password,
            { password = it },
            Modifier.fillMaxWidth().testTag("password"),
            label = { Text("비밀번호") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
        )
        Button(
            {
                login(email, password)
                password = ""
            },
            Modifier.fillMaxWidth().padding(top = 20.dp).height(48.dp),
            enabled = !s.busy && email.isNotBlank() && password.isNotBlank(),
            shape = RoundedCornerShape(12.dp),
        ) {
            Text(if (s.busy) "로그인 중..." else "로그인")
        }
        Text(
            if (BuildConfig.DEBUG) "DEV · 테스트 계정 전용" else "POS와 같은 계정과 기록을 사용합니다.",
            fontSize = 11.sp,
            color = Light,
            modifier = Modifier.padding(top = 18.dp),
        )
    }
}

@Composable
fun NavItem(
    label: String,
    icon: ImageVector,
    selected: Boolean,
    modifier: Modifier,
    click: () -> Unit,
) {
    Column(
        modifier.height(56.dp).selectable(selected, role = Role.Tab, onClick = click),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Glyph(icon, null, tint = if (selected) Ink else Light)
        Spacer(Modifier.height(4.dp))
        Text(
            label,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            color = if (selected) Ink else Light,
        )
    }
}

@Composable
fun OutlineAction(text: String, modifier: Modifier = Modifier, click: () -> Unit) {
    OutlinedButton(
        click,
        modifier.fillMaxWidth().heightIn(min = 38.dp),
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, Line),
        contentPadding = PaddingValues(8.dp),
    ) {
        Text(text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
fun SheetTitle(title: String, close: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, fontWeight = FontWeight.Bold, fontSize = 17.sp, modifier = Modifier.weight(1f))
        TextButton(close) { Text("닫기", fontSize = 12.sp, color = Sub) }
    }
}

@Composable
fun Confirm(title: String, text: String, cancel: () -> Unit, confirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = cancel,
        title = { Text(title) },
        text = { Text(text) },
        confirmButton = { TextButton(confirm) { Text("삭제", color = Color(0xffa43c38)) } },
        dismissButton = { TextButton(cancel) { Text("취소") } },
    )
}

@Composable
fun Avatar(profile: Profile, repo: LogRepository, size: Int = 37) {
    Box(
        Modifier.size(size.dp)
            .clip(CircleShape)
            .background(Green.copy(alpha = .28f))
            .border(1.dp, Green.copy(alpha = .35f), CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            profile.name.take(1).uppercase(),
            fontWeight = FontWeight.Bold,
            fontSize = (size * .32).sp,
            color = Green,
        )
        profile.avatar?.let {
            PrivatePhoto(
                profile.id,
                it,
                repo,
                Modifier.fillMaxSize(),
                ContentScale.Crop,
                "${profile.name} 프로필 사진",
            )
        }
    }
}

@Composable
fun PrivatePhoto(
    profile: String,
    id: String,
    repo: LogRepository,
    modifier: Modifier = Modifier,
    scale: ContentScale = ContentScale.Fit,
    label: String = "기록에 첨부된 사진",
) {
    var failed by remember(profile, id) { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    val data by
        produceState<ByteArray?>(null, profile, id, retry) {
            failed = false
            value = null
            try {
                value = repo.image(profile, id)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                failed = true
            }
        }
    Box(modifier.background(Soft), contentAlignment = Alignment.Center) {
        data?.let { bytes ->
            AsyncImage(
                ImageRequest.Builder(LocalContext.current)
                    .data(bytes)
                    .diskCachePolicy(CachePolicy.DISABLED)
                    .memoryCachePolicy(CachePolicy.DISABLED)
                    .build(),
                label,
                Modifier.fillMaxSize(),
                contentScale = scale,
            )
        }
        if (failed) TextButton({ retry++ }) { Text("사진 다시 불러오기", fontSize = 11.sp) }
        else if (data == null) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 1.dp)
    }
}

@Composable
fun FeedScreen(
    s: UiState,
    vm: LogViewModel,
    editProfile: () -> Unit,
    manage: () -> Unit,
    viewer: (List<String>, Int) -> Unit,
    selectTab: (FeedTab) -> Unit,
    delete: (Post) -> Unit,
    createProfile: () -> Unit,
) {
    val tab = s.tab
    val list = rememberLazyListState()
    LaunchedEffect(s.profile?.id, tab) { list.scrollToItem(0) }
    LaunchedEffect(s.jumpId, s.posts) {
        val index = s.posts.indexOfFirst { it.id == s.jumpId }
        if (index >= 0) {
            list.animateScrollToItem(index + 2)
            vm.jumped()
        }
    }
    PullToRefreshBox(s.loading, { vm.refresh() }, Modifier.fillMaxSize()) {
        val p = s.profile
        if (p == null) {
            LazyColumn(Modifier.fillMaxSize()) {
                if (!s.loading)
                    item {
                        Empty("첫 프로필을 만들어보세요", "이름과 소개를 등록하면 기록을 시작할 수 있어요.")
                        Box(Modifier.padding(24.dp)) {
                            OutlineAction("프로필 추가", click = createProfile)
                        }
                    }
            }
        } else if (tab == FeedTab.MEDIA) {
            key(p.id) {
                val media =
                    s.posts.sortedByDescending(Post::createdAt).groupBy { logDate(it.createdAt) }
                val photos = media.values.flatten().flatMap { it.images }
                var start = 0
                LazyVerticalGrid(
                    GridCells.Fixed(3),
                    Modifier.fillMaxSize().testTag("media-grid"),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    item(span = { GridItemSpan(3) }) {
                        ProfileHeader(
                            p,
                            s.stats,
                            vm.repository,
                            editProfile,
                            manage,
                            tab,
                            selectTab,
                        )
                    }
                    if (media.isEmpty() && !s.loading)
                        item(span = { GridItemSpan(3) }) {
                            Empty("아직 사진 기록이 없어요", "사진을 첨부한 기록이 여기에 모여요.")
                        }
                    media.forEach { (date, posts) ->
                        item(span = { GridItemSpan(3) }) {
                            Text(
                                date,
                                Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                                fontWeight = FontWeight.Bold,
                            )
                        }
                        posts.forEach { post ->
                            val first = start
                            items(post.images.size, key = { "${post.id}/$it" }) { index ->
                                PrivatePhoto(
                                    p.id,
                                    post.images[index],
                                    vm.repository,
                                    Modifier.aspectRatio(1f).clickable {
                                        viewer(photos, first + index)
                                    },
                                    ContentScale.Crop,
                                    "사진 ${index+1} 확대",
                                )
                            }
                            start += post.images.size
                        }
                    }
                    if (s.next != null)
                        item(span = { GridItemSpan(3) }) {
                            TextButton(vm::more, enabled = !s.loading) { Text("미디어 더 보기") }
                        }
                }
            }
        } else {
            LazyColumn(Modifier.fillMaxSize().testTag("feed-list"), state = list) {
                item(key = "profile") {
                    ProfileHeader(p, s.stats, vm.repository, editProfile, manage, tab, selectTab)
                }
                if (tab == FeedTab.THREADS)
                    item(key = "quick") {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Avatar(p, vm.repository)
                            TextButton({ vm.openEditor() }, Modifier.weight(1f)) {
                                Text(
                                    if (s.hasDraft) "임시저장 이어 쓰기" else "어떤 순간을 남길까요?",
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                            IconTap(Icons.Outlined.Add, "빠른 기록", { vm.openEditor() })
                        }
                        HorizontalDivider(color = Line)
                    }
                if (tab == FeedTab.SAVED || tab == FeedTab.ARCHIVE)
                    item {
                        Text(
                            if (tab == FeedTab.SAVED) "저장됨" else "보관한 글",
                            Modifier.padding(16.dp),
                            fontWeight = FontWeight.Bold,
                        )
                    }
                if (tab == FeedTab.REPLIES) {
                    items(s.replyEntries, key = { it.reply.id }) { entry ->
                        Column(
                            Modifier.fillMaxWidth()
                                .clickable { vm.comments(entry.post) }
                                .padding(16.dp)
                        ) {
                            Text(entry.reply.text, fontWeight = FontWeight.SemiBold)
                            Text(
                                entry.post.text,
                                color = Sub,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(timestamp(entry.reply.createdAt), color = Light)
                        }
                        HorizontalDivider(color = Line)
                    }
                    if (s.replyEntries.isEmpty() && !s.loading)
                        item { Empty("아직 답글이 없어요", "이 프로필의 답글이 여기에 표시됩니다.") }
                } else {
                    if (s.posts.isEmpty() && !s.loading)
                        item {
                            Empty(
                                if (tab == FeedTab.THREADS) "첫 기록을 남겨보세요" else "기록이 없어요",
                                if (tab == FeedTab.THREADS) "짧은 생각과 사진부터 시작할 수 있어요." else "",
                            )
                        }
                    items(s.posts, key = { it.id }) { post ->
                        PostCard(
                            post,
                            p,
                            vm.repository,
                            { vm.openEditor(post) },
                            { vm.comments(post) },
                            { delete(post) },
                            { viewer(post.images, it) },
                            { action, value -> vm.flag(post, action, value) },
                            { vm.openEditor(appendTo = post.rootId ?: post.id) },
                        )
                        val root = post.rootId
                        if (
                            root != null &&
                                root in s.groupOffsets &&
                                s.posts.lastOrNull { it.rootId == root }?.id == post.id
                        ) {
                            TextButton({ vm.moreThread(root) }, enabled = !s.loading) {
                                Text("스레드 더 보기")
                            }
                        }
                    }
                }
                if (s.next != null)
                    item { TextButton(vm::more, enabled = !s.loading) { Text("기록 더 보기") } }
                item { Spacer(Modifier.height(16.dp)) }
            }
        }
    }
}

private fun logDate(millis: Long): String =
    DateTimeFormatter.ofPattern("M월 d일")
        .withZone(ZoneId.of("Asia/Seoul"))
        .format(Instant.ofEpochMilli(millis))

@Composable
fun ProfileHeader(
    p: Profile,
    stats: Stats,
    repo: LogRepository,
    edit: () -> Unit,
    manage: () -> Unit,
    tab: FeedTab,
    select: (FeedTab) -> Unit,
) {
    Column {
        Column(Modifier.fillMaxWidth().padding(start = 22.dp, end = 22.dp, top = 25.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        p.name,
                        fontSize = 26.sp,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = (-1).sp,
                    )
                    Text(
                        "@${p.handle}",
                        fontSize = 12.sp,
                        color = Sub,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                Avatar(p, repo, 70)
            }
            Text(
                p.bio,
                fontSize = 13.sp,
                lineHeight = 23.sp,
                modifier = Modifier.padding(top = 18.dp, bottom = 17.dp),
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Glyph(Icons.Outlined.Lock, null, Modifier.size(13.dp), Light)
                Spacer(Modifier.width(9.dp))
                Text(
                    "게시글 ${stats.posts} · 미디어 ${stats.media} · 답글 ${stats.replies}",
                    color = Sub,
                    fontSize = 12.sp,
                )
            }
            Row(Modifier.padding(top = 22.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.weight(1f)) { OutlineAction("프로필 편집", click = edit) }
                Box(Modifier.weight(1f)) { OutlineAction("프로필 전환", click = manage) }
            }
        }
        Row(Modifier.padding(top = 17.dp)) {
            listOf(FeedTab.THREADS to "스레드", FeedTab.REPLIES to "답글", FeedTab.MEDIA to "미디어")
                .forEach { (value, label) ->
                    Column(
                        Modifier.weight(1f).selectable(tab == value, role = Role.Tab) {
                            select(value)
                        },
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Box(Modifier.height(48.dp), contentAlignment = Alignment.Center) {
                            Text(
                                label,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (tab == value) Ink else Light,
                            )
                        }
                        HorizontalDivider(
                            thickness = if (tab == value) 2.dp else 1.dp,
                            color = if (tab == value) Ink else Line,
                        )
                    }
                }
        }
    }
}

@Composable
fun Empty(title: String, subtitle: String) {
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 30.dp, vertical = 50.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(title, fontWeight = FontWeight.Bold, fontSize = 14.sp)
        Text(subtitle, color = Light, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
    }
}

fun timestamp(millis: Long): String {
    val age = System.currentTimeMillis() - millis
    return if (age in 0..59999) "방금"
    else if (age in 60000..3599999) "${age/60000}분 전"
    else
        DateTimeFormatter.ofPattern("M월 d일 HH:mm")
            .withZone(ZoneId.of("Asia/Seoul"))
            .format(Instant.ofEpochMilli(millis))
}

@Composable
fun PostCard(
    post: Post,
    p: Profile,
    repo: LogRepository,
    edit: () -> Unit,
    comments: () -> Unit,
    delete: () -> Unit,
    viewer: (Int) -> Unit,
    flag: (String, Boolean) -> Unit,
    append: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().padding(start = 20.dp, end = 17.dp, top = 18.dp, bottom = 18.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Avatar(p, repo)
        Column(Modifier.weight(1f)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    p.name,
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    timestamp(post.createdAt),
                    fontSize = 11.sp,
                    color = Light,
                    modifier = Modifier.padding(start = 7.dp),
                )
                Box {
                    IconTap(Icons.Outlined.MoreHoriz, "게시물 메뉴", { menu = true })
                    DropdownMenu(menu, { menu = false }) {
                        DropdownMenuItem(
                            { Text(if (post.archived) "보관함에서 복원" else "보관") },
                            {
                                menu = false
                                flag("archived", !post.archived)
                            },
                        )
                        if (!post.archived)
                            DropdownMenuItem(
                                { Text("이어 쓰기") },
                                {
                                    menu = false
                                    append()
                                },
                            )
                        DropdownMenuItem(
                            { Text("수정") },
                            {
                                menu = false
                                edit()
                            },
                        )
                        DropdownMenuItem(
                            { Text("삭제") },
                            {
                                menu = false
                                delete()
                            },
                        )
                    }
                }
            }
            if (post.text.isNotEmpty())
                Text(
                    post.text,
                    fontSize = 13.sp,
                    lineHeight = 23.sp,
                    modifier = Modifier.padding(bottom = 10.dp),
                )
            if (post.images.isNotEmpty()) Gallery(post.images, p.id, repo, viewer)
            Row(
                Modifier.fillMaxWidth().padding(top = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                TextButton(
                    comments,
                    modifier = Modifier.testTag("comments-${post.id}"),
                    contentPadding = PaddingValues(0.dp),
                ) {
                    Glyph(Icons.Outlined.ChatBubbleOutline, null, Modifier.size(17.dp), Light)
                    Spacer(Modifier.width(5.dp))
                    Text("댓글 ${post.replyCount}개", fontSize = 11.sp, color = Light)
                }
                IconButton({ flag("liked", !post.liked) }) {
                    Glyph(
                        if (post.liked) Icons.Outlined.Favorite else Icons.Outlined.FavoriteBorder,
                        if (post.liked) "좋아요 취소" else "좋아요",
                        tint = if (post.liked) Color(0xffa43c38) else Sub,
                    )
                }
                IconButton({ flag("saved", !post.saved) }) {
                    Glyph(
                        if (post.saved) Icons.Outlined.Bookmark else Icons.Outlined.BookmarkBorder,
                        if (post.saved) "저장 해제" else "글 저장",
                    )
                }
                TextButton(
                    edit,
                    modifier = Modifier.testTag("edit-${post.id}"),
                    contentPadding = PaddingValues(0.dp),
                ) {
                    Glyph(Icons.Outlined.Edit, null, Modifier.size(17.dp), Light)
                    Spacer(Modifier.width(5.dp))
                    Text("수정", fontSize = 11.sp, color = Light)
                }
            }
        }
    }
    HorizontalDivider(color = Line.copy(alpha = .55f))
}

@Composable
fun Gallery(photos: List<String>, profile: String, repo: LogRepository, viewer: (Int) -> Unit) {
    val pager = rememberPagerState(pageCount = { photos.size })
    val scope = rememberCoroutineScope()
    Box(
        Modifier.fillMaxWidth()
            .height(216.dp)
            .clip(RoundedCornerShape(12.dp))
            .testTag("post-gallery")
    ) {
        HorizontalPager(pager, Modifier.fillMaxSize(), key = { photos[it] }) { i ->
            PrivatePhoto(
                profile,
                photos[i],
                repo,
                Modifier.fillMaxSize().clickable { viewer(i) },
                ContentScale.Fit,
                "첨부 사진 ${i+1}",
            )
        }
        if (photos.size > 1) {
            Text(
                "${pager.currentPage+1} / ${photos.size}",
                Modifier.align(Alignment.TopEnd)
                    .padding(10.dp)
                    .background(Ink.copy(alpha = .7f), CircleShape)
                    .padding(horizontal = 8.dp, vertical = 5.dp),
                color = Color.White,
                fontSize = 10.sp,
            )
            if (pager.currentPage > 0)
                Box(
                    Modifier.align(Alignment.CenterStart)
                        .background(Color.White.copy(alpha = .85f), CircleShape)
                ) {
                    IconTap(
                        Icons.Outlined.ChevronLeft,
                        "이전 사진",
                        { scope.launch { pager.animateScrollToPage(pager.currentPage - 1) } },
                    )
                }
            if (pager.currentPage < photos.lastIndex)
                Box(
                    Modifier.align(Alignment.CenterEnd)
                        .background(Color.White.copy(alpha = .85f), CircleShape)
                ) {
                    IconTap(
                        Icons.Outlined.ChevronRight,
                        "다음 사진",
                        { scope.launch { pager.animateScrollToPage(pager.currentPage + 1) } },
                    )
                }
        }
    }
}

@Composable
fun SearchScreen(s: UiState, vm: LogViewModel, jump: (Post) -> Unit) {
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
        item {
            Text(
                "내 기록 검색",
                fontSize = 23.sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = (-.9).sp,
                modifier = Modifier.padding(top = 21.dp, bottom = 18.dp),
            )
            OutlinedTextField(
                s.search,
                { vm.search(it) },
                Modifier.fillMaxWidth().testTag("search-input"),
                placeholder = { Text("어떤 기록을 찾고 계세요?", fontSize = 13.sp) },
                singleLine = true,
                leadingIcon = { Glyph(Icons.Outlined.Search, null) },
                trailingIcon = {
                    if (s.search.isNotEmpty())
                        IconTap(Icons.Outlined.Close, "검색어 지우기", { vm.search("") })
                },
                shape = RoundedCornerShape(11.dp),
                colors =
                    OutlinedTextFieldDefaults.colors(
                        unfocusedContainerColor = Soft,
                        focusedContainerColor = Soft,
                        unfocusedBorderColor = Color.Transparent,
                        focusedBorderColor = Line,
                    ),
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(7.dp),
                modifier = Modifier.padding(top = 6.dp),
            ) {
                FilterChip(
                    !s.photoFilter,
                    { vm.search(s.search, false) },
                    label = { Text("전체 기록", fontSize = 11.sp) },
                )
                FilterChip(
                    s.photoFilter,
                    { vm.search(s.search, true) },
                    label = { Text("사진 포함", fontSize = 11.sp) },
                )
            }
            if (s.searching) LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(
                if (s.search.isBlank()) "최근 기록" else "검색 결과",
                fontSize = 12.sp,
                color = Light,
                modifier = Modifier.padding(top = 12.dp, bottom = 8.dp),
            )
        }
        if (!s.searching && s.results.isEmpty())
            item { Empty("일치하는 기록이 없습니다", "다른 단어로 다시 검색해보세요.") }
        items(s.results, key = { it.id }) { post ->
            Row(
                Modifier.fillMaxWidth().clickable { jump(post) }.padding(vertical = 15.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "${s.profile?.name.orEmpty()} · ${timestamp(post.createdAt)}",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        post.text.replace('\n', ' '),
                        fontSize = 12.sp,
                        color = Sub,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                post.images.firstOrNull()?.let {
                    PrivatePhoto(
                        s.profile!!.id,
                        it,
                        vm.repository,
                        Modifier.padding(start = 8.dp).size(54.dp).clip(RoundedCornerShape(9.dp)),
                        ContentScale.Crop,
                    )
                }
            }
            HorizontalDivider(color = Line.copy(alpha = .55f))
        }
        if (s.searchNext != null)
            item {
                TextButton({ vm.search(s.search, more = true) }, enabled = !s.searching) {
                    Text("검색 결과 더 보기")
                }
            }
    }
}

@Composable
fun ProfileForm(p: Profile?, busy: Boolean, vm: LogViewModel, close: () -> Unit) {
    var name by rememberSaveable(p?.id) { mutableStateOf(p?.name.orEmpty()) }
    var handle by rememberSaveable(p?.id) { mutableStateOf(p?.handle.orEmpty()) }
    var bio by rememberSaveable(p?.id) { mutableStateOf(p?.bio.orEmpty()) }
    var avatar by rememberSaveable(p?.id) { mutableStateOf(p?.avatar) }
    var avatarUri by rememberSaveable(p?.id) { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    val picker =
        rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            uri?.let {
                runCatching {
                    context.contentResolver.takePersistableUriPermission(
                        it,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                }
                avatarUri = it.toString()
            }
        }
    SheetTitle(if (p == null) "새 프로필" else "프로필 편집") { if (!busy) close() }
    Row(Modifier.padding(bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        if (avatarUri != null) {
            AsyncImage(
                ImageRequest.Builder(context)
                    .data(Uri.parse(avatarUri))
                    .diskCachePolicy(CachePolicy.DISABLED)
                    .memoryCachePolicy(CachePolicy.DISABLED)
                    .build(),
                "프로필 사진 미리보기",
                Modifier.size(48.dp).clip(CircleShape),
                contentScale = ContentScale.Crop,
            )
        } else if (p != null) Avatar(p.copy(avatar = avatar), vm.repository, 48)
        TextButton(
            {
                picker.launch(
                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                )
            },
            enabled = !busy,
        ) {
            Text("사진 변경")
        }
        if (avatar != null || avatarUri != null)
            TextButton(
                {
                    avatar = null
                    avatarUri = null
                },
                enabled = !busy,
            ) {
                Text("기본 이미지")
            }
    }
    OutlinedTextField(
        name,
        { name = it.take(100) },
        Modifier.fillMaxWidth().testTag("profile-name"),
        label = { Text("표시 이름") },
        singleLine = true,
        enabled = !busy,
    )
    OutlinedTextField(
        handle,
        { handle = it.trimStart('@').take(32) },
        Modifier.fillMaxWidth().padding(top = 10.dp).testTag("profile-handle"),
        label = { Text("사용자 이름") },
        prefix = { Text("@") },
        singleLine = true,
        enabled = !busy,
        supportingText = { Text("문자·숫자·점·밑줄, 최대 32자") },
    )
    OutlinedTextField(
        bio,
        { bio = it.take(4000) },
        Modifier.fillMaxWidth().testTag("profile-bio"),
        label = { Text("소개") },
        minLines = 3,
        enabled = !busy,
    )
    Button(
        { vm.saveProfile(p?.id, name, handle, bio, avatar, close, avatarUri, p?.revision) },
        Modifier.fillMaxWidth().padding(top = 17.dp),
        enabled = !busy && name.isNotBlank() && handle.matches(Regex("[a-zA-Z0-9_.가-힣]{1,32}")),
        shape = RoundedCornerShape(11.dp),
    ) {
        Text(if (busy) "저장 중..." else if (p == null) "프로필 만들기" else "저장")
    }
}

@Composable
fun Composer(e: Editor, p: Profile?, w: Workspace?, vm: LogViewModel) {
    val scroll = rememberScrollState()
    var confirm by remember { mutableStateOf(false) }
    var reload by remember { mutableStateOf(false) }
    val cameraPages = key(e.id, e.profile, w?.owner) {
        val scope = rememberCoroutineScope()
        remember(scope) { CameraPages(scope, { vm.repository.camera(it) }) }
    }
    LaunchedEffect(cameraPages, w?.storage) { if (w?.storage == true) cameraPages.warm() }
    var camera by rememberSaveable(e.id) { mutableStateOf(false) }
    var web by remember { mutableStateOf<ServerDraft?>(null) }
    var webMessage by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val locked = e.submitting || e.pendingPayload != null
    fun close() {
        if (e.changed || e.pendingPayload != null) confirm = true else vm.closeEditor(true)
    }
    Dialog(
        onDismissRequest = { if (!e.submitting) close() },
        properties =
            DialogProperties(
                usePlatformDefaultWidth = false,
                decorFitsSystemWindows = false,
                dismissOnBackPress = false,
            ),
    ) {
        BackHandler { if (!e.submitting) close() }
        Column(
            Modifier.fillMaxSize()
                .background(Color.White)
                .safeDrawingPadding()
                .imePadding()
                .testTag("composer")
        ) {
            Row(
                Modifier.fillMaxWidth().height(60.dp).padding(horizontal = 20.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                TextButton(
                    { close() },
                    enabled = !e.submitting,
                    contentPadding = PaddingValues(0.dp),
                ) {
                    Text("취소", color = Sub, fontSize = 13.sp)
                }
                Text(
                    if (e.appendTo != null) "스레드 이어 쓰기"
                    else if (e.revision == null) "새 기록" else "기록 수정",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.ExtraBold,
                )
                Button(
                    vm::publish,
                    enabled = e.canSubmit,
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 7.dp),
                    shape = RoundedCornerShape(11.dp),
                    modifier = Modifier.testTag("publish"),
                ) {
                    Text(
                        if (e.submitting) "저장 중"
                        else if (e.pendingPayload != null) "재시도"
                        else if (e.revision == null) "게시" else "저장",
                        fontSize = 13.sp,
                    )
                }
            }
            HorizontalDivider(color = Line.copy(alpha = .6f))
            if (e.submitting) LinearProgressIndicator(Modifier.fillMaxWidth())
            Column(Modifier.weight(1f).verticalScroll(scroll).padding(20.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (p != null) Avatar(p, vm.repository, 42)
                    Column(Modifier.weight(1f)) {
                        Text(
                            p?.name.orEmpty(),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(top = 5.dp),
                        )
                        Text("@${p?.handle.orEmpty()} · 나만 보기", color = Sub, fontSize = 12.sp)
                        androidx.compose.foundation.text.BasicTextField(
                            e.text,
                            vm::text,
                            Modifier.fillMaxWidth()
                                .heightIn(min = 140.dp)
                                .padding(top = 14.dp, bottom = 20.dp)
                                .testTag("compose-text"),
                            enabled = !locked,
                            textStyle =
                                androidx.compose.ui.text.TextStyle(
                                    color = Ink,
                                    fontSize = 15.sp,
                                    lineHeight = 26.sp,
                                ),
                            decorationBox = { inner ->
                                Box {
                                    if (e.text.isEmpty())
                                        Text("오늘의 장면을 남겨보세요.", color = Light, fontSize = 15.sp)
                                    inner()
                                }
                            },
                        )
                        BoxWithConstraints(Modifier.fillMaxWidth()) {
                            val thumbnailSize = ((maxWidth - 14.dp) / 3).coerceAtMost(90.dp)
                            LazyRow(
                                horizontalArrangement = Arrangement.spacedBy(7.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                itemsIndexed(e.images, key = { _, a -> a.id }) { index, a ->
                                    Column(Modifier.width(thumbnailSize)) {
                                        Box(
                                            Modifier.size(thumbnailSize)
                                                .clip(RoundedCornerShape(11.dp))
                                                .background(Soft)
                                        ) {
                                            AttachmentPreview(
                                                a,
                                                e.profile,
                                                vm.repository,
                                                Modifier.fillMaxSize(),
                                                "선택 사진 ${index + 1}",
                                            )
                                            Text(
                                                "${index+1}",
                                                Modifier.align(Alignment.TopStart)
                                                    .padding(5.dp)
                                                    .background(
                                                        Ink.copy(alpha = .7f),
                                                        RoundedCornerShape(6.dp),
                                                    )
                                                    .padding(horizontal = 5.dp, vertical = 2.dp),
                                                color = Color.White,
                                                fontSize = 10.sp,
                                            )
                                            IconButton(
                                                { vm.removePhoto(a.id) },
                                                Modifier.align(Alignment.TopEnd)
                                                    .size(40.dp)
                                                    .background(Ink.copy(alpha = .6f), CircleShape),
                                                enabled = !locked,
                                            ) {
                                                Glyph(
                                                    Icons.Outlined.Close,
                                                    "사진 ${index+1} 삭제",
                                                    tint = Color.White,
                                                )
                                            }
                                            Row(
                                                Modifier.align(Alignment.BottomEnd)
                                                    .background(
                                                        Color.White.copy(alpha = .9f),
                                                        RoundedCornerShape(6.dp),
                                                    )
                                            ) {
                                                IconButton(
                                                    { vm.movePhoto(index, -1) },
                                                    Modifier.size(36.dp),
                                                    enabled = index > 0 && !locked,
                                                ) {
                                                    Glyph(
                                                        Icons.Outlined.ChevronLeft,
                                                        "사진 ${index+1} 왼쪽 이동",
                                                    )
                                                }
                                                IconButton(
                                                    { vm.movePhoto(index, 1) },
                                                    Modifier.size(36.dp),
                                                    enabled = index < e.images.lastIndex && !locked,
                                                ) {
                                                    Glyph(
                                                        Icons.Outlined.ChevronRight,
                                                        "사진 ${index+1} 오른쪽 이동",
                                                    )
                                                }
                                            }
                                        }
                                        Text(
                                            a.phase,
                                            fontSize = 10.sp,
                                            color =
                                                if (a.error == null) Sub
                                                else MaterialTheme.colorScheme.error,
                                            modifier = Modifier.padding(top = 4.dp),
                                        )
                                        if (a.error != null) {
                                            Text(
                                                a.error,
                                                fontSize = 10.sp,
                                                color = MaterialTheme.colorScheme.error,
                                                maxLines = 3,
                                            )
                                            TextButton({ vm.retry(a.id) }, enabled = !locked) {
                                                Text("다시 시도", fontSize = 11.sp)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        e.parts.forEachIndexed { index, text ->
                            OutlinedTextField(
                                text,
                                { value ->
                                    vm.parts(e.parts.toMutableList().apply { set(index, value) })
                                },
                                Modifier.fillMaxWidth()
                                    .padding(top = 6.dp)
                                    .testTag("thread-part-$index"),
                                enabled = !locked,
                                label = { Text("스레드 글 ${index + 2}") },
                                minLines = 2,
                                trailingIcon = {
                                    IconTap(
                                        Icons.Outlined.Close,
                                        "스레드 글 제거",
                                        {
                                            vm.parts(
                                                e.parts.toMutableList().apply { removeAt(index) }
                                            )
                                        },
                                        !locked,
                                    )
                                },
                            )
                        }
                        if (e.revision == null)
                            TextButton(
                                { vm.parts(e.parts + "") },
                                enabled = !locked && e.parts.size < 19,
                            ) {
                                Text("이어서 쓰기")
                            }
                        if (e.appendTo == null)
                            OutlinedButton(
                                { camera = true },
                                Modifier.padding(top = 10.dp).heightIn(min = 44.dp),
                                enabled = !locked && w?.storage == true,
                                shape = RoundedCornerShape(11.dp),
                                border = BorderStroke(1.dp, Line),
                            ) {
                                Glyph(Icons.Outlined.Image, null)
                                Spacer(Modifier.width(6.dp))
                                Text("사진 추가", fontSize = 12.sp)
                            }
                        if (e.revision == null && e.appendTo == null && !locked)
                            TextButton({
                                scope.launch {
                                    try {
                                        val remote = vm.webDraft(e.profile)
                                        if (remote.empty) webMessage = "웹 임시저장이 없습니다."
                                        else web = remote
                                    } catch (ex: Exception) {
                                        if (ex is kotlinx.coroutines.CancellationException) throw ex
                                        webMessage = "웹 임시저장을 확인하지 못했습니다."
                                    }
                                }
                            }) {
                                Text("웹 임시저장 보기")
                            }
                        webMessage?.let { Text(it, color = Sub) }
                        if (w?.storage == false)
                            Text(
                                "현재 사진 저장소를 사용할 수 없습니다. 글만 게시할 수 있어요.",
                                fontSize = 12.sp,
                                color = Sub,
                            )
                        if (e.pendingPayload != null && !e.submitting)
                            Text(
                                "서버 저장 여부를 확인하려면 재시도를 눌러주세요. 전송 내용은 안전하게 보관됩니다.",
                                fontSize = 12.sp,
                                color = Sub,
                                modifier = Modifier.padding(top = 10.dp),
                            )
                        if (e.conflict) {
                            Text(
                                "다른 기기에서 바뀐 기록입니다. 현재 입력을 복사하거나 최신 기록을 불러오세요.",
                                fontSize = 12.sp,
                                color = Sub,
                            )
                            Row {
                                val clipboard =
                                    androidx.compose.ui.platform.LocalClipboardManager.current
                                TextButton({
                                    clipboard.setText(
                                        androidx.compose.ui.text.AnnotatedString(e.text)
                                    )
                                }) {
                                    Text("입력 복사")
                                }
                                TextButton({ reload = true }) { Text("최신 기록 불러오기") }
                            }
                        }
                    }
                }
            }
            HorizontalDivider(color = Line.copy(alpha = .6f))
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("나만 보기", fontSize = 11.sp, color = Sub)
                Text("사진 ${e.images.size}장 / ${w?.maxImages?:20}", fontSize = 11.sp, color = Light)
            }
        }
        if (confirm)
            AlertDialog(
                onDismissRequest = { confirm = false },
                title = { Text("작성 중인 기록을 닫을까요?") },
                text = { Text("초안을 기기에 보관하거나 삭제할 수 있습니다.") },
                confirmButton = {
                    TextButton({
                        confirm = false
                        vm.closeEditor()
                    }) {
                        Text("임시저장")
                    }
                },
                dismissButton = {
                    Row {
                        TextButton({ confirm = false }) { Text("계속 작성") }
                        TextButton(
                            {
                                confirm = false
                                vm.closeEditor(true)
                            },
                            enabled = e.pendingPayload == null,
                        ) {
                            Text("버리기")
                        }
                    }
                },
            )
        if (camera && w != null)
            CameraPicker(e, vm, cameraPages, w.maxImages, { camera = false }) {
                vm.makePhotoSelection(it)
                camera = false
            }
        web?.let { remote ->
            AlertDialog(
                onDismissRequest = { web = null },
                title = { Text("웹 임시저장") },
                text = {
                    Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                        Text(
                            (listOf(remote.text) + remote.parts)
                                .filter(String::isNotBlank)
                                .joinToString("\n\n")
                        )
                        if (remote.images.isNotEmpty()) Text("사진 ${remote.images.size}장")
                        if (e.changed)
                            Text("현재 입력을 보관 중입니다. 빈 작성 화면에서 웹 임시저장을 불러올 수 있습니다.", color = Sub)
                    }
                },
                confirmButton = { TextButton({ web = null }) { Text("닫기") } },
                dismissButton =
                    if (!e.changed)
                        ({
                            TextButton({
                                vm.useWebDraft(remote)
                                web = null
                            }) {
                                Text("불러오기")
                            }
                        })
                    else null,
            )
        }
        if (reload)
            AlertDialog(
                onDismissRequest = { reload = false },
                title = { Text("최신 기록을 불러올까요?") },
                text = { Text("현재 수정 내용을 지우고 서버에 저장된 기록을 불러옵니다. 필요한 내용은 먼저 복사해주세요.") },
                confirmButton = {
                    TextButton({
                        reload = false
                        vm.reloadEditor()
                    }) {
                        Text("불러오기")
                    }
                },
                dismissButton = { TextButton({ reload = false }) { Text("취소") } },
            )
    }
}

@Composable
fun MediaViewer(
    photos: List<String>,
    initial: Int,
    profile: String,
    repo: LogRepository,
    close: () -> Unit,
) {
    val pager =
        rememberPagerState(
            initialPage = initial.coerceIn(0, photos.lastIndex),
            pageCount = { photos.size },
        )
    val scope = rememberCoroutineScope()
    Dialog(
        close,
        properties =
            DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        BackHandler(onBack = close)
        Column(
            Modifier.fillMaxSize()
                .background(Color.Black)
                .safeDrawingPadding()
                .testTag("media-viewer")
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                IconButton(close) { Glyph(Icons.Outlined.Close, "사진 닫기", tint = Color.White) }
                Text(
                    "${pager.currentPage+1} / ${photos.size}",
                    color = Color.White,
                    modifier = Modifier.weight(1f),
                    fontSize = 13.sp,
                )
            }
            HorizontalPager(pager, Modifier.weight(1f), key = { photos[it] }) { i ->
                PrivatePhoto(
                    profile,
                    photos[i],
                    repo,
                    Modifier.fillMaxSize(),
                    ContentScale.Fit,
                    "전체 크기 사진 ${i+1}",
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                IconButton(
                    { scope.launch { pager.animateScrollToPage(pager.currentPage - 1) } },
                    enabled = pager.currentPage > 0,
                ) {
                    Glyph(Icons.Outlined.ChevronLeft, "이전 사진", tint = Color.White)
                }
                IconButton(
                    { scope.launch { pager.animateScrollToPage(pager.currentPage + 1) } },
                    enabled = pager.currentPage < photos.lastIndex,
                ) {
                    Glyph(Icons.Outlined.ChevronRight, "다음 사진", tint = Color.White)
                }
            }
        }
    }
}
