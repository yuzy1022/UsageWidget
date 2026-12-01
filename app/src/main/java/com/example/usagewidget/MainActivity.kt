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
import java.time.ZoneId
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
    var settings by remember { mutableStateOf(PlanSettings.load(context)) }
    var detail by remember { mutableStateOf<UsageKind?>(null) }

    val d = detail
    if (d != null) {
        DetailScreen(d, settings, onBack = { detail = null })
    } else {
        MainScreen(
            settings = settings,
            onSettingsChange = { settings = it; PlanSettings.save(context, it) },
            onOpenDetail = { detail = it },
        )
    }
}

@Composable
private fun MainScreen(
    settings: PlanSettings,
    onSettingsChange: (PlanSettings) -> Unit,
    onOpenDetail: (UsageKind) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var summary by remember { mutableStateOf<UsageSummary?>(null) }
    var usageAccess by remember { mutableStateOf(UsageReader.hasUsageAccess(context)) }
    var callPerm by remember { mutableStateOf(UsageReader.hasCallLog(context)) }
    var smsPerm by remember { mutableStateOf(UsageReader.hasSms(context)) }
    var contactsPerm by remember { mutableStateOf(UsageReader.hasContacts(context)) }

    fun refresh(s: PlanSettings = settings) {
        usageAccess = UsageReader.hasUsageAccess(context)
        callPerm = UsageReader.hasCallLog(context)
        smsPerm = UsageReader.hasSms(context)
        contactsPerm = UsageReader.hasContacts(context)
        scope.launch {
            summary = withContext(Dispatchers.IO) { UsageSummary.from(UsageReader.read(context, s), s) }
            UsageWidget.refreshAll(context)
        }
    }

    fun update(s: PlanSettings) {
        onSettingsChange(s)
        refresh(s)
    }

    // 설정 화면에서 권한 허용 후 돌아오거나 상세 화면에서 돌아오면 다시 읽기
    LifecycleResumeEffect(Unit) {
        refresh()
        onPauseOrDispose { }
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
                                arrayOf(
                                    Manifest.permission.READ_CALL_LOG,
                                    Manifest.permission.READ_SMS,
                                    Manifest.permission.READ_CONTACTS,
                                )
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
        } else if (!contactsPerm) {
            OutlinedCard {
                Row(Modifier.padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text("상세 화면에 연락처 이름을 보려면 연락처 권한을 허용하세요",
                        Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = {
                        permLauncher.launch(arrayOf(Manifest.permission.READ_CONTACTS))
                    }) { Text("허용") }
                }
            }
        }

        // ── 현재 사용량 (누르면 상세) ──
        summary?.let { s ->
            Card {
                Column(Modifier.padding(vertical = 8.dp)) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("이번 달 (${s.periodText})", fontWeight = FontWeight.Bold)
                        Text("${s.updatedText} 기준", style = MaterialTheme.typography.bodySmall)
                    }
                    s.items.forEach { item ->
                        UsageRow(item, calibrated = isActive(settings, item.kind)) { onOpenDetail(item.kind) }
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

        PlanEditor(settings) { update(it) }

        CalibrationCard(settings) { update(it) }

        Text(
            "· 데이터는 휴대폰이 기록한 모바일 데이터 합계라서 통신사 집계와 약간 다를 수 있어요. 차이가 나면 '통신사 사용량으로 맞추기'를 쓰세요.\n" +
                "· 통화는 발신 통화만, 문자는 보낸 문자만 셉니다. 통화 기록이나 문자를 지우면 그만큼 빠져요.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/** 이번 주기에 유효한 보정값이 있는지 */
private fun isActive(settings: PlanSettings, kind: UsageKind): Boolean {
    val cycle = BillingCycle.current(settings.billingDay)
    return settings.calibration(kind)?.cycleStart == cycle.start.toString()
}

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
                    if (item.available) "${item.remaining} 남음" else item.remaining,
                    fontWeight = FontWeight.Bold,
                    color = if (item.low) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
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
                "사용 ${item.used} / ${item.quota}" + if (calibrated) " · 통신사 값 기준" else "",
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

@Composable
private fun PlanEditor(current: PlanSettings, onSave: (PlanSettings) -> Unit) {
    var data by remember(current) { mutableStateOf(trimNum(current.dataQuotaGb)) }
    var call by remember(current) { mutableStateOf(current.callQuotaMin.toString()) }
    var sms by remember(current) { mutableStateOf(current.smsQuota.toString()) }
    var day by remember(current) { mutableStateOf(current.billingDay.toString()) }
    var countMms by remember(current) { mutableStateOf(current.countMms) }

    Card {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("내 요금제", fontWeight = FontWeight.Bold)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                NumField("데이터 (GB)", data, Modifier.weight(1f), decimal = true) { data = it }
                NumField("통화 (분)", call, Modifier.weight(1f)) { call = it }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                NumField("문자 (건)", sms, Modifier.weight(1f)) { sms = it }
                NumField("초기화 날짜 (매월 일)", day, Modifier.weight(1f)) { day = it }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = countMms, onCheckedChange = { countMms = it })
                Text("장문·사진 문자(LMS/MMS)도 문자 건수에 포함")
            }
            Button(
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    onSave(
                        current.copy(
                            dataQuotaGb = data.toDoubleOrNull() ?: current.dataQuotaGb,
                            callQuotaMin = call.toIntOrNull() ?: current.callQuotaMin,
                            smsQuota = sms.toIntOrNull() ?: current.smsQuota,
                            billingDay = (day.toIntOrNull() ?: current.billingDay).coerceIn(1, 31),
                            countMms = countMms,
                        )
                    )
                }
            ) { Text("저장하고 위젯 갱신") }
        }
    }
}

/**
 * 통신사 앱에 보이는 "지금까지 사용량"을 입력하면 그 값을 기준으로 삼고,
 * 그 시점 이후 사용량만 휴대폰에서 세어 더한다.
 */
@Composable
private fun CalibrationCard(settings: PlanSettings, onChange: (PlanSettings) -> Unit) {
    var expanded by remember { mutableStateOf(UsageKind.entries.any { isActive(settings, it) }) }
    val cycle = BillingCycle.current(settings.billingDay)
    val timeFmt = DateTimeFormatter.ofPattern("M/d HH:mm")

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
                Icon(
                    Icons.AutoMirrored.Filled.KeyboardArrowRight, null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (expanded) {
                UsageKind.entries.forEach { kind ->
                    val cal = settings.calibration(kind)?.takeIf { it.cycleStart == cycle.start.toString() }
                    val unit = when (kind) { UsageKind.DATA -> "GB"; UsageKind.CALL -> "분"; UsageKind.SMS -> "건" }
                    var input by remember(kind) { mutableStateOf("") }

                    HorizontalDivider()
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(painterResource(kind.iconRes()), null, Modifier.size(20.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.width(10.dp))
                        NumField(
                            "${kind.label} 사용량 ($unit)", input, Modifier.weight(1f),
                            decimal = kind != UsageKind.SMS
                        ) { input = it }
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
                                onChange(
                                    settings.withCalibration(
                                        kind, Calibration(raw, System.currentTimeMillis(), cycle.start.toString())
                                    )
                                )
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
                            TextButton(onClick = { onChange(settings.withCalibration(kind, null)) }) {
                                Text("해제")
                            }
                        }
                    }
                }
                Text(
                    "다음 초기화 날짜가 되면 입력값은 자동으로 사라지고 처음부터 다시 셉니다.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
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
