package com.example.usagewidget

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * 유심 하나 = 프로필 하나. 유심은 안드로이드가 유심마다 붙이는 subscriptionId로 구분
 * (같은 유심을 다시 끼우면 같은 번호).
 */
data class SimProfile(
    val id: String,
    val subId: Int,
    val name: String,
    /** "KR", "JP" 등. 전화 권한이 없으면 null */
    val country: String?,
    val plan: PlanSettings,
    /** 새 유심이 감지돼 자동으로 만든 뒤 아직 요금제를 저장하지 않았으면 false */
    val configured: Boolean,
    /** 사용자가 이름을 직접 바꿨으면 통신사 이름으로 덮어쓰지 않음 */
    val nameEdited: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
) {
    val label: String get() = if (country.isNullOrBlank()) name else "$name ($country)"

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("subId", subId).put("name", name).put("country", country)
        .put("plan", plan.toJson()).put("configured", configured)
        .put("nameEdited", nameEdited).put("createdAt", createdAt)

    companion object {
        fun fromJson(o: JSONObject) = SimProfile(
            id = o.getString("id"),
            subId = o.optInt("subId", -1),
            name = o.optString("name", "유심"),
            country = o.optString("country").takeIf { it.isNotEmpty() && it != "null" },
            plan = PlanSettings.fromJson(o.getJSONObject("plan")),
            configured = o.optBoolean("configured", true),
            nameEdited = o.optBoolean("nameEdited", false),
            createdAt = o.optLong("createdAt", 0L),
        )
    }
}

/** [start, 다음 구간 start) 동안 데이터를 쓴 유심 */
data class Segment(val start: Long, val profileId: String)

data class ProfileState(val profiles: List<SimProfile>, val timeline: List<Segment>) {

    /** 지금 데이터를 쓰고 있는 유심의 프로필 */
    val activeId: String? get() = timeline.lastOrNull()?.profileId
    val active: SimProfile? get() = profile(activeId) ?: profiles.firstOrNull()

    fun profile(id: String?): SimProfile? = profiles.find { it.id == id }

    fun withProfile(p: SimProfile): ProfileState =
        if (profiles.any { it.id == p.id }) copy(profiles = profiles.map { if (it.id == p.id) p else it })
        else copy(profiles = profiles + p)

    /** 프로필만 지우고 기록 구간은 남김 → 그 기간 사용량이 다른 유심으로 넘어가지 않음 */
    fun withoutProfile(id: String): ProfileState = copy(profiles = profiles.filterNot { it.id == id })

    private val knownSubIds: Set<Int> get() = profiles.map { it.subId }.filter { it >= 0 }.toSet()

    /** 시각 t에 데이터를 쓰던 유심 프로필 */
    fun ownerOf(t: Long): String? = timeline.lastOrNull { it.start <= t }?.profileId ?: timeline.firstOrNull()?.profileId

    /** [from, to) 중 이 프로필이 데이터를 쓰던 구간들 */
    fun intervals(profileId: String, from: Long, to: Long): List<Pair<Long, Long>> {
        if (from >= to) return emptyList()
        return timeline.mapIndexedNotNull { i, seg ->
            if (seg.profileId != profileId) return@mapIndexedNotNull null
            val segStart = if (i == 0) Long.MIN_VALUE else seg.start
            val segEnd = timeline.getOrNull(i + 1)?.start ?: Long.MAX_VALUE
            val a = maxOf(from, segStart)
            val b = minOf(to, segEnd)
            if (a < b) a to b else null
        }
    }

    /**
     * 통화·문자 한 건이 이 프로필 것인지.
     * 기록에 유심 번호가 있고 그게 아는 유심이면 그걸로 판단(듀얼심도 정확),
     * 없거나 모르는 번호면 그 시각에 쓰던 유심으로 판단.
     */
    fun owns(profile: SimProfile, recordSubId: Int?, time: Long): Boolean {
        if (recordSubId != null && recordSubId >= 0 && recordSubId in knownSubIds) return recordSubId == profile.subId
        return ownerOf(time) == profile.id
    }

    fun toJson(): JSONObject = JSONObject()
        .put("profiles", JSONArray().apply { profiles.forEach { put(it.toJson()) } })
        .put("timeline", JSONArray().apply {
            timeline.forEach { put(JSONObject().put("start", it.start).put("profile", it.profileId)) }
        })

    companion object {
        val EMPTY = ProfileState(emptyList(), emptyList())

        fun fromJson(o: JSONObject): ProfileState {
            val ps = o.optJSONArray("profiles") ?: JSONArray()
            val tl = o.optJSONArray("timeline") ?: JSONArray()
            return ProfileState(
                (0 until ps.length()).map { SimProfile.fromJson(ps.getJSONObject(it)) },
                (0 until tl.length()).map {
                    val s = tl.getJSONObject(it)
                    Segment(s.getLong("start"), s.getString("profile"))
                }.sortedBy { it.start },
            )
        }
    }
}

object ProfileStore {
    private const val PREFS = "sim_profiles"
    private const val KEY = "state"

    @Synchronized
    fun load(context: Context): ProfileState {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
            ?: return ProfileState.EMPTY
        return runCatching { ProfileState.fromJson(JSONObject(raw)) }.getOrDefault(ProfileState.EMPTY)
    }

    @Synchronized
    fun update(context: Context, f: (ProfileState) -> ProfileState): ProfileState {
        val next = f(load(context))
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY, next.toJson().toString()).commit()
        return next
    }
}
