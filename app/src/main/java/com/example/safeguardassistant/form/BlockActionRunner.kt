package com.example.safeguardassistant.form

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import com.example.safeguardassistant.FormFillPolicies
import com.example.safeguardassistant.InspectionProfile
import com.example.safeguardassistant.MyAccessibilityService
import com.example.safeguardassistant.R
import com.example.safeguardassistant.UiClickSafety
import java.util.concurrent.TimeUnit
import kotlin.math.max

object BlockActionRunner {

    data class RunResult(
        val success: Boolean,
        val detail: String,
    )

    fun execute(
        appContext: Context,
        service: MyAccessibilityService,
        block: QuestionBlockF,
        resolved: ResolvedAnswer,
        profile: InspectionProfile,
        screenshot: Bitmap?,
        onFeedback: (String, Long) -> Unit,
    ): RunResult {
        if (block.requiredBadgeColor != RequiredBadgeColor.RED) {
            return RunResult(false, "not required-red")
        }
        val policy = FormFillPolicies.forProfile(appContext, profile)
        val target = resolved.answer.trim()
        val selected = getSelectedOptionInBlock(service, block, screenshot, target)
        if (selected != null) {
            if (optionsMatch(selected, target)) {
                FormPipelineLog.action("Runner", "already has target=$target", "policy")
                return RunResult(true, "target already selected: $target")
            }
            if (policy.neverOverwriteExisting) {
                FormPipelineLog.action("Runner", "skip overwrite selected=$selected", "policy")
                return RunResult(false, "already has different answer: $selected")
            }
        }
        return when (resolved.kind) {
            ResolvedInputKind.TEXT -> executeText(appContext, service, block, resolved, onFeedback)
            ResolvedInputKind.DROPDOWN_MODAL -> executeDropdownModal(
                appContext, service, block, resolved, screenshot, onFeedback,
            )
            ResolvedInputKind.RADIO -> executeRadio(
                appContext, service, block, resolved, screenshot, onFeedback,
            )
        }
    }

    private fun executeRadio(
        appContext: Context,
        service: MyAccessibilityService,
        block: QuestionBlockF,
        resolved: ResolvedAnswer,
        screenshot: Bitmap?,
        onFeedback: (String, Long) -> Unit,
    ): RunResult {
        val click = resolved.answer.trim()
        if (UiClickSafety.isForbiddenAnswer(click)) {
            return RunResult(false, "forbidden answer: $click")
        }
        if (isTargetAlreadySelected(service, block, screenshot, click)) {
            return RunResult(true, "target already selected (pre-tap): $click")
        }
        val anchors = listOf(block.questionText, resolved.questionKey)
            .map { it.trim() }
            .filter { it.length >= 5 }
            .distinct()
        FormPipelineLog.action("Runner", "tap $click near q=${block.questionText.take(48)}", "a11y")
        val before = service.snapshotSignature()
        var ok = service.clickByTextNearQuestion(click, anchors)
        if (!ok) {
            ok = tapOptionFromOcr(service, block, click)
        }
        if (!ok) {
            if (isTargetAlreadySelected(service, block, screenshot, click)) {
                return RunResult(true, "target already selected (tap missed): $click")
            }
            return RunResult(false, "tap not accepted")
        }
        sleep(240L)
        val after = service.snapshotSignature()
        val marked = hasMarkedInBlock(service, block.bounds)
        var good = after != before || marked
        if (!good && isTargetAlreadySelected(service, block, screenshot, click)) {
            good = true
        }
        if (good) {
            onFeedback(
                appContext.getString(
                    R.string.feedback_orchestration_rule_action,
                    block.questionText.take(40),
                    "tap:$click",
                ),
                2400L,
            )
        }
        return RunResult(
            good,
            if (good) "tap accepted" else "no screen change after tap",
        )
    }

    private fun executeText(
        appContext: Context,
        service: MyAccessibilityService,
        block: QuestionBlockF,
        resolved: ResolvedAnswer,
        onFeedback: (String, Long) -> Unit,
    ): RunResult {
        val needles = listOf(
            block.questionText.substringBefore("?").substringBefore(".").trim(),
            block.questionText,
            resolved.questionKey,
        )
            .map { it.lowercase() }
            .filter { it.length > 2 }
            .distinct()
        FormPipelineLog.action("Runner", "type ${resolved.answer} q=${block.questionText.take(48)}", "a11y")
        val ok = service.setTextNearQuestion(needles, block.bounds, resolved.answer)
        sleep(240L)
        if (ok) {
            onFeedback(
                appContext.getString(
                    R.string.feedback_orchestration_rule_action,
                    block.questionText.take(40),
                    "type",
                ),
                2400L,
            )
        }
        return RunResult(ok, if (ok) "setText ok" else "setText failed")
    }

