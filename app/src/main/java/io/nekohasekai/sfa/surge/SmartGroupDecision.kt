package io.nekohasekai.sfa.surge

import org.json.JSONArray
import org.json.JSONObject

data class SmartPriorityRule(
    val pattern: String,
    val regex: Regex,
    val factor: Double,
)

data class SmartGroupConfig(
    val tag: String,
    val probeTag: String,
    val members: List<String>,
    val weights: Map<String, Double>,
    val toleranceMs: Int = SmartGroupDecision.DEFAULT_TOLERANCE_MS,
    val intervalSeconds: Int = SmartGroupDecision.DEFAULT_INTERVAL_SECONDS,
) {
    fun toJson(): JSONObject {
        val weightsJson = JSONObject()
        weights.forEach { (member, factor) -> weightsJson.put(member, factor) }
        return obj(
            "tag" to tag,
            "probeTag" to probeTag,
            "members" to members,
            "weights" to weightsJson,
            "toleranceMs" to toleranceMs,
            "intervalSeconds" to intervalSeconds,
        )
    }

    companion object {
        fun fromJson(json: JSONObject): SmartGroupConfig {
            val membersArray = json.getJSONArray("members")
            val members = (0 until membersArray.length()).map { membersArray.getString(it) }
            val weightsObj = json.optJSONObject("weights") ?: JSONObject()
            val weights = linkedMapOf<String, Double>()
            for (member in members) {
                val factor = weightsObj.optDouble(member, 1.0)
                weights[member] = if (factor.isFinite() && factor > 0.0) factor else 1.0
            }
            return SmartGroupConfig(
                tag = json.getString("tag"),
                probeTag = json.getString("probeTag"),
                members = members,
                weights = weights,
                toleranceMs = json.optInt("toleranceMs", SmartGroupDecision.DEFAULT_TOLERANCE_MS).coerceAtLeast(0),
                intervalSeconds = json.optInt("intervalSeconds", SmartGroupDecision.DEFAULT_INTERVAL_SECONDS).coerceAtLeast(15),
            )
        }
    }
}

/**
 * Pure weighted-latency selection for Surge `smart` groups.
 *
 * Each healthy member's score is `delayMs * factor`, where `factor` comes from the first matching
 * `policy-priority` regex (default `1.0`). Lower scores win; a healthy current selection stays
 * selected unless the best alternative improves on it by more than `toleranceMs`.
 */
object SmartGroupDecision {
    const val DEFAULT_TOLERANCE_MS = 50
    const val DEFAULT_INTERVAL_SECONDS = 60

    data class Result(
        val next: String?,
        val reason: String,
        val best: String?,
        val scores: Map<String, Double>,
    )

    fun parsePolicyPriority(raw: String, line: Int): List<SmartPriorityRule> {
        if (raw.isBlank()) SurgeSyntax.fail(line, "empty policy-priority")
        val rules = mutableListOf<SmartPriorityRule>()
        for (segment in raw.split(';')) {
            val trimmed = segment.trim()
            if (trimmed.isEmpty()) continue
            val sep = trimmed.lastIndexOf(':')
            if (sep <= 0 || sep == trimmed.lastIndex) SurgeSyntax.fail(line, "invalid policy-priority entry")
            val pattern = trimmed.substring(0, sep).trim()
            if (pattern.isEmpty()) SurgeSyntax.fail(line, "invalid policy-priority regex")
            val regex = try {
                Regex(pattern)
            } catch (_: Exception) {
                SurgeSyntax.fail(line, "invalid policy-priority regex")
            }
            val factor = trimmed.substring(sep + 1).trim().toDoubleOrNull()
            if (factor == null || !factor.isFinite() || factor <= 0.0) {
                SurgeSyntax.fail(line, "policy-priority factor must be positive")
            }
            rules.add(SmartPriorityRule(pattern, regex, factor))
        }
        if (rules.isEmpty()) SurgeSyntax.fail(line, "empty policy-priority")
        return rules
    }

    fun memberWeights(members: List<String>, rules: List<SmartPriorityRule>): Map<String, Double> {
        val weights = linkedMapOf<String, Double>()
        for (member in members) {
            weights[member] = rules.firstOrNull { it.regex.containsMatchIn(member) }?.factor ?: 1.0
        }
        return weights
    }

    /** Highest-priority (lowest factor) member for initial selection, breaking ties by declaration order. */
    fun defaultMember(members: List<String>, weights: Map<String, Double>): String = members.minBy { weights[it] ?: 1.0 }

    fun evaluate(config: SmartGroupConfig, current: String, delays: Map<String, Int>): Result {
        val scores = linkedMapOf<String, Double>()
        for (member in config.members) {
            val delay = delays[member]
            if (delay != null && delay > 0) {
                val weight = config.weights[member] ?: 1.0
                scores[member] = delay * weight
            }
        }
        if (scores.isEmpty()) {
            return Result(null, "all_unavailable", null, emptyMap())
        }
        val best = config.members
            .filter { it in scores }
            .minWith(compareBy<String> { scores.getValue(it) }.thenBy { config.weights[it] ?: 1.0 })
        val bestScore = scores.getValue(best)
        val currentScore = scores[current]
        if (currentScore == null) {
            return Result(if (best == current) null else best, "switched_unavailable", best, scores)
        }
        if (best == current) {
            return Result(null, "best", best, scores)
        }
        if (currentScore - bestScore <= config.toleranceMs.toDouble() + 1e-6) {
            return Result(null, "within_tolerance", best, scores)
        }
        return Result(best, "switched_better_score", best, scores)
    }

    fun toJsonArray(configs: List<SmartGroupConfig>): JSONArray = JSONArray(configs.map { it.toJson() })
}
