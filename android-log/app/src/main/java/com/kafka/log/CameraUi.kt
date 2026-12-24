package com.kafka.log

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage
import coil.request.CachePolicy
import coil.request.ImageRequest
import java.time.LocalTime
import kotlinx.coroutines.CancellationException
import org.json.JSONArray

@Composable
fun AttachmentPreview(
    a: Attachment,
    profile: String,
    repo: LogRepository,
    modifier: Modifier,
    label: String,
) {
    val context = LocalContext.current
    when {
        a.uri != null ->
            AsyncImage(
                ImageRequest.Builder(context)
                    .data(Uri.parse(a.uri))
                    .diskCachePolicy(CachePolicy.DISABLED)
                    .memoryCachePolicy(CachePolicy.DISABLED)
                    .build(),
                label,
                modifier,
                contentScale = ContentScale.Crop,
            )
        a.ready -> PrivatePhoto(profile, a.id, repo, modifier, ContentScale.Crop, label)
        a.camera != null -> CameraThumbnail(a.camera, repo, modifier, label)
    }
}

@Composable
private fun CameraThumbnail(
    photo: CameraPhoto,
    repo: LogRepository,
    modifier: Modifier,
    label: String?,
) {
    var retry by remember(photo.key) { mutableIntStateOf(0) }
    var failed by remember(photo.key) { mutableStateOf(false) }
    val bytes by
        produceState<ByteArray?>(null, photo.key, retry) {
            value = null
            failed = false
            try {
                value = repo.thumbnail(photo)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                failed = true
            }
        }
    Box(modifier.background(Soft), contentAlignment = Alignment.Center) {
        bytes?.let {
            AsyncImage(
                ImageRequest.Builder(LocalContext.current)
                    .data(it)
                    .diskCachePolicy(CachePolicy.DISABLED)
                    .memoryCachePolicy(CachePolicy.DISABLED)
                    .build(),
                label,
                Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
        }
        if (failed) TextButton({ retry++ }) { Text("다시 보기", fontSize = 10.sp) }
        else if (bytes == null) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 1.dp)
    }
}

