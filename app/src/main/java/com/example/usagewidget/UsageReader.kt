package com.example.usagewidget

import android.Manifest
import android.app.AppOpsManager
import android.app.usage.NetworkStatsManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Process
import android.provider.CallLog
import android.provider.Telephony
import java.time.LocalDate
import java.time.ZoneId

/** 청구 주기 [start, end) */
data class BillingCycle(val start: LocalDate, val end: LocalDate) {
    val startMillis: Long get() = start.toMillis()

    fun previous(billingDay: Int) = current(billingDay, start.minusDays(1))

    companion object {
        fun current(billingDay: Int, today: LocalDate = LocalDate.now()): BillingCycle {
            fun dayIn(month: LocalDate): LocalDate =
                month.withDayOfMonth(billingDay.coerceIn(1, month.lengthOfMonth()))

            val thisMonth = dayIn(today.withDayOfMonth(1))
            val start = if (!today.isBefore(thisMonth)) thisMonth
            else dayIn(today.withDayOfMonth(1).minusMonths(1))
            val end = dayIn(start.withDayOfMonth(1).plusMonths(1))
            return BillingCycle(start, end)
        }
    }
}

fun LocalDate.toMillis(): Long = atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()

/** 이번 주기 사용량(보정 반영). 권한이 없으면 null. */
data class UsageSnapshot(
    val cycle: BillingCycle,
    val dataBytes: Long?,
    val callSeconds: Long?,
    val smsCount: Int?,
    val updatedAt: Long = System.currentTimeMillis(),
)

data class CallRecord(val number: String, val cachedName: String?, val date: Long, val seconds: Long)
data class MessageRecord(val address: String, val date: Long, val isMms: Boolean)

object UsageReader {

    fun hasUsageAccess(context: Context): Boolean {
        val appOps = context.getSystemService(AppOpsManager::class.java)
        val mode = appOps.unsafeCheckOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName
        )
        return mode == AppOpsManager.MODE_ALLOWED
    }

    private fun granted(context: Context, perm: String) =
        context.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED

    fun hasCallLog(context: Context) = granted(context, Manifest.permission.READ_CALL_LOG)
    fun hasSms(context: Context) = granted(context, Manifest.permission.READ_SMS)
    fun hasContacts(context: Context) = granted(context, Manifest.permission.READ_CONTACTS)

    fun read(context: Context, settings: PlanSettings): UsageSnapshot {
        val cycle = BillingCycle.current(settings.billingDay)
        val now = System.currentTimeMillis()

        /** 보정값이 이번 주기 것이면 그 시점부터, 아니면 주기 시작부터 센다 */
        fun <T : Number> measure(kind: UsageKind, count: (Long, Long) -> T?): Double? {
            val cal = settings.calibration(kind)?.takeIf { it.cycleStart == cycle.start.toString() }
            val from = cal?.at ?: cycle.startMillis
            val measured = count(from, now)?.toDouble() ?: return null
            return (cal?.value ?: 0.0) + measured
        }

        return UsageSnapshot(
            cycle = cycle,
            dataBytes = measure(UsageKind.DATA) { a, b -> mobileBytes(context, a, b) }?.toLong(),
            callSeconds = measure(UsageKind.CALL) { a, b ->
                outgoingCalls(context, a, b)?.sumOf { it.seconds }
            }?.toLong(),
            smsCount = measure(UsageKind.SMS) { a, b ->
                sentMessages(context, a, b, settings.countMms, withAddress = false)?.size
            }?.toInt(),
            updatedAt = now,
        )
    }

    /** 기기 전체 모바일 데이터 송수신 합계 (와이파이 제외) */
    fun mobileBytes(context: Context, start: Long, end: Long): Long? {
        if (!hasUsageAccess(context)) return null
        return try {
            val nsm = context.getSystemService(NetworkStatsManager::class.java)
            val b = nsm.querySummaryForDevice(ConnectivityManager.TYPE_MOBILE, null, start, end)
            b.rxBytes + b.txBytes
        } catch (e: Exception) {
            null
        }
    }

    /** 발신 통화 목록 */
    fun outgoingCalls(context: Context, start: Long, end: Long): List<CallRecord>? {
        if (!hasCallLog(context)) return null
        return try {
            context.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME, CallLog.Calls.DATE, CallLog.Calls.DURATION),
                "${CallLog.Calls.TYPE} = ? AND ${CallLog.Calls.DATE} >= ? AND ${CallLog.Calls.DATE} < ?",
                arrayOf(CallLog.Calls.OUTGOING_TYPE.toString(), start.toString(), end.toString()),
                "${CallLog.Calls.DATE} DESC"
            )?.use { c ->
                buildList {
                    while (c.moveToNext()) {
                        add(CallRecord(c.getString(0) ?: "", c.getString(1), c.getLong(2), c.getLong(3)))
                    }
                }
            } ?: emptyList()
        } catch (e: Exception) {
            null
        }
    }

    /**
     * 보낸 문자 목록.
     * @param withAddress MMS 수신자 조회는 느려서 개수만 필요할 땐 false
     */
    fun sentMessages(
        context: Context, start: Long, end: Long, countMms: Boolean, withAddress: Boolean,
    ): List<MessageRecord>? {
        if (!hasSms(context)) return null
        return try {
            val resolver = context.contentResolver
            val list = mutableListOf<MessageRecord>()
            resolver.query(
                Telephony.Sms.Sent.CONTENT_URI,
                arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.DATE),
                "${Telephony.Sms.DATE} >= ? AND ${Telephony.Sms.DATE} < ?",
                arrayOf(start.toString(), end.toString()),
                null
            )?.use { c ->
                while (c.moveToNext()) list += MessageRecord(c.getString(0) ?: "", c.getLong(1), false)
            }
            if (countMms) {
                // MMS의 date 컬럼은 초 단위
                resolver.query(
                    Telephony.Mms.Sent.CONTENT_URI,
                    arrayOf(Telephony.Mms._ID, Telephony.Mms.DATE),
                    "${Telephony.Mms.DATE} >= ? AND ${Telephony.Mms.DATE} < ?",
                    arrayOf((start / 1000).toString(), (end / 1000).toString()),
                    null
                )?.use { c ->
                    while (c.moveToNext()) {
                        val id = c.getLong(0)
                        val address = if (withAddress) mmsRecipient(context, id) else ""
                        list += MessageRecord(address, c.getLong(1) * 1000, true)
                    }
                }
            }
            list
        } catch (e: Exception) {
            null
        }
    }

    private fun mmsRecipient(context: Context, id: Long): String {
        val pduTo = 151 // PduHeaders.TO
        return context.contentResolver.query(
            Uri.parse("content://mms/$id/addr"),
            arrayOf(Telephony.Mms.Addr.ADDRESS),
            "${Telephony.Mms.Addr.TYPE} = ?",
            arrayOf(pduTo.toString()),
            null
        )?.use { c ->
            buildList { while (c.moveToNext()) c.getString(0)?.let { add(it) } }.joinToString(", ")
        } ?: ""
    }
}
