package com.example.usagewidget

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.SubscriptionManager
import androidx.core.app.NotificationCompat
import com.example.usagewidget.widget.UsageWidget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.time.LocalDate

/** 지금 데이터를 쓰는 유심 */
data class SimInfo(val subId: Int, val name: String?, val country: String?)

/**
 * 데이터 유심이 바뀌었는지 확인해서 유심별 프로필과 사용 구간을 기록.
 * 앱 실행, 위젯 갱신(15분), 부팅, 데이터 유심 변경 때마다 호출된다.
 */
object SimTracker {
    private const val CHANNEL = "sim_changes"
    /** 디버그 빌드에서만 쓰는 가짜 유심 (에뮬레이터 테스트용) */
    const val DEBUG_PREFS = "debug_sim"

    fun hasPhoneState(context: Context) =
        context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED

    fun current(context: Context): SimInfo? {
        debugOverride(context)?.let { return it }
        val subId = SubscriptionManager.getDefaultDataSubscriptionId()
        if (subId == SubscriptionManager.INVALID_SUBSCRIPTION_ID) return null
        var name: String? = null
        var country: String? = null
        if (hasPhoneState(context)) {
            try {
                val info = context.getSystemService(SubscriptionManager::class.java).getActiveSubscriptionInfo(subId)
                name = (info?.carrierName ?: info?.displayName)?.toString()?.takeIf { it.isNotBlank() }
                country = info?.countryIso?.uppercase()?.takeIf { it.isNotBlank() }
            } catch (_: SecurityException) {
            }
        }
        return SimInfo(subId, name, country)
    }

    private fun debugOverride(context: Context): SimInfo? {
        if (!BuildConfig.DEBUG) return null
        val p = context.getSharedPreferences(DEBUG_PREFS, Context.MODE_PRIVATE)
        if (!p.contains("subId")) return null
        return SimInfo(p.getInt("subId", 0), p.getString("name", null), p.getString("country", null))
    }

    /**
     * 현재 유심을 확인해 기록을 갱신. 처음 보는 유심이면 프로필을 만들고 알림.
     * @return 이번에 새로 만든 프로필 (없으면 null)
     */
    @Synchronized
    fun sync(context: Context): SimProfile? {
        val sim = current(context)
        val now = System.currentTimeMillis()
        var created: SimProfile? = null

        ProfileStore.update(context) { old ->
            var st = old
            // 첫 실행: 기존(1.1.0 이하) 설정을 지금 유심 프로필로 옮기고, 과거 기록 전체를 이 유심 것으로
            if (st.profiles.isEmpty() && st.timeline.isEmpty()) {
                val p = SimProfile(
                    id = sim?.let { "sub:${it.subId}" } ?: "default",
                    subId = sim?.subId ?: -1,
                    name = sim?.name ?: "기본 유심",
                    country = sim?.country,
                    plan = PlanSettings.loadLegacy(context) ?: PlanSettings(),
                    configured = true,
                )
                return@update ProfileState(listOf(p), listOf(Segment(0L, p.id)))
            }
            if (sim == null) return@update st // 유심 없음·비행기 모드 등: 마지막 유심 유지

            val id = "sub:${sim.subId}"
            // 첫 실행 때 유심을 못 읽어 "default"로 만들었으면 지금 유심으로 이어받음
            if (st.activeId == "default" && st.profile(id) == null) {
                val d = st.profile("default")
                if (d != null) {
                    st = st.withoutProfile("default").withProfile(
                        d.copy(id = id, subId = sim.subId, name = if (d.nameEdited) d.name else sim.name ?: d.name,
                            country = sim.country ?: d.country)
                    ).let { s -> s.copy(timeline = s.timeline.map { if (it.profileId == "default") it.copy(profileId = id) else it }) }
                }
            }

            var p = st.profile(id)
            if (p == null) {
                // 처음 보는 유심: 여행 유심이 많으니 오늘부터 7일 기간제로 시작
                p = SimProfile(
                    id = id, subId = sim.subId, name = sim.name ?: "유심 ${sim.subId}", country = sim.country,
                    plan = PlanSettings(
                        dataQuotaGb = 10.0, callQuotaMin = 0, smsQuota = 0,
                        planType = PlanType.FIXED, fixedStart = LocalDate.now(), fixedDays = 7,
                    ),
                    configured = false,
                )
                created = p
                st = st.withProfile(p)
            } else if (!p.nameEdited && sim.name != null && (p.name != sim.name || p.country != sim.country)) {
                // 전화 권한을 나중에 허용하면 "유심 3" → 통신사 이름으로
                st = st.withProfile(p.copy(name = sim.name, country = sim.country ?: p.country))
            }

            if (st.activeId != id) st = st.copy(timeline = st.timeline + Segment(now, id))
            st
        }

        created?.let { notifyNewSim(context, it) }
        return created
    }

    private fun notifyNewSim(context: Context, p: SimProfile) {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "유심 변경", NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_data)
            .setContentTitle("새 유심이 감지됐어요: ${p.label}")
            .setContentText("지금부터 이 유심 사용량을 따로 셉니다. 요금제를 입력해 주세요.")
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        nm.notify(p.subId.coerceAtLeast(0) + 1000, n)
    }
}

/** 부팅 완료·데이터 유심 변경·통신사 설정 변경 시 유심 확인 후 위젯 갱신 */
class SimChangeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                SimTracker.sync(context)
                UsageWidget.refreshAll(context)
            } finally {
                pending.finish()
            }
        }
    }
}