@Composable
internal fun CameraPicker(
    editor: Editor,
    vm: LogViewModel,
    firstPages: CameraPages,
    max: Int,
    dismiss: () -> Unit,
    apply: (List<Attachment>) -> Unit,
) {
    val context = LocalContext.current
    var source by rememberSaveable { mutableStateOf(CameraSource.DAILY) }
    var serialized by
        rememberSaveable(editor.id) {
            mutableStateOf(JSONArray(editor.images.map(Attachment::json)).toString())
        }
    val selection = remember(serialized) { JSONArray(serialized).mapObjects(Attachment::parse) }
    fun update(items: List<Attachment>) {
        serialized = JSONArray(items.map(Attachment::json)).toString()
    }
    var notice by remember { mutableStateOf<String?>(null) }
    val picker =
        rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(100)) {
            uris ->
            val existing = selection.mapNotNull { it.uri }.toSet()
            val newUris = uris.distinct().filterNot { it.toString() in existing }
            if (selection.size + newUris.size > max) notice = "최대 ${max}장까지 첨부할 수 있습니다."
            else {
                newUris.forEach {
                    runCatching {
                        context.contentResolver.takePersistableUriPermission(
                            it,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION,
                        )
                    }
                }
                update(selection + newUris.map { Attachment(uri = it.toString()) })
            }
        }
    val pages = remember(firstPages) { mutableStateMapOf<CameraSource, CameraPage>() }
    var nextRequest by remember(source) { mutableStateOf<String?>(null) }
    var attempt by remember(source) { mutableIntStateOf(0) }
    var failure by remember(source) { mutableStateOf<String?>(null) }
    var loading by remember(source) { mutableStateOf(false) }
    LaunchedEffect(firstPages, source, attempt) {
        if (attempt == 0 && pages[source] != null) return@LaunchedEffect
        loading = true
        failure = null
        try {
            val page = if (nextRequest == null) firstPages.first(source) else vm.repository.camera(source, nextRequest)
            val previous = if (nextRequest == null) emptyList() else pages[source]?.photos.orEmpty()
            pages[source] =
                page.copy(
                    photos =
                        (previous + page.photos)
                            .distinctBy(CameraPhoto::key)
                            .sortedWith(
                                compareByDescending<CameraPhoto> { it.date }
                                    .thenByDescending { it.time }
                            )
                )
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            failure =
                if ((e as? ApiFailure)?.code == 503) "카메라 연결을 사용할 수 없습니다." else "사진 목록을 불러오지 못했습니다."
        } finally {
            loading = false
        }
    }
    Dialog(
        dismiss,
        DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Column(
            Modifier.fillMaxSize()
                .background(Color.White)
                .safeDrawingPadding()
                .testTag("camera-picker")
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconTap(Icons.Outlined.Close, "사진 선택 취소", dismiss)
                Text("사진 추가", Modifier.weight(1f), fontWeight = FontWeight.Bold, fontSize = 17.sp)
                Text("${selection.size} / $max")
            }
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
            ) {
                CameraSource.entries.forEach { item ->
                    FilterChip(
                        source == item,
                        {
                            source = item
                            notice = null
                        },
                        { Text(item.label) },
                    )
                }
                TextButton(
                    {
                        picker.launch(
                            PickVisualMediaRequest(
                                ActivityResultContracts.PickVisualMedia.ImageOnly
                            )
                        )
                    },
                    enabled = selection.size < max,
                ) {
                    Text("기기 사진")
                }
            }
            val page = pages[source] ?: if (failure == null) firstPages.recent(source) else null
            key(source) {
                LazyVerticalGrid(
                    GridCells.Fixed(3),
                    Modifier.weight(1f).fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    page?.photos.orEmpty().groupBy(CameraPhoto::date).forEach { (date, photos) ->
                        item(span = { GridItemSpan(3) }) {
                            Text(
                                date,
                                Modifier.padding(vertical = 8.dp),
                                fontWeight = FontWeight.Bold,
                            )
                        }
                        items(photos, key = CameraPhoto::key) { photo ->
                            val index = selection.indexOfFirst { it.camera?.key == photo.key }
                            Column(
                                Modifier.clickable {
                                    notice = null
                                    if (index >= 0)
                                        update(selection.filterIndexed { n, _ -> n != index })
                                    else if (selection.size < max)
                                        update(selection + Attachment(camera = photo))
                                    else notice = "최대 ${max}장까지 첨부할 수 있습니다."
                                }
                            ) {
                                Box(Modifier.aspectRatio(1f).clip(RoundedCornerShape(8.dp))) {
                                    CameraThumbnail(
                                        photo,
                                        vm.repository,
                                        Modifier.fillMaxSize(),
                                        "사진 ${cameraTime(photo.time)}",
                                    )
                                    if (index >= 0)
                                        Text(
                                            "${index + 1}",
                                            Modifier.align(Alignment.TopEnd)
                                                .padding(6.dp)
                                                .background(Ink, RoundedCornerShape(10.dp))
                                                .padding(horizontal = 7.dp, vertical = 3.dp),
                                            color = Color.White,
                                        )
                                }
                                Text(
                                    cameraTime(photo.time),
                                    Modifier.padding(start = 3.dp),
                                    fontSize = 11.sp,
                                    color = Sub,
                                )
                            }
                        }
                    }
                    if (loading)
                        item(span = { GridItemSpan(3) }) {
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                        }
                    if (!loading && failure != null)
                        item(span = { GridItemSpan(3) }) {
                            Column {
                                Text(failure.orEmpty())
                                TextButton({ attempt++ }) { Text("다시 시도") }
                            }
                        }
                    if (!loading && failure == null && page?.photos?.isEmpty() == true)
                        item(span = { GridItemSpan(3) }) { Empty("첨부할 사진이 없어요", "") }
                    if (!loading && failure == null && page?.older != null)
                        item(span = { GridItemSpan(3) }) {
                            TextButton({
                                nextRequest = page.older
                                attempt++
                            }) {
                                Text("이전 사진 더 보기")
                            }
                        }
                }
            }
            notice?.let {
                Text(
                    it,
                    Modifier.padding(horizontal = 12.dp),
                    color = MaterialTheme.colorScheme.error,
                )
            }
            LazyRow(
                Modifier.fillMaxWidth(),
                contentPadding = PaddingValues(8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                itemsIndexed(selection, key = { _, a -> a.id }) { index, a ->
                    Box(Modifier.size(58.dp).clip(RoundedCornerShape(7.dp))) {
                        AttachmentPreview(
                            a,
                            editor.profile,
                            vm.repository,
                            Modifier.fillMaxSize(),
                            "선택 사진 ${index + 1}",
                        )
                        IconButton(
                            { update(selection.filterNot { it.id == a.id }) },
                            Modifier.align(Alignment.TopEnd)
                                .size(28.dp)
                                .background(Ink.copy(alpha = .8f)),
                        ) {
                            Glyph(Icons.Outlined.Close, "선택 사진 ${index + 1} 제거", tint = Color.White)
                        }
                    }
                }
            }
            Button(
                { apply(selection) },
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Text("사진 ${selection.size}장 적용")
            }
        }
    }
}

internal fun cameraTime(value: String): String =
    runCatching {
            val time = LocalTime.parse(value)
            val period = if (time.hour < 12) "오전" else "오후"
            val hour = (time.hour % 12).let { if (it == 0) 12 else it }
            "$period $hour:${time.minute.toString().padStart(2, '0')}"
        }
        .getOrDefault(value)
