package com.example.safeguardassistant.form

import android.content.Context
import com.example.safeguardassistant.FormFillHeuristics
import com.example.safeguardassistant.InspectionProfile
import com.example.safeguardassistant.MyAccessibilityService
import com.example.safeguardassistant.NextQuestionNavigation
import com.example.safeguardassistant.OcrTextExtractor

sealed class FormStepResult {
    data class Clicked(val label: String, val modalOpen: Boolean) : FormStepResult()
    data object CardAdvanced : FormStepResult()
    data object NoAction : FormStepResult()
    data class StopWithMessage(val message: String) : FormStepResult()
}

/**
 * Loop badge-first: Required RED (top→bottom) → resolver JSON → ação → scroll.
 */
object FormFillPipeline {

    fun runOneFormStep(
        appContext: Context,
        profile: InspectionProfile,
        service: MyAccessibilityService,
        ocrLines: List<OcrTextExtractor.OcrTextLine>,
        readLinesForRules: List<String>,
        bitmap: android.graphics.Bitmap?,
        bitmapW: Int,
        bitmapH: Int,
        @Suppress("UNUSED_PARAMETER") fullScreenBlob: String,
        isApplyModalOpen: Boolean,
        onFeedback: (String, Long) -> Unit,
    ): FormStepResult {
        if (readLinesForRules.isEmpty()) return FormStepResult.NoAction

        val w = bitmapW.coerceAtLeast(1)
        val h = bitmapH.coerceAtLeast(1)
        val blocks = BadgeScanner.scan(ocrLines, bitmap, w, h)
        if (blocks.isEmpty()) return FormStepResult.NoAction

        FormPipelineLog.mode(profile.name, observeOnly = false, strictLearnedMode = false)
        FormPipelineLog.screen(0, ocrLines.size, blocks.size)
        blocks.forEachIndexed { i, b -> FormPipelineLog.block(i, b) }

        if (isApplyModalOpen && service.clickByText("Apply")) {
            FormPipelineLog.action("Flow", "modal Apply clicked", FormPipelineLog.SRC_ORCHESTRATOR_APPLY)
            return FormStepResult.Clicked("Apply", true)
        }

        val hasRed = BadgeScanner.hasRedPending(blocks)
        if (FormFillHeuristics.shouldStopAtCommentsSection(readLinesForRules) && !hasRed) {
            return FormStepResult.StopWithMessage("Comments / check-out: fim de automação.")
        }

        val pending = BadgeScanner.pendingRedTopToBottom(blocks)
        if (pending.isEmpty()) {
            return scrollForward(service, appContext, bitmap, blocks.size)
        }

        if (isApplyModalOpen) {
            if (readLinesForRules.any { it.contains("How was new address", true) && it.contains("verif", true) }) {
                return FormStepResult.StopWithMessage("Pergunta condicional de endereço no modal — revisão manual.")
            }
            if (readLinesForRules.any { it.contains("Why were you unable to complete this inspection", true) }) {
                return FormStepResult.StopWithMessage("Pergunta condicional 'why unable' — revisão manual.")
            }
        }

        for (target in pending) {
            FormPipelineLog.action(
                "BADGE",
                "RED q=\"${target.questionText.take(64)}\" y=${target.bounds.top}",
                FormPipelineLog.SRC_PIPELINE,
            )
            val resolved = AnswerResolver.resolve(appContext, profile, target)
            if (resolved == null) {
                FormPipelineLog.action(
                    "Flow",
                    "no JSON answer for q=${target.questionText.take(48)}",
                    FormPipelineLog.SRC_ABSTAIN,
                )
                continue
            }
            FormPipelineLog.decision(
                target.id,
                resolved.questionKey,
                resolved.answer,
                "json_match kind=${resolved.kind}",
                resolved.confidence,
                source = FormPipelineLog.SRC_RULE_JSON,
            )
            val result = BlockActionRunner.execute(
                appContext, service, target, resolved, profile, bitmap, onFeedback,
            )
            FormPipelineLog.verification(result.success, result.detail)
            if (result.success) {
                return FormStepResult.Clicked(resolved.answer, isApplyModalOpen)
            }
            // Falha real num RED com regra — não tentar outras perguntas no mesmo ecrã
            // (evita alternar Change of Address ↔ Are you able… no mesmo ciclo).
            FormPipelineLog.action(
                "Flow",
                "action failed on RED q=${target.questionText.take(48)} -> hold screen",
                FormPipelineLog.SRC_GUARD,
            )
            return FormStepResult.NoAction
        }

        // RED visível mas nenhuma ação teve sucesso — não scrollar (retry no próximo ciclo).
        if (hasRed) {
            FormPipelineLog.action(
                "Flow",
                "RED pending on screen but action failed -> hold",
                FormPipelineLog.SRC_GUARD,
            )
            return FormStepResult.NoAction
        }
        return scrollForward(service, appContext, bitmap, blocks.size)
    }

    private fun scrollForward(
        service: MyAccessibilityService,
        appContext: Context,
        bitmap: android.graphics.Bitmap?,
        blockCount: Int,
    ): FormStepResult {
        FormPipelineLog.action(
            "Flow",
            "no RED on screen ($blockCount blocks) -> scroll down",
            FormPipelineLog.SRC_SCROLL,
        )
        if (service.performScrollForward()) return FormStepResult.CardAdvanced
        if (NextQuestionNavigation.moveToNextQuestion(appContext, service, bitmap)) {
            return FormStepResult.CardAdvanced
        }
        return FormStepResult.NoAction
    }
}
