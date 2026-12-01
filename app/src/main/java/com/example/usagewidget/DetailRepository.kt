package com.example.usagewidget

import android.app.usage.NetworkStats
import android.app.usage.NetworkStatsManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Process
import android.provider.ContactsContract
import android.telephony.PhoneNumberUtils
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** 조회 기간 (종료일 포함) */
data class DateRange(val start: LocalDate, val endInclusive: LocalDate) {
    val startMillis: Long get() = start.toMillis()
    val endMillis: Long get() = minOf(endInclusive.plusDays(1).toMillis(), System.currentTimeMillis())

    fun days(): List<LocalDate> = generateSequence(start) { it.plusDays(1) }
        .takeWhile { !it.isAfter(endInclusive) && !it.isAfter(LocalDate.now()) }
        .toList()

    fun label(): String {
        val f = DateTimeFormatter.ofPattern("yyyy.M.d")
        val f2 = DateTimeFormatter.ofPattern(if (start.year == endInclusive.year) "M.d" else "yyyy.M.d")
        return if (start == endInclusive) start.format(f) else "${start.format(f)} ~ ${endInclusive.format(f2)}"
    }
}

/** 상세 목록 한 줄 */
data class DetailEntry(
    val title: String,
    val subtitle: String?,
    /** 막대 길이 계산용 원값 */
    val amount: Double,
    val amountText: String,
    /** 앱 아이콘을 보여줄 패키지명 (데이터 앱별) */
    val packageName: String? = null,
    /** 일별 목록의 날짜 (누르면 그날 상세) */
    val date: LocalDate? = null,
)

data class DetailResult(
    val totalText: String,
    val byTarget: List<DetailEntry>,
    val byDay: List<DetailEntry>,
    /** 권한이 없으면 메시지 */
    val error: String? = null,
)

object DetailRepository {

    val dayFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("M월 d일 (E)", java.util.Locale.KOREAN)

    /** 유심(프로필) 하나의 상세 사용량 */
    fun load(context: Context, kind: UsageKind, range: DateRange, state: ProfileState, profile: SimProfile): DetailResult =
        when (kind) {
            UsageKind.DATA -> data(context, range, state, profile)
            UsageKind.CALL -> calls(context, range, state, profile)
            UsageKind.SMS -> messages(context, range, profile.plan.countMms, state, profile)
        }

    // ───────── 데이터 ─────────

    private fun data(context: Context, range: DateRange, state: ProfileState, profile: SimProfile): DetailResult {
        if (!UsageReader.hasUsageAccess(context)) {
            return DetailResult("-", emptyList(), emptyList(), "사용 정보 접근 권한이 필요해요")
        }
        val nsm = context.getSystemService(NetworkStatsManager::class.java)

        // 앱별: 이 유심이 데이터를 쓰던 구간만 합산
        val perUid = HashMap<Int, Long>()
        for ((a, b) in state.intervals(profile.id, range.startMillis, range.endMillis)) {
            try {
                val stats = nsm.querySummary(ConnectivityManager.TYPE_MOBILE, null, a, b)
                val bucket = NetworkStats.Bucket()
                while (stats.hasNextBucket()) {
                    stats.getNextBucket(bucket)
                    perUid.merge(bucket.uid, bucket.rxBytes + bucket.txBytes, Long::plus)
                }
                stats.close()
            } catch (_: Exception) {
            }
        }
        // 이름이 같은 항목(여러 시스템 uid 등)은 합침
        val byApp = perUid.filterValues { it > 0 }
            .map { (uid, bytes) -> appName(context, uid) to bytes }
            .groupBy({ it.first }, { it.second })
            .map { (app, list) ->
                val bytes = list.sum().toDouble()
                DetailEntry(app.first, null, bytes, UsageSummary.formatBytes(bytes), app.second)
            }
            .sortedByDescending { it.amount }

        // 날짜별
        val byDay = range.days().reversed().map { day ->
            val end = minOf(day.plusDays(1).toMillis(), System.currentTimeMillis())
            val bytes = UsageReader.mobileBytesFor(context, state, profile, day.toMillis(), end) ?: 0L
            DetailEntry(day.format(dayFmt), null, bytes.toDouble(), UsageSummary.formatBytes(bytes.toDouble()), date = day)
        }

        val total = byDay.sumOf { it.amount }
        return DetailResult(UsageSummary.formatBytes(total), byApp, byDay)
    }

    private fun appName(context: Context, uid: Int): Pair<String, String?> {
        when (uid) {
            NetworkStats.Bucket.UID_REMOVED -> return "삭제된 앱" to null
            NetworkStats.Bucket.UID_TETHERING -> return "핫스팟·테더링" to null
            Process.SYSTEM_UID -> return "Android 시스템" to null
            0 -> return "시스템 (root)" to null
        }
        val pm = context.packageManager
        val packages = pm.getPackagesForUid(uid)
            ?: return (if (uid < Process.FIRST_APPLICATION_UID) "시스템 서비스" else "알 수 없는 앱") to null
        // 여러 패키지가 uid를 공유하면 이름이 있는 첫 앱 기준
        for (pkg in packages) {
            try {
                val info = pm.getApplicationInfo(pkg, 0)
                val label = pm.getApplicationLabel(info).toString()
                val suffix = if (packages.size > 1) " 외 ${packages.size - 1}개" else ""
                return "$label$suffix" to pkg
            } catch (_: Exception) {
            }
        }
        return packages.first() to null
    }

