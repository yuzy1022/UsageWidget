package com.example.usagewidget.widget

import android.content.Context
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.ColorFilter
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalSize
import androidx.glance.action.actionStartActivity
import androidx.glance.action.ActionParameters
import androidx.glance.action.clickable
import androidx.glance.appwidget.CircularProgressIndicator
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.state.updateAppWidgetState
import androidx.glance.currentState
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.background
import androidx.glance.layout.*
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextAlign
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import com.example.usagewidget.MainActivity
import com.example.usagewidget.PlanSettings
import com.example.usagewidget.ProfileStore
import com.example.usagewidget.SimProfile
import com.example.usagewidget.SimTracker
import com.example.usagewidget.UsageSnapshot
import com.example.usagewidget.R
import com.example.usagewidget.UsageItem
import com.example.usagewidget.UsageKind
import com.example.usagewidget.UsageReader
import com.example.usagewidget.UsageSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

class UsageWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = UsageWidget()

    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        RefreshWorker.schedule(context)
    }
}

/** 위젯의 새로고침 버튼 */
class RefreshAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        UsageWidget.refresh(context, glanceId)
    }
}

/** 흰 배경 위젯 고정 색상 */
private object WidgetColors {
    val text = ColorProvider(Color(0xFF1C1B1F))
    val subText = ColorProvider(Color(0xFF74747C))
    val icon = ColorProvider(Color(0xFF5F5F68))
    val iconDim = ColorProvider(Color(0xFFC8C8CE))
    val warn = ColorProvider(Color(0xFFD93025))
}

fun UsageKind.iconRes(): Int = when (this) {
    UsageKind.DATA -> R.drawable.ic_data
    UsageKind.CALL -> R.drawable.ic_call
    UsageKind.SMS -> R.drawable.ic_sms
}

/**
 * 크기별 레이아웃
 *  - 1칸 높이 (2x1 기본, 3x1, 4x1): 한 줄에 [아이콘 ▓▓░ 남은양] × 3, 맨 아래 [갱신 시각 … 새로고침]
 *  - 2칸 이상 높이: 항목별 [아이콘 … 큰 숫자] + 막대 (+넓으면 사용량), 아래에 기간·갱신 시각
 *
 * 게이지는 안드로이드 버전과 관계없이 회색 트랙·둥근 모서리가 나오도록 직접 그린다.
 * 그래서 실제 위젯 크기를 알아야 하므로 SizeMode.Exact 사용.
 */
class UsageWidget : GlanceAppWidget() {

    companion object {
        private val WIDE_WIDTH = 200.dp
        private val TALL_HEIGHT = 100.dp
        private val REFRESH_BOX = 20.dp

        /** 바뀔 때마다 위젯이 사용량을 다시 읽게 하는 값 */
        private val REFRESH_TICK = longPreferencesKey("refresh_tick")

        /**
         * 위젯 하나를 다시 계산. 이미 떠 있는 위젯 세션은 provideGlance를 다시 부르지 않으므로
         * 상태값을 바꿔서 화면 안에서 다시 읽게 한다.
         */
        suspend fun refresh(context: Context, id: GlanceId) {
            updateAppWidgetState(context, id) { it[REFRESH_TICK] = System.currentTimeMillis() }
            UsageWidget().update(context, id)
        }

        /** 홈 화면의 모든 위젯 다시 계산 (주기 갱신, 앱 실행·설정 저장 시) */
        suspend fun refreshAll(context: Context) {
            GlanceAppWidgetManager(context).getGlanceIds(UsageWidget::class.java).forEach { refresh(context, it) }
        }

        /** 지금 끼워진(데이터 쓰는) 유심 기준. 유심이 바뀌었으면 여기서 감지해 새 프로필로 */
        private fun load(context: Context): UsageSummary {
            SimTracker.sync(context)
            val state = ProfileStore.load(context)
            val profile = state.active ?: return UsageSummary.from(
                UsageSnapshot(PlanSettings().period(), null, null, null), SimProfile("none", -1, "유심", null, PlanSettings(), true)
            )
            return UsageSummary.from(UsageReader.read(context, state, profile), profile, showProfile = state.profiles.size > 1)
        }

        /** 맨 아래 작은 글씨: 유심이 여러 개면 이름, 기간제가 끝났으면 "기간 만료" */
        private fun footer(s: UsageSummary, wide: Boolean): String {
            val period = if (s.expired) "기간 만료" else s.periodText
            return when {
                wide && s.profileName != null -> "${s.profileName} · $period · ${s.updatedText}"
                wide -> "$period · ${s.updatedText} 갱신"
                s.profileName != null -> "${s.updatedText} · ${s.profileName}"
                s.expired -> "${s.updatedText} · 기간 만료"
                else -> "${s.updatedText} 갱신"
            }
        }
    }

