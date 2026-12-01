package com.example.usagewidget

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.abs

enum class UsageKind(val label: String) { DATA("데이터"), CALL("통화"), SMS("문자") }

/** 화면/위젯에 그대로 쓰는 항목 하나 */
data class UsageItem(
    val kind: UsageKind,
    /** 권한이 없어 읽지 못한 경우 false */
    val available: Boolean,
    /** "7.8GB" 또는 "초과 120MB" */
    val remaining: String,
    val used: String,
    val quota: String,
    /** 남은 비율 0.0 ~ 1.0 */
    val remainingFraction: Float,
    val over: Boolean,
) {
    val label: String get() = kind.label
    /** 10% 미만 남으면 경고 색 */
    val low: Boolean get() = over || remainingFraction < 0.1f
}

data class UsageSummary(
    val data: UsageItem,
    val call: UsageItem,
    val sms: UsageItem,
    val periodText: String,
    val updatedText: String,
) {
    val items: List<UsageItem> get() = listOf(data, call, sms)

    companion object {
        const val GB = 1024.0 * 1024.0 * 1024.0
        const val MB = 1024.0 * 1024.0

        fun from(s: UsageSnapshot, p: PlanSettings): UsageSummary {
            val dateFmt = DateTimeFormatter.ofPattern("M/d")
            val updated = Instant.ofEpochMilli(s.updatedAt).atZone(ZoneId.systemDefault())
            return UsageSummary(
                data = item(UsageKind.DATA, s.dataBytes?.toDouble(), p.dataQuotaGb * GB) { formatBytes(it) },
                call = item(UsageKind.CALL, s.callSeconds?.toDouble(), p.callQuotaMin * 60.0) { formatMinutes(it) },
                sms = item(UsageKind.SMS, s.smsCount?.toDouble(), p.smsQuota.toDouble()) { "${it.toLong()}건" },
                periodText = "${s.cycle.start.format(dateFmt)}~${s.cycle.end.minusDays(1).format(dateFmt)}",
                updatedText = updated.format(DateTimeFormatter.ofPattern("M/d\u2002HH:mm") /* 날짜·시간 사이 넓은 공백(en space) */),
            )
        }

        private fun item(kind: UsageKind, used: Double?, quota: Double, fmt: (Double) -> String): UsageItem {
            if (used == null) return UsageItem(kind, false, "권한 필요", "-", fmt(quota), 0f, false)
            val u = used.coerceAtLeast(0.0)
            val remaining = quota - u
            return UsageItem(
                kind = kind,
                available = true,
                remaining = if (remaining < 0) "초과 ${fmt(abs(remaining))}" else fmt(remaining),
                used = fmt(u),
                quota = fmt(quota),
                remainingFraction = if (quota <= 0) 0f else (remaining / quota).coerceIn(0.0, 1.0).toFloat(),
                over = remaining < 0,
            )
        }

        fun formatBytes(bytes: Double): String = when {
            bytes >= 100 * GB -> "${(bytes / GB).toLong()}GB"
            bytes >= GB -> {
                val v = (bytes / GB * 10).toLong() / 10.0 // 내림 (남은 양을 부풀리지 않도록)
                if (v % 1.0 == 0.0) "${v.toLong()}GB" else "${v}GB"
            }
            bytes >= MB -> "${(bytes / MB).toLong()}MB"
            bytes >= 1024 -> "${(bytes / 1024).toLong()}KB"
            bytes > 0 -> "1KB 미만"
            else -> "0MB"
        }

        /** 1분 미만은 초, 그 이상은 분(내림) */
        fun formatMinutes(seconds: Double): String {
            val s = seconds.toLong()
            return if (s < 60) "${s}초" else "${s / 60}분"
        }

        /** 상세 화면용: "12분 30초" */
        fun formatDuration(seconds: Long): String = when {
            seconds < 60 -> "${seconds}초"
            seconds % 60 == 0L -> "${seconds / 60}분"
            else -> "${seconds / 60}분 ${seconds % 60}초"
        }
    }
}
