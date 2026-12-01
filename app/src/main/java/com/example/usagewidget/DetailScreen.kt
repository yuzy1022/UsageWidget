package com.example.usagewidget

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import com.example.usagewidget.widget.iconRes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

private enum class Preset(val label: String) {
    CYCLE("이번 주기"), PREV_CYCLE("지난 주기"), WEEK("최근 7일"), MONTH("최근 30일"), CUSTOM("직접 선택")
}

/** 기간제 요금제는 "요금제 기간"으로 부르고 "지난 주기"는 없음 */
private fun Preset.labelFor(plan: PlanSettings) =
    if (this == Preset.CYCLE && plan.planType == PlanType.FIXED) "요금제 기간" else label

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun DetailScreen(kind: UsageKind, state: ProfileState, profile: SimProfile, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    val today = LocalDate.now()
    val plan = profile.plan
    val cycle = remember(plan) { plan.period() }
    val presets = Preset.entries.filter { it != Preset.PREV_CYCLE || plan.planType == PlanType.MONTHLY }

    fun rangeOf(p: Preset, custom: DateRange?): DateRange = when (p) {
        Preset.CYCLE -> DateRange(cycle.start, minOf(today, cycle.end.minusDays(1)).let { if (it < cycle.start) cycle.start else it })
        Preset.PREV_CYCLE -> (plan.previousPeriod() ?: cycle).let { DateRange(it.start, it.end.minusDays(1)) }
        Preset.WEEK -> DateRange(today.minusDays(6), today)
        Preset.MONTH -> DateRange(today.minusDays(29), today)
        Preset.CUSTOM -> custom ?: DateRange(cycle.start, today)
    }

    var preset by remember { mutableStateOf(Preset.CYCLE) }
    var custom by remember { mutableStateOf<DateRange?>(null) }
    var showPicker by remember { mutableStateOf(false) }
    var tab by remember { mutableIntStateOf(0) }
    /** 일별 탭에서 누른 날짜 → 그날 앱별/상대별 시트 */
    var selectedDay by remember { mutableStateOf<LocalDate?>(null) }
    val range = rangeOf(preset, custom)

    val result by produceState<DetailResult?>(null, range, kind) {
        value = null
        value = withContext(Dispatchers.IO) { DetailRepository.load(context, kind, range, state, profile) }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("${kind.label} 상세")
                        Text(profile.label, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "뒤로")
                    }
                }
            )
        }
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            // 기간 선택: 칩이 화면 밖으로 숨지 않도록 줄바꿈
            FlowRow(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                presets.forEach { p ->
                    FilterChip(
                        selected = preset == p,
                        onClick = { if (p == Preset.CUSTOM) showPicker = true else preset = p },
                        label = { Text(p.labelFor(plan)) }
                    )
                }
            }

            // 기간·합계
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    // 기간 글자를 눌러도 달력이 열림
                    Row(
                        Modifier.clip(RoundedCornerShape(6.dp)).clickable { showPicker = true },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(range.label(), style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(4.dp))
                        Icon(Icons.Filled.DateRange, contentDescription = "기간 직접 선택",
                            Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                    }
                    Text(
                        if (kind == UsageKind.DATA) "모바일 데이터 사용"
                        else if (kind == UsageKind.CALL) "발신 통화" else "보낸 문자",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Text(result?.totalText ?: "", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            }

            val tabs = listOf(if (kind == UsageKind.DATA) "앱별" else "상대별", "일별")
            TabRow(selectedTabIndex = tab) {
                tabs.forEachIndexed { i, t -> Tab(selected = tab == i, onClick = { tab = i }, text = { Text(t) }) }
            }

            val r = result
            when {
                r == null -> Box(Modifier.fillMaxSize(), Alignment.Center) { CircularProgressIndicator() }
                r.error != null -> Box(Modifier.fillMaxSize().padding(24.dp), Alignment.Center) { Text(r.error) }
                else -> {
                    val list = if (tab == 0) r.byTarget else r.byDay
                    val max = list.maxOfOrNull { it.amount }?.takeIf { it > 0 } ?: 1.0
                    if (list.isEmpty() || list.all { it.amount == 0.0 } && tab == 0) {
                        Box(Modifier.fillMaxSize().padding(24.dp), Alignment.Center) {
                            Text("이 기간에는 사용 기록이 없어요", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    } else {
                        LazyColumn(contentPadding = PaddingValues(vertical = 8.dp)) {
                            items(list) { e ->
                                val day = e.date
                                EntryRow(
                                    e, (e.amount / max).toFloat(), kind, showIcon = tab == 0,
                                    onClick = if (tab == 1 && day != null && e.amount > 0) {
                                        { selectedDay = day }
                                    } else null
                                )
                            }
                            item {
                                Text(
                                    footnote(kind, tab),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(20.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    selectedDay?.let { day ->
        DayBreakdownSheet(kind, day, state, profile, onDismiss = { selectedDay = null })
    }

    if (showPicker) {
        RangePickerDialog(
            initial = custom ?: range,
            onDismiss = { showPicker = false },
            onConfirm = {
                custom = it
                preset = Preset.CUSTOM
                showPicker = false
            }
        )
    }
}

private fun footnote(kind: UsageKind, tab: Int): String = when (kind) {
    UsageKind.DATA -> if (tab == 0) "와이파이 사용량은 제외돼요. 휴대폰 기록이 남아 있는 기간까지만 조회돼요."
    else "날짜를 누르면 그날 앱별 사용량을 볼 수 있어요. 와이파이 사용량은 제외돼요."
    UsageKind.CALL -> if (tab == 0) "발신 통화만 집계해요. 통화 기록을 지우면 빠져요."
    else "날짜를 누르면 그날 상대별 통화를 볼 수 있어요."
    UsageKind.SMS -> if (tab == 0) "보낸 문자만 집계해요. 문자를 지우면 빠져요."
    else "날짜를 누르면 그날 상대별 문자를 볼 수 있어요."
}

@Composable
private fun EntryRow(
    e: DetailEntry, fraction: Float, kind: UsageKind, showIcon: Boolean, onClick: (() -> Unit)? = null,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(start = 20.dp, end = if (onClick != null) 8.dp else 20.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (showIcon) {
            LeadingIcon(e, kind)
            Spacer(Modifier.width(14.dp))
        }
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(e.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    e.subtitle?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                    }
                }
                Spacer(Modifier.width(8.dp))
                Text(e.amountText, fontWeight = FontWeight.SemiBold)
            }
            Spacer(Modifier.height(6.dp))
            Box(
                Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
            ) {
                if (fraction > 0f) {
                    Box(
                        Modifier.fillMaxWidth(fraction.coerceAtLeast(0.01f)).fillMaxHeight()
                            .clip(RoundedCornerShape(2.dp)).background(MaterialTheme.colorScheme.primary)
                    )
                }
            }
        }
        if (onClick != null) {
            Spacer(Modifier.width(4.dp))
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = "자세히",
                tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** 일별 목록에서 누른 하루의 앱별(데이터) / 상대별(통화·문자) 사용량 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DayBreakdownSheet(
    kind: UsageKind, day: LocalDate, state: ProfileState, profile: SimProfile, onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val result by produceState<DetailResult?>(null, kind, day) {
        value = withContext(Dispatchers.IO) {
            DetailRepository.load(context, kind, DateRange(day, day), state, profile)
        }
    }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(day.format(DetailRepository.dayFmt), style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold)
                    Text(if (kind == UsageKind.DATA) "앱별 사용량" else "상대별 사용량",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text(result?.totalText ?: "", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            }
            HorizontalDivider(Modifier.padding(top = 8.dp))
            val r = result
            when {
                r == null -> Box(Modifier.fillMaxWidth().height(160.dp), Alignment.Center) { CircularProgressIndicator() }
                r.error != null || r.byTarget.isEmpty() -> Box(Modifier.fillMaxWidth().height(120.dp), Alignment.Center) {
                    Text(r.error ?: "이 날은 사용 기록이 없어요", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                else -> {
                    val max = r.byTarget.maxOf { it.amount }.takeIf { it > 0 } ?: 1.0
                    LazyColumn(Modifier.heightIn(max = 480.dp), contentPadding = PaddingValues(vertical = 8.dp)) {
                        items(r.byTarget) { e -> EntryRow(e, (e.amount / max).toFloat(), kind, showIcon = true) }
                    }
                }
            }
        }
    }
}

@Composable
private fun LeadingIcon(e: DetailEntry, kind: UsageKind) {
    val context = LocalContext.current
    val bitmap by produceState<ImageBitmap?>(null, e.packageName) {
        val pkg = e.packageName ?: return@produceState
        value = withContext(Dispatchers.IO) {
            try {
                context.packageManager.getApplicationIcon(pkg).toBitmap(96, 96).asImageBitmap()
            } catch (_: Exception) {
                null
            }
        }
    }
    val b = bitmap
    if (b != null) {
        Image(b, contentDescription = null, modifier = Modifier.size(36.dp))
    } else {
        Box(
            Modifier.size(36.dp).clip(CircleShape).background(MaterialTheme.colorScheme.secondaryContainer),
            contentAlignment = Alignment.Center
        ) {
            // 이름 없는 번호·데이터는 아이콘, 연락처 이름은 첫 글자
            val initial = e.title.firstOrNull { !it.isWhitespace() }
            if (kind == UsageKind.DATA || initial == null || initial.isDigit() || initial == '+') {
                Icon(painterResource(kind.iconRes()), null, Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSecondaryContainer)
            } else {
                Text(
                    initial.toString(),
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RangePickerDialog(initial: DateRange, onDismiss: () -> Unit, onConfirm: (DateRange) -> Unit) {
    fun LocalDate.utc() = atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
    fun Long.date() = Instant.ofEpochMilli(this).atZone(ZoneOffset.UTC).toLocalDate()
    val todayEnd = LocalDate.now().plusDays(1).utc()

    val state = rememberDateRangePickerState(
        initialSelectedStartDateMillis = initial.start.utc(),
        initialSelectedEndDateMillis = initial.endInclusive.utc(),
        selectableDates = object : SelectableDates {
            override fun isSelectableDate(utcTimeMillis: Long) = utcTimeMillis < todayEnd
        }
    )
    DatePickerDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            val s = state.selectedStartDateMillis
            TextButton(
                enabled = s != null,
                onClick = {
                    val start = s!!.date()
                    val end = state.selectedEndDateMillis?.date() ?: start
                    onConfirm(DateRange(start, end))
                }
            ) { Text("확인") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("취소") } }
    ) {
        DateRangePicker(
            state = state,
            title = { Text("조회 기간 선택", Modifier.padding(start = 24.dp, top = 16.dp)) },
            showModeToggle = false,
            modifier = Modifier.weight(1f)
        )
    }
}
