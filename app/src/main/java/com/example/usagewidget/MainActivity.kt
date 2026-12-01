package com.example.usagewidget

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.example.usagewidget.widget.RefreshWorker
import com.example.usagewidget.widget.UsageWidget
import com.example.usagewidget.widget.UsageWidgetReceiver
import com.example.usagewidget.widget.iconRes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        RefreshWorker.schedule(this)
        setContent {
            val dark = isSystemInDarkTheme()
            val ctx = LocalContext.current
            val scheme = when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
                    if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
                dark -> darkColorScheme()
                else -> lightColorScheme()
            }
            MaterialTheme(colorScheme = scheme) {
                Surface(Modifier.fillMaxSize()) { App() }
            }
        }
    }
}

@Composable
private fun App() {
    val context = LocalContext.current
    var state by remember { mutableStateOf(ProfileStore.load(context)) }
    /** 화면에서 보고 있는 유심 (null = 지금 쓰는 유심) */
    var viewedId by remember { mutableStateOf<String?>(null) }
    var detail by remember { mutableStateOf<UsageKind?>(null) }
    val viewed = state.profile(viewedId) ?: state.active

    val d = detail
    if (d != null && viewed != null) {
        DetailScreen(d, state, viewed, onBack = { detail = null })
    } else {
        MainScreen(
            state = state,
            viewed = viewed,
            onStateChange = { state = it },
            onSelectProfile = { viewedId = it },
            onOpenDetail = { detail = it },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MainScreen(
    state: ProfileState,
    viewed: SimProfile?,
    onStateChange: (ProfileState) -> Unit,
    onSelectProfile: (String?) -> Unit,
    onOpenDetail: (UsageKind) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var summary by remember { mutableStateOf<UsageSummary?>(null) }
    var usageAccess by remember { mutableStateOf(UsageReader.hasUsageAccess(context)) }
    var callPerm by remember { mutableStateOf(UsageReader.hasCallLog(context)) }
    var smsPerm by remember { mutableStateOf(UsageReader.hasSms(context)) }
    var optionalMissing by remember { mutableStateOf(optionalPermissions(context).isNotEmpty()) }
    var tick by remember { mutableIntStateOf(0) }

    /** 유심 확인 → 상태 다시 읽기 → 위젯 갱신 */
    fun refresh() {
        usageAccess = UsageReader.hasUsageAccess(context)
        callPerm = UsageReader.hasCallLog(context)
        smsPerm = UsageReader.hasSms(context)
        optionalMissing = optionalPermissions(context).isNotEmpty()
        scope.launch {
            val st = withContext(Dispatchers.IO) {
                SimTracker.sync(context)
                ProfileStore.load(context)
            }
            onStateChange(st)
            tick++
            UsageWidget.refreshAll(context)
        }
    }

    fun saveProfile(p: SimProfile) {
        onStateChange(ProfileStore.update(context) { it.withProfile(p) })
        refresh()
    }

    // 보고 있는 유심의 사용량
    LaunchedEffect(viewed, tick) {
        summary = null
        val p = viewed ?: return@LaunchedEffect
        summary = withContext(Dispatchers.IO) { UsageSummary.from(UsageReader.read(context, state, p), p) }
    }

    LifecycleResumeEffect(Unit) {
        refresh()
        onPauseOrDispose { }
    }

    // 앱이 열려 있는 동안 유심이 바뀌면(백그라운드 감지) 화면도 바로 갱신
    DisposableEffect(Unit) {
        val prefs = context.getSharedPreferences("sim_profiles", android.content.Context.MODE_PRIVATE)
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            onStateChange(ProfileStore.load(context))
            tick++
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { refresh() }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .safeDrawingPadding()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text("내 사용량", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)

        // ── 권한 ──
        if (!usageAccess || !callPerm || !smsPerm) {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("권한이 필요해요", fontWeight = FontWeight.Bold)
                    if (!usageAccess) {
                        Text("데이터: 설정 > 사용 정보 접근 에서 '내 사용량'을 켜 주세요.")
                        Button(onClick = {
                            context.startActivity(
                                Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
                                    .setData(Uri.parse("package:${context.packageName}"))
                            )
                        }) { Text("사용 정보 접근 열기") }
                    }
                    if (!callPerm || !smsPerm) {
                        Text("통화 기록·문자 읽기 권한 (사용량 계산에만 쓰이고 외부로 전송되지 않아요)")
                        Button(onClick = {
                            permLauncher.launch(
                                arrayOf(Manifest.permission.READ_CALL_LOG, Manifest.permission.READ_SMS) +
                                    optionalPermissions(context)
                            )
                        }) { Text("통화·문자 권한 허용") }
                        TextButton(onClick = {
                            context.startActivity(
                                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                                    .setData(Uri.parse("package:${context.packageName}"))
                            )
                        }) { Text("허용 창이 안 뜨면: 앱 정보에서 직접 허용") }
                    }
                }
            }
        } else if (optionalMissing) {
            OutlinedCard {
                Row(
                    Modifier.padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "유심 이름·새 유심 알림·연락처 이름을 보려면 추가 권한을 허용하세요",
                        Modifier.weight(1f), style = MaterialTheme.typography.bodySmall
                    )
                    TextButton(onClick = { permLauncher.launch(optionalPermissions(context)) }) { Text("허용") }
                }
            }
        }

        // ── 유심 선택 (2개 이상일 때) ──
        if (state.profiles.size > 1) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                state.profiles.forEach { p ->
                    FilterChip(
                        selected = p.id == viewed?.id,
                        onClick = { onSelectProfile(if (p.id == state.activeId) null else p.id) },
                        label = { Text(if (p.id == state.activeId) "${p.label} · 사용 중" else p.label) }
                    )
                }
            }
        }

        if (viewed != null && !viewed.configured) {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("새 유심이 감지됐어요: ${viewed.label}", fontWeight = FontWeight.Bold)
                    Text(
                        "감지된 시점부터 이 유심 사용량을 따로 세고 있어요. 아래 '이 유심 요금제'에서 요금제를 입력하고 저장하세요. " +
                            "기존 유심 사용량에는 섞이지 않아요.",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        }

        // ── 현재 사용량 (누르면 상세) ──
        if (viewed != null) {
            Card {
                Column(Modifier.padding(vertical = 8.dp)) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(viewed.label, fontWeight = FontWeight.Bold)
                            val s = summary
                            Text(
                                when {
                                    s == null -> ""
                                    s.expired -> "${s.periodText} · 기간 만료"
                                    viewed.plan.planType == PlanType.FIXED -> "${s.periodText} (${viewed.plan.fixedDays}일)"
                                    else -> "이번 달 ${s.periodText}"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = if (s?.expired == true) MaterialTheme.colorScheme.error
                                else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            if (viewed.id == state.activeId) {
                                Text("사용 중", style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                            }
                            summary?.let { Text("${it.updatedText} 기준", style = MaterialTheme.typography.bodySmall) }
                        }
                    }
                    summary?.items?.forEach { item ->
                        UsageRow(item, calibrated = viewed.plan.activeCalibration(item.kind) != null) {
                            onOpenDetail(item.kind)
                        }
                    }
                }
            }
        }

        OutlinedButton(
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                scope.launch {
                    GlanceAppWidgetManager(context).requestPinGlanceAppWidget(UsageWidgetReceiver::class.java)
                }
            }
        ) { Text("홈 화면에 위젯 추가") }

        if (viewed != null) {
            PlanEditor(viewed) { saveProfile(it) }
            CalibrationCard(viewed) { saveProfile(it) }

            if (viewed.id != state.activeId) {
                var confirm by remember(viewed.id) { mutableStateOf(false) }
                TextButton(onClick = { confirm = true }, modifier = Modifier.fillMaxWidth()) {
                    Text("이 유심 프로필 삭제", color = MaterialTheme.colorScheme.error)
                }
                if (confirm) {
                    AlertDialog(
                        onDismissRequest = { confirm = false },
                        title = { Text("${viewed.label} 삭제") },
                        text = {
                            Text("이 유심의 요금제 설정이 지워져요. 이 유심을 쓰던 기간의 사용량은 다른 유심으로 넘어가지 않아요. " +
                                "같은 유심을 다시 끼우면 새 유심으로 감지돼요.")
                        },
                        confirmButton = {
                            TextButton(onClick = {
                                confirm = false
                                onStateChange(ProfileStore.update(context) { it.withoutProfile(viewed.id) })
                                onSelectProfile(null)
                                refresh()
                            }) { Text("삭제", color = MaterialTheme.colorScheme.error) }
                        },
                        dismissButton = { TextButton(onClick = { confirm = false }) { Text("취소") } }
                    )
                }
            }
        }

        Text(
            "· 유심을 바꾸면 자동으로 감지해 유심마다 따로 집계해요. 감지는 앱 실행·부팅·유심 변경·15분 갱신 때 이뤄져요.\n" +
                "· 데이터는 휴대폰이 기록한 모바일 데이터 합계라서 통신사 집계와 약간 다를 수 있어요. 차이가 나면 '통신사 사용량으로 맞추기'를 쓰세요.\n" +
                "· 통화는 발신 통화만, 문자는 보낸 문자만 셉니다. 통화 기록이나 문자를 지우면 그만큼 빠져요.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/** 없어도 동작하지만 있으면 좋은 권한: 유심 이름(전화), 새 유심 알림, 연락처 이름 */
private fun optionalPermissions(context: android.content.Context): Array<String> = buildList {
    add(Manifest.permission.READ_PHONE_STATE)
    add(Manifest.permission.READ_CONTACTS)
    if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
}.filter { context.checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED }.toTypedArray()

@Composable
private fun UsageRow(item: UsageItem, calibrated: Boolean, onClick: () -> Unit) {
    val barColor = if (item.low) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            painterResource(item.kind.iconRes()), contentDescription = item.label,
            modifier = Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(verticalAlignment = Alignment.Bottom) {
                Text(item.label, Modifier.weight(1f))
                Text(
                    when {
                        !item.available || item.noQuota -> item.remaining
                        else -> "${item.remaining} 남음"
                    },
                    fontWeight = FontWeight.Bold,
                    color = when {
                        item.noQuota -> MaterialTheme.colorScheme.onSurfaceVariant
                        item.low -> MaterialTheme.colorScheme.error
                        else -> MaterialTheme.colorScheme.onSurface
                    }
                )
            }
            LinearProgressIndicator(
                progress = { item.remainingFraction },
                modifier = Modifier.fillMaxWidth().height(8.dp),
                color = barColor,
                trackColor = MaterialTheme.colorScheme.surfaceVariant,
                drawStopIndicator = {},
            )
            Text(
                (if (item.noQuota) "요금제에 포함 안 됨" else "사용 ${item.used} / ${item.quota}") +
                    if (calibrated) " · 통신사 값 기준" else "",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Icon(
            Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = "상세 보기",
            tint = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PlanEditor(profile: SimProfile, onSave: (SimProfile) -> Unit) {
    val current = profile.plan
    var name by remember(profile) { mutableStateOf(profile.name) }
    var type by remember(profile) { mutableStateOf(current.planType) }
    var data by remember(profile) { mutableStateOf(trimNum(current.dataQuotaGb)) }
    var call by remember(profile) { mutableStateOf(current.callQuotaMin.toString()) }
    var sms by remember(profile) { mutableStateOf(current.smsQuota.toString()) }
    var day by remember(profile) { mutableStateOf(current.billingDay.toString()) }
    var start by remember(profile) { mutableStateOf(current.fixedStart ?: LocalDate.now()) }
    var days by remember(profile) { mutableStateOf(current.fixedDays.toString()) }
    var countMms by remember(profile) { mutableStateOf(current.countMms) }
    var pickStart by remember { mutableStateOf(false) }

    Card {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("이 유심 요금제", fontWeight = FontWeight.Bold)
            OutlinedTextField(
                value = name, onValueChange = { name = it }, label = { Text("유심 이름") },
                singleLine = true, modifier = Modifier.fillMaxWidth()
            )
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                SegmentedButton(
                    selected = type == PlanType.MONTHLY, onClick = { type = PlanType.MONTHLY },
                    shape = SegmentedButtonDefaults.itemShape(0, 2)
                ) { Text("매월 초기화") }
                SegmentedButton(
                    selected = type == PlanType.FIXED, onClick = { type = PlanType.FIXED },
                    shape = SegmentedButtonDefaults.itemShape(1, 2)
                ) { Text("기간제 (여행 유심)") }
            }
            if (type == PlanType.MONTHLY) {
                NumField("초기화 날짜 (매월 일)", day, Modifier.fillMaxWidth()) { day = it }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(onClick = { pickStart = true }, modifier = Modifier.weight(1f)) {
                        Text("시작일 ${start.format(DateTimeFormatter.ofPattern("yyyy.M.d"))}")
                    }
                    NumField("기간 (일)", days, Modifier.weight(1f)) { days = it }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                NumField("데이터 (GB)", data, Modifier.weight(1f), decimal = true) { data = it }
                NumField("통화 (분)", call, Modifier.weight(1f)) { call = it }
                NumField("문자 (건)", sms, Modifier.weight(1f)) { sms = it }
            }
            Text(
                "0을 넣으면 '요금제에 포함 안 됨'으로 사용량만 보여줘요 (데이터 전용 유심 등).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = countMms, onCheckedChange = { countMms = it })
                Text("장문·사진 문자(LMS/MMS)도 문자 건수에 포함")
            }
            Button(
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    val newName = name.trim().ifEmpty { profile.name }
                    onSave(
                        profile.copy(
                            name = newName,
                            nameEdited = profile.nameEdited || newName != profile.name,
                            configured = true,
                            plan = current.copy(
                                planType = type,
                                dataQuotaGb = data.toDoubleOrNull() ?: current.dataQuotaGb,
                                callQuotaMin = call.toIntOrNull() ?: current.callQuotaMin,
                                smsQuota = sms.toIntOrNull() ?: current.smsQuota,
                                billingDay = (day.toIntOrNull() ?: current.billingDay).coerceIn(1, 31),
                                fixedStart = start,
                                fixedDays = (days.toIntOrNull() ?: current.fixedDays).coerceIn(1, 366),
                                countMms = countMms,
                            ),
                        )
                    )
                }
            ) { Text("저장하고 위젯 갱신") }
        }
    }

    if (pickStart) {
        val pickerState = rememberDatePickerState(
            initialSelectedDateMillis = start.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        )
        DatePickerDialog(
            onDismissRequest = { pickStart = false },
            confirmButton = {
                TextButton(onClick = {
                    pickerState.selectedDateMillis?.let {
                        start = Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate()
                    }
                    pickStart = false
                }) { Text("확인") }
            },
            dismissButton = { TextButton(onClick = { pickStart = false }) { Text("취소") } }
        ) { DatePicker(state = pickerState, showModeToggle = false) }
    }
}

/**
 * 통신사 앱에 보이는 "지금까지 사용량"을 입력하면 그 값을 기준으로 삼고,
 * 그 시점 이후 사용량만 휴대폰에서 세어 더한다. "지금부터 새로 측정"은 세 항목을 모두 0으로 맞추는 것.
 */
@Composable
private fun CalibrationCard(profile: SimProfile, onChange: (SimProfile) -> Unit) {
    val plan = profile.plan
    var expanded by remember { mutableStateOf(UsageKind.entries.any { plan.activeCalibration(it) != null }) }
    var confirmReset by remember { mutableStateOf(false) }
    val period = plan.period()
    val timeFmt = DateTimeFormatter.ofPattern("M/d HH:mm")

    fun withCal(p: PlanSettings, kind: UsageKind, v: Double?) =
        p.withCalibration(kind, v?.let { Calibration(it, System.currentTimeMillis(), period.start.toString()) })

    Card {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("통신사 사용량으로 맞추기", fontWeight = FontWeight.Bold)
                    Text(
                        "통신사 앱에 표시된 사용량을 입력하면 그 시점부터 다시 자동으로 집계해요",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (expanded) {
                UsageKind.entries.forEach { kind ->
                    val cal = plan.activeCalibration(kind)
                    val unit = when (kind) { UsageKind.DATA -> "GB"; UsageKind.CALL -> "분"; UsageKind.SMS -> "건" }
                    var input by remember(kind, profile.id) { mutableStateOf("") }

                    HorizontalDivider()
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(painterResource(kind.iconRes()), null, Modifier.size(20.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.width(10.dp))
                        NumField("${kind.label} 사용량 ($unit)", input, Modifier.weight(1f),
                            decimal = kind != UsageKind.SMS) { input = it }
                        Spacer(Modifier.width(8.dp))
                        Button(
                            enabled = input.toDoubleOrNull() != null,
                            onClick = {
                                val v = input.toDouble()
                                val raw = when (kind) {
                                    UsageKind.DATA -> v * UsageSummary.GB
                                    UsageKind.CALL -> v * 60
                                    UsageKind.SMS -> v
                                }
                                onChange(profile.copy(plan = withCal(plan, kind, raw)))
                                input = ""
                            }
                        ) { Text("설정") }
                    }
                    if (cal != null) {
                        val at = Instant.ofEpochMilli(cal.at).atZone(ZoneId.systemDefault()).format(timeFmt)
                        val shown = when (kind) {
                            UsageKind.DATA -> UsageSummary.formatBytes(cal.value)
                            UsageKind.CALL -> UsageSummary.formatDuration(cal.value.toLong())
                            UsageKind.SMS -> "${cal.value.toLong()}건"
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "$at 에 $shown 으로 맞춤 · 이후는 자동 집계",
                                Modifier.weight(1f),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                            TextButton(onClick = { onChange(profile.copy(plan = plan.withCalibration(kind, null))) }) {
                                Text("해제")
                            }
                        }
                    }
                }
                HorizontalDivider()
                OutlinedButton(onClick = { confirmReset = true }, modifier = Modifier.fillMaxWidth()) {
                    Text("지금부터 새로 측정 (세 항목 모두 0부터)")
                }
                Text(
                    "다음 초기화 날짜(기간제는 기간 종료)가 되면 입력값은 자동으로 사라지고 처음부터 다시 셉니다.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }

    if (confirmReset) {
        AlertDialog(
            onDismissRequest = { confirmReset = false },
            title = { Text("지금부터 새로 측정") },
            text = { Text("${profile.label}의 데이터·통화·문자 사용량을 지금 시점부터 0으로 다시 셉니다.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmReset = false
                    var p = plan
                    UsageKind.entries.forEach { p = withCal(p, it, 0.0) }
                    onChange(profile.copy(plan = p))
                }) { Text("새로 측정") }
            },
            dismissButton = { TextButton(onClick = { confirmReset = false }) { Text("취소") } }
        )
    }
}

@Composable
private fun NumField(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    decimal: Boolean = false,
    onChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = { v ->
            val ok = v.isEmpty() || (if (decimal) v.toDoubleOrNull() != null else v.toIntOrNull() != null)
            if (ok) onChange(v)
        },
        label = { Text(label, maxLines = 1) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = if (decimal) KeyboardType.Decimal else KeyboardType.Number),
        modifier = modifier,
    )
}

private fun trimNum(v: Double): String = if (v % 1.0 == 0.0) v.toLong().toString() else v.toString()