    // ───────── 통화 ─────────

    private fun calls(context: Context, range: DateRange, state: ProfileState, profile: SimProfile): DetailResult {
        val records = UsageReader.outgoingCalls(context, range.startMillis, range.endMillis)
            ?.filter { state.owns(profile, it.subId, it.date) }
            ?: return DetailResult("-", emptyList(), emptyList(), "통화 기록 권한이 필요해요")
        val names = ContactNames(context)

        val byTarget = records.groupBy { normalize(it.number) }.map { (num, list) ->
            val sec = list.sumOf { it.seconds }
            val name = list.firstNotNullOfOrNull { it.cachedName?.takeIf(String::isNotBlank) } ?: names[num]
            DetailEntry(
                title = name ?: display(num),
                subtitle = if (name != null) "${display(num)} · ${list.size}회" else "${list.size}회",
                amount = sec.toDouble(),
                amountText = UsageSummary.formatDuration(sec),
            )
        }.sortedByDescending { it.amount }

        val byDayMap = records.groupBy { it.date.toLocalDate() }
        val byDay = range.days().reversed().map { day ->
            val list = byDayMap[day].orEmpty()
            val sec = list.sumOf { it.seconds }
            DetailEntry(day.format(dayFmt), if (list.isEmpty()) null else "${list.size}회", sec.toDouble(), UsageSummary.formatDuration(sec), date = day)
        }

        val total = records.sumOf { it.seconds }
        return DetailResult("${UsageSummary.formatDuration(total)} · ${records.size}회", byTarget, byDay)
    }

    // ───────── 문자 ─────────

    private fun messages(
        context: Context, range: DateRange, countMms: Boolean, state: ProfileState, profile: SimProfile,
    ): DetailResult {
        val records = UsageReader.sentMessages(context, range.startMillis, range.endMillis, countMms, withAddress = true)
            ?.filter { state.owns(profile, it.subId, it.date) }
            ?: return DetailResult("-", emptyList(), emptyList(), "문자 권한이 필요해요")
        val names = ContactNames(context)

        val byTarget = records.groupBy { normalize(it.address) }.map { (num, list) ->
            val name = names[num]
            val mms = list.count { it.isMms }
            val detail = if (mms > 0) "SMS ${list.size - mms} · LMS/MMS $mms" else null
            DetailEntry(
                title = name ?: display(num),
                subtitle = listOfNotNull(if (name != null) display(num) else null, detail).joinToString(" · ").ifEmpty { null },
                amount = list.size.toDouble(),
                amountText = "${list.size}건",
            )
        }.sortedByDescending { it.amount }

        val byDayMap = records.groupBy { it.date.toLocalDate() }
        val byDay = range.days().reversed().map { day ->
            val n = byDayMap[day].orEmpty().size
            DetailEntry(day.format(dayFmt), null, n.toDouble(), "${n}건", date = day)
        }
        return DetailResult("${records.size}건", byTarget, byDay)
    }

    // ───────── 번호/연락처 ─────────

    private fun Long.toLocalDate(): LocalDate = Instant.ofEpochMilli(this).atZone(ZoneId.systemDefault()).toLocalDate()

    /** +82 10-1234-5678 → 01012345678 */
    fun normalize(number: String): String {
        if (number.contains(",")) return number // 단체 문자
        val digits = number.filter { it.isDigit() }
        return if (number.trim().startsWith("+82") && digits.length > 2) "0" + digits.drop(2) else digits.ifEmpty { number }
    }

    /** 01012345678 → 010-1234-5678, 0212345678 → 02-1234-5678 */
    private fun display(num: String): String {
        if (num.isBlank()) return "알 수 없음"
        if (!num.all { it.isDigit() }) return num
        return when {
            num.startsWith("02") && num.length == 10 -> "${num.take(2)}-${num.substring(2, 6)}-${num.drop(6)}"
            num.startsWith("02") && num.length == 9 -> "${num.take(2)}-${num.substring(2, 5)}-${num.drop(5)}"
            num.startsWith("0") && num.length == 11 -> "${num.take(3)}-${num.substring(3, 7)}-${num.drop(7)}"
            num.startsWith("0") && num.length == 10 -> "${num.take(3)}-${num.substring(3, 6)}-${num.drop(6)}"
            num.length == 8 && (num.startsWith("15") || num.startsWith("16") || num.startsWith("18")) ->
                "${num.take(4)}-${num.drop(4)}"
            else -> PhoneNumberUtils.formatNumber(num, "KR") ?: num
        }
    }

    /** 연락처 권한이 있으면 이름 조회 (캐시) */
    private class ContactNames(private val context: Context) {
        private val enabled = UsageReader.hasContacts(context)
        private val cache = HashMap<String, String?>()

        operator fun get(number: String): String? {
            if (!enabled || number.isBlank() || number.contains(",")) return null
            return cache.getOrPut(number) {
                try {
                    context.contentResolver.query(
                        Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number)),
                        arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                        null, null, null
                    )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
                } catch (_: Exception) {
                    null
                }
            }
        }
    }
}