    override val sizeMode = SizeMode.Exact

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val initial = withContext(Dispatchers.IO) { load(context) }
        provideContent {
            val tick = currentState<Preferences>()[REFRESH_TICK] ?: 0L
            var summary by remember { mutableStateOf(initial) }
            var refreshing by remember { mutableStateOf(false) }
            var handledTick by remember { mutableLongStateOf(tick) }

            LaunchedEffect(tick) {
                if (tick == handledTick) return@LaunchedEffect
                refreshing = true
                val started = System.currentTimeMillis()
                summary = withContext(Dispatchers.IO) { load(context) }
                // 너무 빨리 끝나도 누른 게 보이도록 잠깐 표시
                delay((600 - (System.currentTimeMillis() - started)).coerceAtLeast(0))
                refreshing = false
                handledTick = tick
            }
            Content(summary, refreshing)
        }
    }

    @Composable
    private fun Content(s: UsageSummary, refreshing: Boolean) {
        val size = LocalSize.current
        val wide = size.width >= WIDE_WIDTH
        val tall = size.height >= TALL_HEIGHT
        // 좁은 1칸 높이 위젯은 게이지 길이를 위해 여백을 줄임
        val padH = if (tall || wide) 12.dp else 10.dp
        val innerWidth = size.width - padH * 2

        Box(
            GlanceModifier
                .fillMaxSize()
                .background(ImageProvider(R.drawable.widget_background))
                .cornerRadius(20.dp)
                .clickable(actionStartActivity<MainActivity>())
                .padding(horizontal = padH, vertical = if (tall) 12.dp else 4.dp),
            contentAlignment = Alignment.Center
        ) {
            if (tall) TallLayout(s, wide, innerWidth, refreshing)
            else RowLayout(s, wide, innerWidth, refreshing)
        }
    }

    /** 누르기 쉽게 아이콘보다 넓은 영역, 갱신 중에는 스피너 */
    @Composable
    private fun RefreshButton(refreshing: Boolean, small: Boolean = false) {
        val box = if (small) 16.dp else REFRESH_BOX
        Box(
            GlanceModifier.size(box).cornerRadius(box / 2).clickable(actionRunCallback<RefreshAction>()),
            contentAlignment = Alignment.Center
        ) {
            // 스피너 색 지정은 안드로이드 12+에서만 먹어서, 그 아래에선 흐린 아이콘으로 표시
            if (refreshing && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                CircularProgressIndicator(
                    modifier = GlanceModifier.size(if (small) 11.dp else 14.dp),
                    color = WidgetColors.icon
                )
            } else {
                Image(
                    provider = ImageProvider(R.drawable.ic_refresh),
                    contentDescription = "새로고침",
                    colorFilter = ColorFilter.tint(if (refreshing) WidgetColors.iconDim else WidgetColors.icon),
                    modifier = GlanceModifier.size(if (small) 12.dp else 15.dp)
                )
            }
        }
    }

    @Composable
    private fun Icon(kind: UsageKind, size: Dp) {
        Image(
            provider = ImageProvider(kind.iconRes()),
            contentDescription = kind.label,
            colorFilter = ColorFilter.tint(WidgetColors.icon),
            modifier = GlanceModifier.size(size)
        )
    }

    /**
     * 1칸 높이: 3줄 게이지를 붙여서 모으고, 맨 아래에 [갱신 시각 … 새로고침].
     * 남는 높이는 위아래로 나눠서 전체를 가운데 정렬.
     */
    @Composable
    private fun RowLayout(s: UsageSummary, wide: Boolean, innerWidth: Dp, refreshing: Boolean) {
        // 1칸 높이가 낮은 폰(80dp 미만)에서도 맨 아래 줄이 잘리지 않게 조금 더 촘촘히
        val short = LocalSize.current.height < 80.dp
        val rowGap = if (short) 1.dp else 3.dp
        val valueSize = when { wide -> 12.sp; short -> 10.sp; else -> 11.sp }
        val iconSize = if (wide) 15.dp else 13.dp
        val gap1 = if (wide) 8.dp else 5.dp
        val gap2 = if (wide) 6.dp else 5.dp
        val valueWidth = if (wide) 92.dp else 40.dp
        val barWidth = (innerWidth - iconSize - gap1 - gap2 - valueWidth).coerceAtLeast(12.dp)

        Column(GlanceModifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
            s.items.forEachIndexed { i, item ->
                if (i > 0) Spacer(GlanceModifier.height(rowGap))
                Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Icon(item.kind, iconSize)
                    Spacer(GlanceModifier.width(gap1))
                    Bar(item, barWidth, 6.dp)
                    Spacer(GlanceModifier.width(gap2))
                    Text(
                        when {
                            // 요금제에 없는 항목(여행 유심의 통화 등)은 사용량만 회색으로
                            item.noQuota -> if (wide) item.remaining else item.used
                            wide && item.available -> "${item.remaining} / ${item.quota}"
                            else -> item.remaining
                        },
                        style = TextStyle(
                            color = valueColor(item),
                            fontSize = valueSize,
                            fontWeight = FontWeight.Bold,
                            textAlign = TextAlign.End,
                        ),
                        maxLines = 1,
                        modifier = GlanceModifier.width(valueWidth)
                    )
                }
            }
            Spacer(GlanceModifier.height(if (short) 0.dp else 2.dp))
            Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    footer(s, wide),
                    style = TextStyle(color = WidgetColors.subText, fontSize = 9.sp),
                    maxLines = 1,
                    modifier = GlanceModifier.defaultWeight()
                )
                RefreshButton(refreshing, small = true)
            }
        }
    }

    @Composable
    private fun TallLayout(s: UsageSummary, wide: Boolean, innerWidth: Dp, refreshing: Boolean) {
        Column(GlanceModifier.fillMaxSize()) {
            s.items.forEachIndexed { i, item ->
                if (i > 0) Spacer(GlanceModifier.defaultWeight())
                // Glance는 Column당 자식 10개 제한 → 항목마다 묶음
                Column(GlanceModifier.fillMaxWidth()) {
                    Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Icon(item.kind, 16.dp)
                        Spacer(GlanceModifier.defaultWeight())
                        Text(
                            item.remaining,
                            style = TextStyle(
                                color = valueColor(item),
                                fontSize = if (wide) 17.sp else 15.sp,
                                fontWeight = FontWeight.Bold
                            ),
                            maxLines = 1
                        )
                    }
                    Spacer(GlanceModifier.height(4.dp))
                    Bar(item, innerWidth, 6.dp)
                    if (wide && item.available) {
                        Spacer(GlanceModifier.height(2.dp))
                        Text(
                            "사용 ${item.used} / ${item.quota}",
                            style = TextStyle(color = WidgetColors.subText, fontSize = 10.sp)
                        )
                    }
                }
            }
            Spacer(GlanceModifier.defaultWeight())
            Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    footer(s, wide),
                    style = TextStyle(color = WidgetColors.subText, fontSize = 10.sp),
                    maxLines = 1,
                    modifier = GlanceModifier.defaultWeight()
                )
                RefreshButton(refreshing)
            }
        }
    }

    /** 회색 트랙 위에 남은 비율만큼 보라색(부족하면 빨간색) 채움 */
    @Composable
    private fun Bar(item: UsageItem, width: Dp, height: Dp) {
        Box(
            GlanceModifier.width(width).height(height).background(ImageProvider(R.drawable.bar_track))
        ) {
            val f = item.remainingFraction
            if (f > 0f) {
                Box(
                    GlanceModifier
                        .width((width * f).coerceAtLeast(height))
                        .height(height)
                        .background(ImageProvider(if (item.low) R.drawable.bar_warn else R.drawable.bar_fill))
                ) {}
            }
        }
    }

    private fun valueColor(item: UsageItem): ColorProvider = when {
        !item.available || item.noQuota -> WidgetColors.subText
        item.low -> WidgetColors.warn
        else -> WidgetColors.text
    }
}
