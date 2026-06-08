package com.example.safeguardassistant.form

import android.content.Context
import com.example.safeguardassistant.FormFillPolicies
import com.example.safeguardassistant.MyAccessibilityService
import com.example.safeguardassistant.R
import com.example.safeguardassistant.UiClickSafety
import android.graphics.Rect
import kotlin.math.max
import kotlin.math.min
import java.util.concurrent.TimeUnit

object FormActionExecutor {

    private const val TAG = "FormActionExecutor"
    private const val POST_ACTION_MS = 240L
    private const val POST_ACTION_RETRY_MS = 120L

    data class ExecResult(
        val success: Boolean,
        val detail: String,
    )

    fun execute(
        appContext: Context,
        service: MyAccessibilityService,
        plan: PlannedAction,
        profile: com.example.safeguardassistant.InspectionProfile,
        lineSlice: List<String>,
        isApplyModalOpen: Boolean,
        onFeedback: (String, Long) -> Unit,
    ): ExecResult = when (plan) {
        is PlannedAction.TapOptionInBlock -> executeTapInBlock(
            appContext, service, plan, profile, lineSlice, isApplyModalOpen, onFeedback,
        )
        is PlannedAction.TypeInBlock -> executeType(
            appContext, service, plan, profile, onFeedback,
        )
        is PlannedAction.NextScreen, is PlannedAction.ScrollForward, is PlannedAction.ManualReview, is PlannedAction.NoOp -> ExecResult(
            false,
            "not executed here",
        )
    }

    private fun executeTapInBlock(
        appContext: Context,
        service: MyAccessibilityService,
        plan: PlannedAction.TapOptionInBlock,
        profile: com.example.safeguardassistant.InspectionProfile,
        lineSlice: List<String>,
        isApplyModalOpen: Boolean,
        onFeedback: (String, Long) -> Unit,
    ): ExecResult {
        val block = plan.block
        val click = plan.optionLabel.trim()
        val match = plan.formMatch
        val policy = FormFillPolicies.forProfile(appContext, profile)
        val trustRequiredRed = shouldTrustRequiredRed(block, profile, appContext)
        val a11yState = "${block.answerState} answered=${block.answered} reason=${block.answerReason}"
        val visual = evaluateVisualPreflight(block, trustRequiredRed)
        val liveA11yMarked = hasLiveMarkedNodeInBlock(service, block.bounds)
        val skipLiveMarked = liveA11yMarked && !trustRequiredRed
        val skipVisualUnknown = visual.state == AnswerStateDetector.VisualGuardState.UNKNOWN && !trustRequiredRed
        val finalState = when {
            block.answered || block.answerState != AnswerStatus.UNANSWERED -> "SKIP_A11Y"
            skipLiveMarked -> "SKIP_A11Y_LIVE_MARKED"
            visual.state == AnswerStateDetector.VisualGuardState.ANSWERED -> "SKIP_VISUAL_ANSWERED"
            skipVisualUnknown -> "SKIP_VISUAL_UNKNOWN"
            trustRequiredRed -> "ALLOW_REQUIRED_RED"
            else -> "ALLOW_UNANSWERED"
        }
        FormPipelineLog.action(
            "Guard",
            "a11y state: $a11yState | visual state: ${visual.state}(${visual.reason}) | final state: $finalState",
            "guard",
        )
        FormPipelineLog.preflight(
            blockId = block.id,
            a11yState = a11yState,
            visualState = visual.state.name,
            visualReason = visual.reason,
            result = finalState,
        )
        if (block.answered || block.answerState != AnswerStatus.UNANSWERED ||
            skipLiveMarked ||
            visual.state == AnswerStateDetector.VisualGuardState.ANSWERED ||
            skipVisualUnknown
        ) {
            FormPipelineLog.action(
                "TapOption",
                "visual guard blocked action -> skip block=${block.id}",
                "guard",
            )
            return ExecResult(false, "visual guard blocked action")
        }
        val strictAnchors = buildStrictQuestionAnchors(block, lineSlice)
        val strictAssessment = service.assessMappedRuleClick(
            questionMatchAll = strictAnchors,
            targetClickText = click,
            neverOverwriteExisting = policy.neverOverwriteExisting,
        )
        val allowRequiredRedBypass = trustRequiredRed &&
            (plan.ocrLine != null || !plan.block.bounds.isEmpty)
        if (!strictAssessment.canClick && !allowRequiredRedBypass) {
            FormPipelineLog.action(
                "TapOption",
                "strict block assessment blocked: ${strictAssessment.log}",
                "a11y",
            )
            return ExecResult(false, strictAssessment.log)
        } else if (!strictAssessment.canClick && allowRequiredRedBypass) {
            FormPipelineLog.action(
                "TapOption",
                "strict assessment bypassed for required-red target: ${strictAssessment.log}",
                "guard",
            )
        }
        if (match != null) {
            val a = service.assessMappedRuleClick(
                match.matchAll,
                click,
                neverOverwriteExisting = policy.neverOverwriteExisting,
            )
            if (!a.canClick) {
                if (!allowRequiredRedBypass) {
                    FormPipelineLog.action("TapOption", "assess blocked: ${a.log}", "a11y")
                    return ExecResult(false, a.log)
                }
                FormPipelineLog.action(
                    "TapOption",
                    "mapped assess bypassed for required-red target: ${a.log}",
                    "guard",
                )
            }
        } else {
            if (!UiClickSafety.shouldAttemptClick(click, lineSlice)) {
                return ExecResult(false, "not safe: $click")
            }
        }
        val before = service.snapshotSignature()
        var ok = false
        if (plan.ocrLine != null && plan.percentX >= 0f && plan.percentY >= 0f) {
            FormPipelineLog.action("TapOption", "OCR % ${plan.percentX} ${plan.percentY} rule=${plan.ruleId}", "ocr")
            ok = service.tapByPercent(plan.percentX, plan.percentY)
        } else {
            val anc = match?.matchAll?.filter { it.isNotBlank() }?.take(3)
                ?: listOf(block.questionText)
            FormPipelineLog.action("TapOption", "a11y near-question $click rule=${plan.ruleId}", "a11y")
            ok = service.clickByTextNearQuestion(click, anc)
        }
        if (!ok && isApplyModalOpen) {
            ok = service.clickByTextInApplyModal(click) || service.clickByText(click)
        }
        if (!ok && trustRequiredRed) {
            ok = retryRequiredRedTap(service, plan, click)
        }
        if (!ok) {
            return ExecResult(false, "gesture/click not accepted")
        }
        sleep(POST_ACTION_MS)
        var after = service.snapshotSignature()
        if (after == before) {
            sleep(POST_ACTION_RETRY_MS)
            after = service.snapshotSignature()
        }
        var liveMarkedAfterTap = hasLiveMarkedNodeInBlock(service, block.bounds)
        if (after == before && !liveMarkedAfterTap && trustRequiredRed) {
            val retried = retryRequiredRedTap(service, plan, click)
            if (retried) {
                sleep(POST_ACTION_RETRY_MS)
                after = service.snapshotSignature()
                liveMarkedAfterTap = hasLiveMarkedNodeInBlock(service, block.bounds)
            }
        }
        val good = (after != before) ||
            liveMarkedAfterTap ||
            (isApplyModalOpen && ok)
        if (good) {
            onFeedback(
                appContext.getString(
                    R.string.feedback_orchestration_rule_action,
                    block.questionText.take(40),
                    "tap:$click",
                ),
                2600L,
            )
        }
        return ExecResult(
            good,
            if (good) {
                when {
                    after != before -> "tap accepted: screen changed"
                    liveMarkedAfterTap -> "tap accepted: a11y node marked in block"
                    else -> "tap accepted"
                }
            } else {
                "no screen change after tap"
            },
        )
    }