    private fun executeDropdownModal(
        appContext: Context,
        service: MyAccessibilityService,
        block: QuestionBlockF,
        resolved: ResolvedAnswer,
        @Suppress("UNUSED_PARAMETER") screenshot: Bitmap?,
        onFeedback: (String, Long) -> Unit,
    ): RunResult {
        val anchors = listOf(block.questionText, resolved.questionKey)
        FormPipelineLog.action("Runner", "modal open Select q=${block.questionText.take(48)}", "a11y")
        if (!service.clickByTextNearQuestion("Select", anchors)) {
            if (!service.clickByText("Select")) {
                return RunResult(false, "could not open Select")
            }
        }
        sleep(280L)
        val option = resolved.answer.trim()
        var picked = service.clickByTextInApplyModal(option) || service.clickByText(option)
        if (!picked) {
            picked = service.clickByTextNearQuestion(option, anchors)
        }
        if (!picked) {
            return RunResult(false, "could not pick modal option $option")
        }
        sleep(200L)
        val beforeApply = service.snapshotSignature()
        val applied = service.clickByText("Apply")
        sleep(280L)
        val afterApply = service.snapshotSignature()
        val good = applied || afterApply != beforeApply
        if (applied) {
            onFeedback(
                appContext.getString(
                    R.string.feedback_orchestration_rule_action,
                    block.questionText.take(40),
                    "modal:$option",
                ),
                2400L,
            )
            return RunResult(true, "modal apply ok")
        }
        return RunResult(good, if (good) "modal option selected" else "modal apply failed")
    }

    private fun tapOptionFromOcr(
        service: MyAccessibilityService,
        block: QuestionBlockF,
        click: String,
    ): Boolean {
        val line = block.ocrLinesInBand
            .filter { it.text.trim().equals(click, true) || it.text.trim().contains(click, true) }
            .minByOrNull { it.y } ?: return false
        val cx = line.x + line.width / 2f
        val cy = line.y + line.height / 2f
        return service.tapByScreenPoint(cx, cy)
    }

    private fun hasMarkedInBlock(service: MyAccessibilityService, bounds: Rect): Boolean {
        val expanded = Rect(
            max(0, bounds.left - 24),
            max(0, bounds.top - 10),
            bounds.right + 24,
            bounds.bottom + 10,
        )
        return service.collectAccessibilityTextNodes().any { n ->
            (n.isChecked || n.isSelected) && Rect.intersects(expanded, n.bounds)
        }
    }

    private fun isTargetAlreadySelected(
        service: MyAccessibilityService,
        block: QuestionBlockF,
        screenshot: Bitmap?,
        target: String,
    ): Boolean = getSelectedOptionInBlock(service, block, screenshot, target)
        ?.let { optionsMatch(it, target) } == true

    private fun getSelectedOptionInBlock(
        service: MyAccessibilityService,
        block: QuestionBlockF,
        screenshot: Bitmap?,
        target: String,
    ): String? {
        val expanded = Rect(
            max(0, block.bounds.left - 20),
            max(0, block.bounds.top - 8),
            block.bounds.right + 20,
            block.bounds.bottom + 8,
        )
        val nodes = service.collectAccessibilityTextNodes()
        val fromA11y = nodes.firstOrNull { n ->
            Rect.intersects(expanded, n.bounds) &&
                (n.isChecked || n.isSelected) &&
                !n.text.equals("select", true)
        }?.text?.trim()
        if (!fromA11y.isNullOrEmpty()) return fromA11y
        if (AnswerStateDetector.isOptionVisuallySelected(block, target, screenshot)) {
            return target
        }
        for (opt in block.options) {
            val label = opt.label.trim()
            if (AnswerStateDetector.isOptionVisuallySelected(block, label, screenshot)) {
                return label
            }
        }
        return null
    }

    private fun optionsMatch(selected: String, target: String): Boolean {
        fun norm(s: String) = s.trim()
            .removePrefix("O ")
            .removePrefix("o ")
            .trim()
            .lowercase()
        val a = norm(selected)
        val b = norm(target)
        return a == b || a.contains(b) || b.contains(a)
    }

    private fun sleep(ms: Long) {
        try {
            TimeUnit.MILLISECONDS.sleep(ms.coerceIn(0, 3_000))
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}
