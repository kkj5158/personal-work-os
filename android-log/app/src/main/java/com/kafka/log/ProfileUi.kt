package com.kafka.log

import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
fun ProfileManager(
    s: UiState,
    vm: LogViewModel,
    close: () -> Unit,
    start: () -> Unit,
    edit: (Profile?) -> Unit,
) {
    val workspace = s.workspace
    val profiles = workspace?.profiles.orEmpty()
    var draft by remember { mutableStateOf<List<String>?>(null) }
    var orderRevision by remember { mutableIntStateOf(0) }
    var remove by remember { mutableStateOf<Profile?>(null) }
    var menu by remember { mutableStateOf<String?>(null) }
    var conflict by remember { mutableStateOf(false) }
    val order =
        draft.orEmpty().mapNotNull { id -> profiles.find { it.id == id } } +
            profiles.filterNot { it.id in draft.orEmpty() }

    SheetTitle("프로필 관리", close)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        TextButton(start, enabled = !s.busy && draft == null) { Text("시작 프로필") }
        if (draft == null)
            TextButton(
                {
                    orderRevision = workspace?.orderRevision ?: 0
                    draft = profiles.map(Profile::id)
                },
                enabled = !s.busy && profiles.size > 1,
            ) {
                Text("순서 변경")
            }
        else
            TextButton(
                {
                    vm.reorder(order.map(Profile::id), orderRevision) { saved ->
                        conflict = !saved
                        if (saved) draft = null
                    }
                },
                enabled = !s.busy,
            ) {
                Text("완료")
            }
    }
    if (conflict && draft != null) {
        Text("현재 순서를 다시 불러왔습니다. 편집한 순서를 아래에 보관했습니다.")
        Row {
            TextButton(
                {
                    orderRevision = workspace?.orderRevision ?: orderRevision
                    conflict = false
                },
                enabled = !s.busy,
            ) {
                Text("편집한 순서로 다시 시도")
            }
            TextButton(
                {
                    draft = null
                    conflict = false
                },
                enabled = !s.busy,
            ) {
                Text("서버 순서 보기")
            }
        }
    }
    order.forEachIndexed { index, p ->
        key(p.id) {
            if (index == 0 || index == 5)
                Text(
                    if (index == 0) "상단 바로가기" else "나머지 프로필",
                    Modifier.padding(top = 14.dp, bottom = 6.dp),
                    fontWeight = FontWeight.Bold,
                )
            Row(
                Modifier.fillMaxWidth().height(62.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (draft != null) {
                    val move by rememberUpdatedState { delta: Int ->
                        val ids = order.map(Profile::id)
                        draft = ids.move(ids.indexOf(p.id), delta)
                    }
                    Box(
                        Modifier.size(40.dp).pointerInput(s.busy) {
                            if (!s.busy) {
                                var distance = 0f
                                detectDragGesturesAfterLongPress(
                                    onDragStart = { distance = 0f },
                                    onDrag = { change, amount ->
                                        change.consume()
                                        distance += amount.y
                                        val step = 62.dp.toPx() * .75f
                                        if (distance >= step) {
                                            move(1)
                                            distance -= step
                                        }
                                        if (distance <= -step) {
                                            move(-1)
                                            distance += step
                                        }
                                    },
                                )
                            }
                        },
                        contentAlignment = Alignment.Center,
                    ) {
                        Glyph(Icons.Outlined.DragHandle, "${p.name} 순서 이동")
                    }
                }
                Row(
                    Modifier.weight(1f)
                        .clickable(enabled = draft == null && !s.busy) {
                            vm.selectProfile(p)
                            close()
                        }
                        .padding(vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Avatar(p, vm.repository, 40)
                    Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                        Text(
                            p.name,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            "@${p.handle}",
                            color = Sub,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (p.id == s.profile?.id) Glyph(Icons.Outlined.Check, "선택됨", tint = Green)
                }
                if (draft != null) {
                    IconTap(
                        Icons.Outlined.KeyboardArrowUp,
                        "${p.name} 위로",
                        { draft = order.map(Profile::id).move(index, -1) },
                        index > 0 && !s.busy,
                    )
                    IconTap(
                        Icons.Outlined.KeyboardArrowDown,
                        "${p.name} 아래로",
                        { draft = order.map(Profile::id).move(index, 1) },
                        index < order.lastIndex && !s.busy,
                    )
                } else
                    Box {
                        IconTap(Icons.Outlined.MoreHoriz, "${p.name} 설정", { menu = p.id }, !s.busy)
                        DropdownMenu(menu == p.id, { menu = null }) {
                            DropdownMenuItem(
                                { Text("편집") },
                                {
                                    menu = null
                                    edit(p)
                                },
                            )
                            DropdownMenuItem(
                                { Text("삭제") },
                                {
                                    menu = null
                                    remove = p
                                },
                                enabled = profiles.size > 1,
                            )
                        }
                    }
            }
            HorizontalDivider(color = Line)
        }
    }
    if (draft == null) OutlineAction("새 프로필 추가", Modifier.padding(top = 12.dp)) { edit(null) }
    else
        TextButton(
            {
                draft = null
                conflict = false
            },
            enabled = !s.busy,
        ) {
            Text("정렬 취소")
        }
    remove?.let { p ->
        Confirm("${p.name} 프로필을 삭제할까요?", "기록이나 임시저장이 남아 있는 프로필은 유지됩니다.", { remove = null }) {
            vm.removeProfile(p)
            remove = null
        }
    }
}

@Composable
fun StartProfile(s: UiState, vm: LogViewModel, close: () -> Unit) {
    SheetTitle("시작 프로필", close)
    Text("앱을 새로 열 때 사용할 프로필을 고르세요.", Modifier.padding(bottom = 8.dp), color = Sub)
    ListItem(
        headlineContent = { Text("마지막 사용 프로필") },
        leadingContent = { RadioButton(s.startProfile == null, null) },
        modifier =
            Modifier.clickable {
                vm.startWith(null)
                close()
            },
    )
    s.workspace?.profiles.orEmpty().forEach { p ->
        ListItem(
            headlineContent = { Text(p.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            supportingContent = { Text("@${p.handle}") },
            leadingContent = { RadioButton(s.startProfile == p.id, null) },
            modifier =
                Modifier.clickable {
                    vm.startWith(p.id)
                    close()
                },
        )
    }
}
