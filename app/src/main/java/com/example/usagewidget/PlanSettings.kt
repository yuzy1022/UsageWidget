package com.example.usagewidget

import android.content.Context
import android.content.SharedPreferences

/**
 * 통신사 앱에서 본 실제 사용량을 특정 시점 기준으로 입력한 값.
 * 이후 사용량 = value + (at 이후 휴대폰이 센 양).
 * 입력했던 청구 주기가 지나면 자동으로 무시됩니다.
 *
 * @param value 데이터=바이트, 통화=초, 문자=건
 */
data class Calibration(val value: Double, val at: Long, val cycleStart: String)

/** 사용자가 직접 입력하는 요금제 정보 */
data class PlanSettings(
    val dataQuotaGb: Double = 11.0,
    val callQuotaMin: Int = 300,
    val smsQuota: Int = 300,
    /** 매달 사용량이 초기화되는 날 (1~31, 해당 월에 그 날이 없으면 말일) */
    val billingDay: Int = 1,
    /** 장문(LMS)·사진(MMS)도 문자 건수에 포함할지 */
    val countMms: Boolean = true,
    val dataCal: Calibration? = null,
    val callCal: Calibration? = null,
    val smsCal: Calibration? = null,
) {
    fun calibration(kind: UsageKind): Calibration? = when (kind) {
        UsageKind.DATA -> dataCal
        UsageKind.CALL -> callCal
        UsageKind.SMS -> smsCal
    }

    fun withCalibration(kind: UsageKind, cal: Calibration?): PlanSettings = when (kind) {
        UsageKind.DATA -> copy(dataCal = cal)
        UsageKind.CALL -> copy(callCal = cal)
        UsageKind.SMS -> copy(smsCal = cal)
    }

    companion object {
        private const val PREFS = "plan_settings"

        fun load(context: Context): PlanSettings {
            val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val d = PlanSettings()
            return PlanSettings(
                dataQuotaGb = p.getFloat("dataQuotaGb", d.dataQuotaGb.toFloat()).toDouble(),
                callQuotaMin = p.getInt("callQuotaMin", d.callQuotaMin),
                smsQuota = p.getInt("smsQuota", d.smsQuota),
                billingDay = p.getInt("billingDay", d.billingDay),
                countMms = p.getBoolean("countMms", d.countMms),
                dataCal = p.readCal("data"),
                callCal = p.readCal("call"),
                smsCal = p.readCal("sms"),
            )
        }

        fun save(context: Context, s: PlanSettings) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putFloat("dataQuotaGb", s.dataQuotaGb.toFloat())
                .putInt("callQuotaMin", s.callQuotaMin)
                .putInt("smsQuota", s.smsQuota)
                .putInt("billingDay", s.billingDay.coerceIn(1, 31))
                .putBoolean("countMms", s.countMms)
                .writeCal("data", s.dataCal)
                .writeCal("call", s.callCal)
                .writeCal("sms", s.smsCal)
                .apply()
        }

        private fun SharedPreferences.readCal(key: String): Calibration? {
            val v = getString("${key}CalValue", null)?.toDoubleOrNull() ?: return null
            val at = getLong("${key}CalAt", 0L)
            val cycle = getString("${key}CalCycle", null) ?: return null
            return Calibration(v, at, cycle)
        }

        private fun SharedPreferences.Editor.writeCal(key: String, c: Calibration?): SharedPreferences.Editor =
            if (c == null) remove("${key}CalValue").remove("${key}CalAt").remove("${key}CalCycle")
            else putString("${key}CalValue", c.value.toString())
                .putLong("${key}CalAt", c.at)
                .putString("${key}CalCycle", c.cycleStart)
    }
}
