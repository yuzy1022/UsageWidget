package com.example.usagewidget

import android.Manifest
import android.app.AppOpsManager
import android.app.usage.NetworkStatsManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.Process
import android.provider.CallLog
import android.provider.Telephony
import android.telecom.PhoneAccountHandle
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import java.time.LocalDate
import java.time.ZoneId

/** 요금제 기간 [start, end) */
data class BillingCycle(val start: LocalDate, val end: LocalDate) {
    val startMillis: Long get() = start.toMillis()
    val endMillis: Long get() = end.toMillis()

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

/** 한 유심의 이번 기간 사용량(보정 반영). 권한이 없으면 null. */
data class UsageSnapshot(
    val cycle: BillingCycle,
    val dataBytes: Long?,
    val callSeconds: Long?,
    val smsCount: Int?,
    val updatedAt: Long = System.currentTimeMillis(),
)

/** @param subId 기록에 남은 유심 번호 (모르면 null) */
data class CallRecord(val number: String, val cachedName: String?, val date: Long, val seconds: Long, val subId: Int?)
data class MessageRecord(val address: String, val date: Long, val isMms: Boolean, val subId: Int?)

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

    /** 프로필(유심) 하나의 이번 기간 사용량 */
    fun read(context: Context, state: ProfileState, profile: SimProfile): UsageSnapshot {
        val plan = profile.plan
        val period = plan.period()
        val now = System.currentTimeMillis()
        // 기간제 요금제가 끝났으면 끝난 시점까지만
        val end = minOf(now, period.endMillis)

        /** 보정값이 있으면 그 시점부터, 없으면 기간 시작부터 */
        fun from(kind: UsageKind) = plan.activeCalibration(kind)?.at ?: period.startMillis
        fun base(kind: UsageKind) = plan.activeCalibration(kind)?.value ?: 0.0

        val data = mobileBytesFor(context, state, profile, from(UsageKind.DATA), end)
        val calls = outgoingCalls(context, from(UsageKind.CALL), end)
            ?.filter { state.owns(profile, it.subId, it.date) }?.sumOf { it.seconds }
        val sms = sentMessages(context, from(UsageKind.SMS), end, plan.countMms, withAddress = false)
            ?.count { state.owns(profile, it.subId, it.date) }

        return UsageSnapshot(
            cycle = period,
            dataBytes = data?.let { (base(UsageKind.DATA) + it).toLong() },
            callSeconds = calls?.let { (base(UsageKind.CALL) + it).toLong() },
            smsCount = sms?.let { (base(UsageKind.SMS) + it).toInt() },
            updatedAt = now,
        )
    }

    /** 이 유심이 데이터를 쓰던 구간들의 모바일 데이터 합계 */
    fun mobileBytesFor(context: Context, state: ProfileState, profile: SimProfile, start: Long, end: Long): Long? {
        if (!hasUsageAccess(context)) return null
        return state.intervals(profile.id, start, end).sumOf { (a, b) -> mobileBytes(context, a, b) ?: 0L }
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
            val subCache = HashMap<String, Int?>()
            context.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                arrayOf(
                    CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME, CallLog.Calls.DATE, CallLog.Calls.DURATION,
                    CallLog.Calls.PHONE_ACCOUNT_COMPONENT_NAME, CallLog.Calls.PHONE_ACCOUNT_ID,
                ),
                "${CallLog.Calls.TYPE} = ? AND ${CallLog.Calls.DATE} >= ? AND ${CallLog.Calls.DATE} < ?",
                arrayOf(CallLog.Calls.OUTGOING_TYPE.toString(), start.toString(), end.toString()),
                "${CallLog.Calls.DATE} DESC"
            )?.use { c ->
                buildList {
                    while (c.moveToNext()) {
                        val comp = c.getString(4)
                        val accId = c.getString(5)
                        val sub = subCache.getOrPut("$comp|$accId") { callSubId(context, comp, accId) }
                        add(CallRecord(c.getString(0) ?: "", c.getString(1), c.getLong(2), c.getLong(3), sub))
                    }
                }
            } ?: emptyList()
        } catch (e: Exception) {
            null
        }
    }

    /** 통화 기록의 전화 계정 → 유심 번호. 알 수 없으면 null (그 시각에 쓰던 유심으로 판단) */
    private fun callSubId(context: Context, component: String?, accountId: String?): Int? {
        if (accountId.isNullOrBlank()) return null
        if (Build.VERSION.SDK_INT >= 30 && component != null && SimTracker.hasPhoneState(context)) {
            try {
                val handle = PhoneAccountHandle(ComponentName.unflattenFromString(component)!!, accountId)
                val sub = context.getSystemService(TelephonyManager::class.java).getSubscriptionId(handle)
                if (sub != SubscriptionManager.INVALID_SUBSCRIPTION_ID) return sub
            } catch (_: Exception) {
            }
        }
        return accountId.toIntOrNull()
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
                arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.DATE, Telephony.Sms.SUBSCRIPTION_ID),
                "${Telephony.Sms.DATE} >= ? AND ${Telephony.Sms.DATE} < ?",
                arrayOf(start.toString(), end.toString()),
                null
            )?.use { c ->
                while (c.moveToNext()) {
                    list += MessageRecord(c.getString(0) ?: "", c.getLong(1), false, c.getIntOrNull(2))
                }
            }
            if (countMms) {
                // MMS의 date 컬럼은 초 단위
                resolver.query(
                    Telephony.Mms.Sent.CONTENT_URI,
                    arrayOf(Telephony.Mms._ID, Telephony.Mms.DATE, Telephony.Mms.SUBSCRIPTION_ID),
                    "${Telephony.Mms.DATE} >= ? AND ${Telephony.Mms.DATE} < ?",
                    arrayOf((start / 1000).toString(), (end / 1000).toString()),
                    null
                )?.use { c ->
                    while (c.moveToNext()) {
                        val id = c.getLong(0)
                        val address = if (withAddress) mmsRecipient(context, id) else ""
                        list += MessageRecord(address, c.getLong(1) * 1000, true, c.getIntOrNull(2))
                    }
                }
            }
            list
        } catch (e: Exception) {
            null
        }
    }

    private fun android.database.Cursor.getIntOrNull(i: Int): Int? = if (isNull(i)) null else getInt(i)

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
