package com.example.safeguardassistant

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.util.Locale

/**
 * Regras de preenchimento carregadas de um único arquivo:
 * `res/raw/fi_occupied.json`.
 *
 * Após o reset, só o perfil FI_OCCUPIED possui automação por regra.
 */
object FormFieldMapRules {

    private const val TAG = "FormFieldMap"
    private const val LONG_PHRASE_MIN = 18

    private fun resIdForProfile(profile: InspectionProfile): Int? = when (profile) {
        InspectionProfile.FI_OCCUPIED -> R.raw.fi_occupied
        else -> null
    }

    @Volatile
    private var cacheByResId: Map<Int, List<Rule>> = emptyMap()

    private data class Rule(
        val id: String,
        val priority: Int,
        val matchAll: List<String>,
        val clickText: String,
        val shortOptionExactLine: Boolean,
    )

    data class MatchResult(
        val id: String,
        val matchAll: List<String>,
        val clickText: String,
        val shortOptionExactLine: Boolean,
    )

    private fun loadRules(ctx: Context, resId: Int): List<Rule> {
        cacheByResId[resId]?.let { return it }
        val s = try {
            ctx.resources.openRawResource(resId).bufferedReader().use { it.readText() }
        } catch (e: Exception) {
            Log.e(TAG, "load form_field map", e)
            return emptyList()
        }
        val out = ArrayList<Rule>()
        val root = JSONObject(s)
        val arr = root.optJSONArray("mappings")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id", "rule_$i")
                val priority = o.optInt("priority", 0)
                val marr = o.optJSONArray("matchAll")
                if (marr == null) continue
                val matches = (0 until marr.length())
                    .map { marr.getString(it) }
                    .filter { it.isNotBlank() }
                val click = o.optString("clickText", "")
                if (matches.isEmpty() || click.isBlank()) continue
                out += Rule(
                    id = id,
                    priority = priority,
                    matchAll = matches,
                    clickText = click.trim(),
                    shortOptionExactLine = o.optBoolean("shortOptionExactLine", false),
                )
            }
        } else {
            // Fallback para o novo formato canônico (answers por pergunta).
            val answers = root.optJSONObject("answers")
            if (answers != null) {
                val keys = answers.keys()
                var idx = 0
                while (keys.hasNext()) {
                    val question = keys.next().trim()
                    val answer = answers.optString(question, "").trim()
                    if (question.isEmpty() || answer.isEmpty()) continue
                    out += Rule(
                        id = "fi_occupied_${idx++}",
                        priority = 0,
                        matchAll = listOf(question),
                        clickText = answer,
                        shortOptionExactLine = answer.length <= 2,
                    )
                }
            }
        }
        cacheByResId = cacheByResId + (resId to out)
        return out
    }

    fun findMatch(context: Context, visibleTexts: List<String>, profile: InspectionProfile): MatchResult? {
        if (visibleTexts.isEmpty()) return null
        val app = context.applicationContext
        val resId = resIdForProfile(profile) ?: return null
        val rules = loadRules(app, resId)
        if (rules.isEmpty()) return null

        val screenBlob = buildBlob(visibleTexts)
        val linesLower = visibleTexts.map { it.trim().lowercase(Locale.ROOT) }

        val candidates = candidateRules(
            rules = rules,
            visibleTexts = visibleTexts,
            linesLower = linesLower,
            screenBlob = screenBlob,
            requireOptionOnScreen = true,
        )
        if (candidates.isEmpty()) return null

        val best = candidates
            .minWith(
                compareBy<Rule>(
                    { anchorIndexForRule(it, linesLower, screenBlob) },
                )
                .thenByDescending { it.priority }
                .thenByDescending { it.matchAll.joinToString().length }
                .thenByDescending { it.id },
            )

        Log.d(
            TAG,
            "matched id=${best.id} clickText=${best.clickText} anchorLine=${anchorIndexForRule(best, linesLower, screenBlob)}",
        )
        return toMatchResult(best, linesLower, screenBlob)
    }

    /**
     * Match por âncora de pergunta, sem exigir opção visível.
     * Útil para campos TEXT/NUMBER e para casos em que OCR não capturou o rótulo da opção.
     */
    fun findMatchByQuestionOnly(
        context: Context,
        visibleTexts: List<String>,
        profile: InspectionProfile,
    ): MatchResult? {
        if (visibleTexts.isEmpty()) return null
        val app = context.applicationContext
        val resId = resIdForProfile(profile) ?: return null
        val rules = loadRules(app, resId)
        if (rules.isEmpty()) return null

        val screenBlob = buildBlob(visibleTexts)
        val linesLower = visibleTexts.map { it.trim().lowercase(Locale.ROOT) }
        val candidates = candidateRules(
            rules = rules,
            visibleTexts = visibleTexts,
            linesLower = linesLower,
            screenBlob = screenBlob,
            requireOptionOnScreen = false,
        )
        if (candidates.isEmpty()) return null
        val best = candidates
            .minWith(
                compareBy<Rule>(
                    { anchorIndexForRule(it, linesLower, screenBlob) },
                )
                    .thenByDescending { it.priority }
                    .thenByDescending { it.matchAll.joinToString().length }
                    .thenByDescending { it.id },
            )
        Log.d(
            TAG,
            "question-only matched id=${best.id} clickText=${best.clickText} anchorLine=${anchorIndexForRule(best, linesLower, screenBlob)}",
        )
        return toMatchResult(best, linesLower, screenBlob)
    }

    /**
     * Todas as regras candidatas, ordenadas (a mesma ordem que [findMatch] – primeiro = mais prioritária
     * para a mesma tela: âncora Y, [priority], especificidade).
     */
    fun findAllMatchResults(
        context: Context,
        visibleTexts: List<String>,
        profile: InspectionProfile,
    ): List<MatchResult> {
        if (visibleTexts.isEmpty()) return emptyList()
        val app = context.applicationContext
        val resId = resIdForProfile(profile) ?: return emptyList()
        val rules = loadRules(app, resId)
        if (rules.isEmpty()) return emptyList()

        val screenBlob = buildBlob(visibleTexts)
        val linesLower = visibleTexts.map { it.trim().lowercase(Locale.ROOT) }

        val candidates = candidateRules(
            rules = rules,
            visibleTexts = visibleTexts,
            linesLower = linesLower,
            screenBlob = screenBlob,
            requireOptionOnScreen = true,
        )
        if (candidates.isEmpty()) return emptyList()

        return candidates
            .sortedWith(
                compareBy<Rule>(
                    { anchorIndexForRule(it, linesLower, screenBlob) },
                )
                    .thenByDescending { it.priority }
                    .thenByDescending { it.matchAll.joinToString().length }
                    .thenByDescending { it.id },
            )
            .map { toMatchResult(it, linesLower, screenBlob) }
    }

    private fun candidateRules(
        rules: List<Rule>,
        visibleTexts: List<String>,
        linesLower: List<String>,
        screenBlob: String,
        requireOptionOnScreen: Boolean,
    ): List<Rule> = rules.asSequence()
        .filter { r -> r.matchAll.all { phrase -> phraseMatchesScreen(phrase, linesLower, screenBlob) } }
        .filter { r -> !requireOptionOnScreen || optionOnScreen(r.clickText, visibleTexts, r) }
        .toList()

    private fun toMatchResult(
        best: Rule,
        linesLower: List<String>,
        screenBlob: String,
    ): MatchResult = MatchResult(
        id = best.id,
        matchAll = best.matchAll,
        clickText = best.clickText,
        shortOptionExactLine = best.shortOptionExactLine,
    )

    fun findAnswer(context: Context, visibleTexts: List<String>, profile: InspectionProfile): String? =
        findMatch(context, visibleTexts, profile)?.clickText

    private fun buildBlob(texts: List<String>) =
        texts.joinToString(" | ").lowercase(Locale.ROOT)

    /**
     * Índice da **primeira** linha (ordem = pré-ordem a11y) em que a frase aparece.
     * Frases longas: primeira linha onde o *join* 0..i ainda contém a frase.
     */
    private fun firstOccurrenceLineIndex(phrase: String, linesLower: List<String>, screenBlob: String): Int {
        val p = phrase.trim().lowercase(Locale.ROOT)
        if (p.isEmpty()) return Int.MAX_VALUE
        if (p.length >= LONG_PHRASE_MIN) {
            if (!screenBlob.contains(p)) return Int.MAX_VALUE
            val acc = StringBuilder()
            for (i in linesLower.indices) {
                if (i > 0) acc.append(" | ")
                acc.append(linesLower[i])
                if (acc.toString().contains(p)) return i
            }
            return Int.MAX_VALUE
        }
        for (i in linesLower.indices) {
            if (linesLower[i].contains(p)) return i
        }
        return Int.MAX_VALUE
    }

    private fun anchorIndexForRule(rule: Rule, linesLower: List<String>, screenBlob: String): Int {
        if (rule.matchAll.isEmpty()) return Int.MAX_VALUE
        return rule.matchAll.minOf { firstOccurrenceLineIndex(it, linesLower, screenBlob) }
    }

    /**
     * Frases curtas têm de aparecer numa **linha** lida (evita combinar palavras de sítios diferentes).
     * Frases longas podem usar o blob completo (perguntas que se partem em vários nós).
     */
    private fun phraseMatchesScreen(phrase: String, linesLower: List<String>, screenBlob: String): Boolean {
        val p = phrase.trim().lowercase(Locale.ROOT)
        if (p.isEmpty()) return false
        if (p.length >= LONG_PHRASE_MIN) {
            return screenBlob.contains(p) || linesLower.any { line -> line.contains(p) }
        }
        return linesLower.any { line -> line.contains(p) }
    }

    private fun optionOnScreen(click: String, visibleTexts: List<String>, rule: Rule): Boolean {
        if (click.isEmpty()) return false
        if (click.length <= 2 || rule.shortOptionExactLine) {
            if (visibleTexts.any { it.trim().equals(click, ignoreCase = true) }) return true
            if (click.length > 2) {
                // Opção de uma linha que contém o rótulo completo (p.ex. chip)
                return visibleTexts.any { it.trim().contains(click, ignoreCase = true) }
            }
            return false
        }
        for (line in visibleTexts) {
            val t = line.trim()
            if (t.equals(click, ignoreCase = true)) return true
            if (t.contains(click, ignoreCase = true) || click.contains(t, ignoreCase = true) && t.length > 1) {
                if (t.length in click.length - 1..click.length + 2) return true
            }
        }
        return visibleTexts.any { it.contains(click, ignoreCase = true) }
    }

    @Suppress("unused")
    fun clearCache() {
        cacheByResId = emptyMap()
    }
}
