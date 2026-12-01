package com.example.usagewidget

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject
import java.time.LocalDate

/** 매월 초기화되는 요금제 / 여행 유심처럼 시작일부터 N일 동안인 요금제 */
enum class PlanType { MONTHLY, FIXED }

/**
 * 통신사 앱에서 본 실제 사용량을 특정 시점 기준으로 입력한 값.
 * 이후 사용량 = value + (at 이후 휴대폰이 센 양).
 * 입력했던 요금제 기간이 지나면 자동으로 무시됩니다.
 *
 * @param value 데이터=바이트, 통화=초, 문자=건
 */
data class Calibration(val value: Double, val at: Long, val cycleStart: String) {
    fun toJson(): JSONObject = JSONObject().put("value", value).put("at", at).put("cycle", cycleStart)

    companion object {
        fun fromJson(o: JSONObject?): Calibration? =
            o?.let { Calibration(it.getDouble("value"), it.getLong("at"), it.getString("cycle")) }
    }
}

/** 유심 하나의 요금제. 할당량이 0이면 "제공 없음"(사용량만 표시). */
data class PlanSettings(
    val dataQuotaGb: Double = 11.0,
    val callQuotaMin: Int = 300,
    val smsQuota: Int = 300,
    val planType: PlanType = PlanType.MONTHLY,
    /** MONTHLY: 매달 사용량이 초기화되는 날 (1~31, 해당 월에 그 날이 없으면 말일) */
    val billingDay: Int = 1,
    /** FIXED: 시작일과 기간(일) */
    val fixedStart: LocalDate? = null,
    val fixedDays: Int = 7,
    /** 장문(LMS)·사진(MMS)도 문자 건수에 포함할지 */
    val countMms: Boolean = true,
    val dataCal: Calibration? = null,
    val callCal: Calibration? = null,
    val smsCal: Calibration? = null,
) {
    /** 지금 적용되는 요금제 기간 [start, end) */
    fun period(today: LocalDate = LocalDate.now()): BillingCycle = when (planType) {
        PlanType.MONTHLY -> BillingCycle.current(billingDay, today)
        PlanType.FIXED -> {
            val start = fixedStart ?: today
            BillingCycle(start, start.plusDays(fixedDays.coerceAtLeast(1).toLong()))
        }
    }

    /** 바로 전 기간 (매월 요금제만) */
    fun previousPeriod(): BillingCycle? =
        if (planType == PlanType.MONTHLY) period().previous(billingDay) else null

    fun isExpired(today: LocalDate = LocalDate.now()): Boolean =
        planType == PlanType.FIXED && !today.isBefore(period(today).end)

    fun calibration(kind: UsageKind): Calibration? = when (kind) {
        UsageKind.DATA -> dataCal
        UsageKind.CALL -> callCal
        UsageKind.SMS -> smsCal
    }

    /** 이번 기간에 입력한 보정값만 유효 */
    fun activeCalibration(kind: UsageKind): Calibration? =
        calibration(kind)?.takeIf { it.cycleStart == period().start.toString() }

    fun withCalibration(kind: UsageKind, cal: Calibration?): PlanSettings = when (kind) {
        UsageKind.DATA -> copy(dataCal = cal)
        UsageKind.CALL -> copy(callCal = cal)
        UsageKind.SMS -> copy(smsCal = cal)
    }

    fun toJson(): JSONObject = JSONObject()
        .put("dataQuotaGb", dataQuotaGb)
        .put("callQuotaMin", callQuotaMin)
        .put("smsQuota", smsQuota)
        .put("planType", planType.name)
        .put("billingDay", billingDay)
        .put("fixedStart", fixedStart?.toString())
        .put("fixedDays", fixedDays)
        .put("countMms", countMms)
        .put("dataCal", dataCal?.toJson())
        .put("callCal", callCal?.toJson())
        .put("smsCal", smsCal?.toJson())

    companion object {
        fun fromJson(o: JSONObject): PlanSettings = PlanSettings(
            dataQuotaGb = o.optDouble("dataQuotaGb", 11.0),
            callQuotaMin = o.optInt("callQuotaMin", 300),
            smsQuota = o.optInt("smsQuota", 300),
            planType = runCatching { PlanType.valueOf(o.optString("planType")) }.getOrDefault(PlanType.MONTHLY),
            billingDay = o.optInt("billingDay", 1),
            fixedStart = o.optString("fixedStart").takeIf { it.isNotEmpty() && it != "null" }
                ?.let { runCatching { LocalDate.parse(it) }.getOrNull() },
            fixedDays = o.optInt("fixedDays", 7),
            countMms = o.optBoolean("countMms", true),
            dataCal = Calibration.fromJson(o.optJSONObject("dataCal")),
            callCal = Calibration.fromJson(o.optJSONObject("callCal")),
            smsCal = Calibration.fromJson(o.optJSONObject("smsCal")),
        )

        /** 1.1.0 이하에서 쓰던 단일 요금제 설정 (처음 유심 프로필을 만들 때 옮겨옴) */
        fun loadLegacy(context: Context): PlanSettings? {
            val p = context.getSharedPreferences("plan_settings", Context.MODE_PRIVATE)
            if (!p.contains("dataQuotaGb")) return null
            return PlanSettings(
                dataQuotaGb = p.getFloat("dataQuotaGb", 11f).toDouble(),
                callQuotaMin = p.getInt("callQuotaMin", 300),
                smsQuota = p.getInt("smsQuota", 300),
                billingDay = p.getInt("billingDay", 1),
                countMms = p.getBoolean("countMms", true),
                dataCal = p.readLegacyCal("data"),
                callCal = p.readLegacyCal("call"),
                smsCal = p.readLegacyCal("sms"),
            )
        }

        private fun SharedPreferences.readLegacyCal(key: String): Calibration? {
            val v = getString("${key}CalValue", null)?.toDoubleOrNull() ?: return null
            val cycle = getString("${key}CalCycle", null) ?: return null
            return Calibration(v, getLong("${key}CalAt", 0L), cycle)
        }
    }
}
