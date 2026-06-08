package com.example.safeguardassistant.form

import android.content.Context
import com.example.safeguardassistant.FormFieldMapRules
import com.example.safeguardassistant.InspectionProfile
import java.util.Locale

sealed class RuleResolution {
    data class Matched(
        val ruleId: String,
        val answer: RuleAnswer,
        val formMatch: FormFieldMapRules.MatchResult? = null,
    ) : RuleResolution()

    data class Manual(
        val reason: String,
    ) : RuleResolution()

    data object None : RuleResolution()
}

/**
 * Regras conservadoras (condicionais, evidência) + [FormFieldMapRules] por fatia de texto.
 */
object FormRuleEngine {

    fun resolve(
        context: Context,
        profile: InspectionProfile,
        block: QuestionBlockF,
        lineSlice: List<String>,
        fullScreenBlob: String,
    ): RuleResolution {
        val b = block.normalizedQuestion
        val full = fullScreenBlob.lowercase(Locale.ROOT)

        if (b.contains("how was new address", ignoreCase = true) || full.contains("how was new address verified", ignoreCase = true)) {
            return RuleResolution.Manual("Pergunta condicional de verificação de endereço — requer revisão explícita.")
        }
        if (b.contains("why were you unable to complete", ignoreCase = true) || full.contains("why were you unable to complete this inspection", ignoreCase = true)) {
            return RuleResolution.Manual("Pergunta condicional após 'unable to complete' — requer revisão explícita.")
        }
        val strict = FormFieldMapRules.findMatch(context, lineSlice, profile)
        if (strict != null) {
            return RuleResolution.Matched("json_${strict.id}", RuleAnswer.ClickOption(strict.clickText), strict)
        }
        val questionOnly = FormFieldMapRules.findMatchByQuestionOnly(context, lineSlice, profile) ?: return RuleResolution.None
        val answer = when (block.inputType) {
            InputType.TEXT, InputType.NUMBER, InputType.DATE -> RuleAnswer.TypeText(questionOnly.clickText)
            InputType.UNKNOWN -> {
                if (looksLikeFreeTextAnswer(questionOnly.clickText)) {
                    RuleAnswer.TypeText(questionOnly.clickText)
                } else {
                    RuleAnswer.ClickOption(questionOnly.clickText)
                }
            }
            else -> RuleAnswer.ClickOption(questionOnly.clickText)
        }
        return RuleResolution.Matched("json_qonly_${questionOnly.id}", answer, questionOnly)
    }

    private fun looksLikeFreeTextAnswer(value: String): Boolean {
        val v = value.trim()
        if (v.isEmpty()) return false
        if (v.any { it.isDigit() }) return true
        if (v.length >= 18) return true
        if (v.contains(",")) return true
        return v.contains(' ') && v.length >= 7
    }
}
