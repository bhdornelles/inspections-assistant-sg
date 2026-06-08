package com.example.safeguardassistant.form

import android.util.Log

object FormPipelineLog {
    private const val TAG = "FormPipeline"
    const val SRC_LEARNED = "LEARNED"
    const val SRC_RULE_JSON = "RULE_JSON"
    const val SRC_RULE_BUILTIN = "RULE_BUILTIN"
    const val SRC_DO_NOT_CHANGE = "DO_NOT_CHANGE"
    const val SRC_ORCHESTRATOR_APPLY = "ORCHESTRATOR_APPLY"
    const val SRC_SCROLL = "SCROLL"
    const val SRC_ABSTAIN = "ABSTAIN"
    const val SRC_PIPELINE = "PIPELINE"
    const val SRC_GUARD = "GUARD"
    const val SRC_LEGACY = "LEGACY"

    fun screen(
        a11yNodeCount: Int,
        ocrLineCount: Int,
        blockCount: Int,
    ) {
        Log.i(
            TAG,
            "[SCREEN SNAPSHOT] a11y_nodes=$a11yNodeCount ocr_lines=$ocrLineCount question_blocks=$blockCount",
        )
    }

    fun block(index: Int, b: QuestionBlockF) {
        val opts = b.options.joinToString(", ") { o ->
            "${o.label} sel=${o.selected} clk=${o.clickable}"
        }
        Log.i(
            TAG,
            "[Block ${index + 1}] id=${b.id} Q=\"${b.questionText}\" required=${b.required} " +
                "badge=${b.requiredBadgeColor} " +
                "type=${b.inputType} state=${b.answerState} answered=${b.answered} reason=${b.answerReason} " +
                "selected=${b.selectedAnswer} " +
                "options=[$opts] " +
                "bounds=${b.bounds} conf=${b.blockConfidence}",
        )
    }

    fun decision(
        selectedBlockId: String?,
        ruleId: String?,
        targetAnswer: String?,
        reason: String,
        confidence: Float,
        source: String = SRC_PIPELINE,
    ) {
        Log.i(
            TAG,
            "[DECISION] block=$selectedBlockId rule=$ruleId target=\"$targetAnswer\" " +
                "reason=\"$reason\" conf=$confidence source=$source",
        )
    }

    fun action(
        kind: String,
        detail: String,
        source: String,
    ) {
        Log.i(TAG, "[ACTION] $kind $detail source=$source")
    }

    fun preflight(
        blockId: String,
        a11yState: String,
        visualState: String,
        visualReason: String,
        result: String,
    ) {
        Log.i(
            TAG,
            "[PREFLIGHT] block=$blockId a11y=\"$a11yState\" visual=$visualState reason=\"$visualReason\" result=$result",
        )
    }

    fun answerProbe(
        blockId: String,
        expandedBounds: android.graphics.Rect,
        inRectCount: Int,
        markedCount: Int,
        detail: String,
    ) {
        Log.i(
            TAG,
            "[ANSWER_PROBE] block=$blockId expanded=$expandedBounds inRect=$inRectCount marked=$markedCount detail=\"$detail\"",
        )
    }

    fun binding(
        blockId: String,
        question: String,
        lineCount: Int,
        detail: String,
    ) {
        Log.i(
            TAG,
            "[BINDING] block=$blockId question=\"${question.take(90)}\" lines=$lineCount detail=\"$detail\"",
        )
    }

    fun verification(ok: Boolean, detail: String) {
        val s = if (ok) "SUCCESS" else "FAIL"
        Log.i(TAG, "[VERIFICATION] $s: $detail")
    }

    fun mode(
        profile: String,
        observeOnly: Boolean,
        strictLearnedMode: Boolean,
    ) {
        Log.i(
            TAG,
            "[MODE] profile=$profile observeOnly=$observeOnly strictLearnedMode=$strictLearnedMode",
        )
    }

    fun learningPrediction(
        blockId: String,
        answer: String?,
        confidence: Float,
        modelVersion: String?,
        source: String,
    ) {
        Log.i(
            TAG,
            "[LEARNING_PREDICTION] block=$blockId answer=\"$answer\" conf=$confidence model=${modelVersion ?: "latest"} source=$source",
        )
    }
}