    private fun executeType(
        appContext: Context,
        service: MyAccessibilityService,
        plan: PlannedAction.TypeInBlock,
        profile: com.example.safeguardassistant.InspectionProfile,
        onFeedback: (String, Long) -> Unit,
    ): ExecResult {
        val trustRequiredRed = shouldTrustRequiredRed(plan.block, profile, appContext)
        val a11yState = "${plan.block.answerState} answered=${plan.block.answered} reason=${plan.block.answerReason}"
        val visual = evaluateVisualPreflight(plan.block, trustRequiredRed)
        val liveA11yMarked = hasLiveMarkedNodeInBlock(service, plan.block.bounds)
        val skipLiveMarked = liveA11yMarked && !trustRequiredRed
        val skipVisualUnknown = visual.state == AnswerStateDetector.VisualGuardState.UNKNOWN && !trustRequiredRed
        val finalState = when {
            plan.block.answered || plan.block.answerState != AnswerStatus.UNANSWERED -> "SKIP_A11Y"
            skipLiveMarked -> "SKIP_A11Y_LIVE_MARKED"
            visual.state == AnswerStateDetector.VisualGuardState.ANSWERED -> "SKIP_VISUAL_ANSWERED"
            skipVisualUnknown -> "SKIP_VISUAL_UNKNOWN"
            trustRequiredRed -> "ALLOW_REQUIRED_RED"
            else -> "ALLOW_UNANSWERED"
        }
        FormPipelineLog.action(
            "Guard",
            "a11y state: $a11yState | visual state: ${visual.state}(${visual.reason}) | final state: $finalState",
            "guard",
        )
        FormPipelineLog.preflight(
            blockId = plan.block.id,
            a11yState = a11yState,
            visualState = visual.state.name,
            visualReason = visual.reason,
            result = finalState,
        )
        if (plan.block.answered || plan.block.answerState != AnswerStatus.UNANSWERED ||
            skipLiveMarked ||
            visual.state == AnswerStateDetector.VisualGuardState.ANSWERED ||
            skipVisualUnknown
        ) {
            FormPipelineLog.action(
                "Type",
                "visual guard blocked action -> skip block=${plan.block.id}",
                "guard",
            )
            return ExecResult(false, "visual guard blocked action")
        }
        val nq = plan.block.normalizedQuestion
        val needles = listOf(
            nq.split("?").first().split(".").first().trim(),
            plan.block.questionText,
        )
            .map { it.lowercase() }
            .distinct()
            .filter { it.length > 2 }
        FormPipelineLog.action("Type", "setText in anchored block: ${plan.value} rule=builtin/json", "a11y")
        val ok = service.setTextNearQuestion(needles, plan.block.bounds, plan.value)
        if (ok) {
            onFeedback(
                appContext.getString(
                    R.string.feedback_orchestration_rule_action,
                    plan.block.questionText.take(40),
                    "type",
                ),
                2400L,
            )
        }
        sleep(POST_ACTION_MS)
        return ExecResult(ok, if (ok) "setText" else "setText failed")
    }

