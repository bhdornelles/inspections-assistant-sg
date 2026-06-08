package com.example.safeguardassistant.form

import android.content.Context
import com.example.safeguardassistant.InspectionProfile
import com.example.safeguardassistant.R
import org.json.JSONObject
import java.util.Locale

enum class ResolvedInputKind {
    RADIO,
    TEXT,
    DROPDOWN_MODAL,
}

data class ResolvedAnswer(
    val questionKey: String,
    val answer: String,
    val kind: ResolvedInputKind,
    val confidence: Float,
)

/**
 * Match fuzzy pergunta → resposta no JSON canônico (sem exigir opção visível).
 */
object AnswerResolver {

    @Volatile
    private var cachedRules: List<RuleEntry>? = null

    private data class RuleEntry(
        val key: String,
        val answer: String,
        val normalizedKey: String,
        val tokens: Set<String>,
    )

    fun resolve(
        context: Context,
        profile: InspectionProfile,
        block: QuestionBlockF,
    ): ResolvedAnswer? {
        if (profile != InspectionProfile.FI_OCCUPIED) return null
        val rules = loadRules(context) ?: return null
        val qNorm = normalize(block.questionText)
        if (qNorm.isEmpty() || qNorm == "[unknown question]") return null

        rules.firstOrNull { it.normalizedKey == qNorm }?.let {
            return toResolved(it, block, 1f)
        }
        rules.firstOrNull { qNorm.contains(it.normalizedKey) || it.normalizedKey.contains(qNorm) }
            ?.let { return toResolved(it, block, 0.88f) }

        val qTokens = tokenize(qNorm)
        var best: RuleEntry? = null
        var bestScore = 0f
        for (rule in rules) {
            val score = tokenOverlap(qTokens, rule.tokens)
            if (score > bestScore) {
                bestScore = score
                best = rule
            }
        }
        if (best != null && bestScore >= 0.7f) {
            return toResolved(best, block, bestScore)
        }
        return null
    }

    private fun toResolved(
        rule: RuleEntry,
        block: QuestionBlockF,
        confidence: Float,
    ): ResolvedAnswer {
        val kind = when {
            block.inputType == InputType.TEXT || block.inputType == InputType.NUMBER ||
                block.inputType == InputType.DATE -> ResolvedInputKind.TEXT
            block.inputType == InputType.DROPDOWN ||
                block.ocrLinesInBand.any { normalize(it.text) == "select" } ||
                looksLikeModalQuestion(rule.key) -> ResolvedInputKind.DROPDOWN_MODAL
            else -> ResolvedInputKind.RADIO
        }
        return ResolvedAnswer(
            questionKey = rule.key,
            answer = rule.answer,
            kind = kind,
            confidence = confidence,
        )
    }

    private fun looksLikeModalQuestion(key: String): Boolean {
        val k = key.lowercase(Locale.ROOT)
        return k.contains("do any of the following") ||
            k.contains("roof conditions") ||
            k.contains("lawn/yard conditions") ||
            k.contains("exterior conditions")
    }

    private fun loadRules(context: Context): List<RuleEntry>? {
        cachedRules?.let { return it }
        val raw = runCatching {
            context.applicationContext.resources
                .openRawResource(R.raw.fi_occupied)
                .bufferedReader()
                .use { it.readText() }
        }.getOrNull() ?: return null
        val root = JSONObject(raw)
        val answers = root.optJSONObject("answers") ?: return null
        val out = ArrayList<RuleEntry>()
        val keys = answers.keys()
        while (keys.hasNext()) {
            val key = keys.next().trim()
            val answer = answers.optString(key, "").trim()
            if (key.isEmpty() || answer.isEmpty()) continue
            val n = normalize(key)
            out += RuleEntry(
                key = key,
                answer = answer,
                normalizedKey = n,
                tokens = tokenize(n),
            )
        }
        cachedRules = out
        return out
    }

    private fun normalize(s: String): String =
        s.substringBefore("@@")
            .replace("\n", " ")
            .trim()
            .lowercase(Locale.ROOT)
            .replace(Regex("\\s+"), " ")

    private fun tokenize(s: String): Set<String> =
        s.split(Regex("\\W+"))
            .map { it.trim() }
            .filter { it.length > 2 }
            .toSet()

    private fun tokenOverlap(a: Set<String>, b: Set<String>): Float {
        if (a.isEmpty() || b.isEmpty()) return 0f
        val inter = a.intersect(b).size.toFloat()
        val union = (a + b).size.toFloat()
        return inter / union
    }
}