    private fun sleep(ms: Long) {
        try {
            TimeUnit.MILLISECONDS.sleep(ms.coerceIn(0, 3_000))
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun evaluateVisualPreflight(
        block: QuestionBlockF,
        trustRequiredRed: Boolean,
    ): AnswerStateDetector.VisualGuardResult {
        if (block.answered || block.answerState == AnswerStatus.ANSWERED) {
            return AnswerStateDetector.VisualGuardResult(
                state = AnswerStateDetector.VisualGuardState.ANSWERED,
                reason = "block_answered",
            )
        }
        if (trustRequiredRed) {
            return AnswerStateDetector.VisualGuardResult(
                state = AnswerStateDetector.VisualGuardState.UNANSWERED,
                reason = "required_red_cached",
            )
        }
        return AnswerStateDetector.VisualGuardResult(
            state = AnswerStateDetector.VisualGuardState.UNKNOWN,
            reason = "visual_guard_disabled_fast_mode",
        )
    }

    private fun buildStrictQuestionAnchors(
        block: QuestionBlockF,
        lineSlice: List<String>,
    ): List<String> {
        val q = block.questionText.trim()
        val qCore = q.substringBefore("?").substringBefore(".").trim()
        val fromSlice = lineSlice
            .map { it.substringBefore("@@").trim() }
            .filter { it.length >= 8 }
            .take(3)
        return (listOf(q, qCore) + fromSlice)
            .map { it.trim() }
            .filter { it.length >= 5 }
            .distinct()
            .ifEmpty { listOf(block.questionText.take(48)) }
    }

    private fun hasLiveMarkedNodeInBlock(
        service: MyAccessibilityService,
        blockRect: Rect,
    ): Boolean {
        val nodes = service.collectAccessibilityTextNodes()
        if (nodes.isEmpty()) return false
        val expanded = expandedRectForChoice(blockRect)
        return nodes.any { n ->
            if (!(n.isChecked || n.isSelected)) return@any false
            val b = n.bounds
            Rect.intersects(expanded, b)
        }
    }

    private fun expandedRectForChoice(src: Rect): Rect {
        val w = max(36, src.width())
        val h = max(24, src.height())
        val vPad = max(10, h / 6)
        val leftPad = max(24, min(132, (w * 0.36f).toInt()))
        val rightPad = max(16, min(90, (w * 0.24f).toInt()))
        return Rect(
            max(0, src.left - leftPad),
            max(0, src.top - vPad),
            src.right + rightPad,
            src.bottom + vPad,
        )
    }

    private fun shouldTrustRequiredRed(
        block: QuestionBlockF,
        profile: com.example.safeguardassistant.InspectionProfile,
        appContext: Context,
    ): Boolean {
        if (!FormFillPolicies.onlyFillRequiredEnabled(profile, appContext)) return false
        return block.required &&
            block.answerState == AnswerStatus.UNANSWERED &&
            block.requiredBadgeColor == RequiredBadgeColor.RED
    }

    /** Segunda tentativa para Required RED: OCR no bloco ou toque ancorado na pergunta. */
    private fun retryRequiredRedTap(
        service: MyAccessibilityService,
        plan: PlannedAction.TapOptionInBlock,
        click: String,
    ): Boolean {
        val block = plan.block
        val ocrLine = plan.ocrLine ?: block.ocrLinesInBand
            .filter { it.text.trim().equals(click, true) || it.text.trim().contains(click, true) }
            .minByOrNull { it.y }
        if (ocrLine != null && ocrLine.width > 0 && ocrLine.height > 0) {
            val cx = ocrLine.x + ocrLine.width / 2f
            val cy = ocrLine.y + ocrLine.height / 2f
            FormPipelineLog.action(
                "TapOption",
                "required-red retry at OCR point ($cx,$cy) click=$click",
                "ocr",
            )
            if (service.tapByScreenPoint(cx, cy)) return true
        }
        val anc = plan.formMatch?.matchAll?.filter { it.isNotBlank() }?.take(3)
            ?: listOf(block.questionText)
        FormPipelineLog.action(
            "TapOption",
            "required-red retry near-question click=$click",
            "a11y",
        )
        return service.clickByTextNearQuestion(click, anc)
    }
}
