package com.example.safeguardassistant

import android.content.Context
import android.os.Handler
import android.util.Log
import com.example.safeguardassistant.form.FormFillPipeline
import com.example.safeguardassistant.form.FormPipelineLog
import com.example.safeguardassistant.form.FormStepResult
import java.util.concurrent.Executor

/**
 * Um disparo (perfil no overlay) percorre o formulário em ciclo.
 * O preenchimento segue o pipeline: captura unificada → múltiplos blocos de pergunta
 * ([com.example.safeguardassistant.form.QuestionBlockBuilder]) →
 * regras conservadoras + JSON → toque apenas dentro do bloco ([FormFillPipeline]).
 * [onFeedback] deve publicar na thread principal.
 */
object FormFillOrchestrator {

    private const val TAG = "FormFillOrchestrator"
    private const val RUNTIME_MODE = "fi_deterministic_rules_only"
    private const val MAX_STEPS = 80
    // Ajuste fino de performance: menos espera por ciclo, mantendo margem para animações.
    private const val CLICK_SETTLE_MS = 240L
    private const val SCROLL_SETTLE_MS = 220L
    private const val NO_ACTION_ITERATIONS_BEFORE_STOP = 8
    private const val NO_VISUAL_CONTEXT_SLEEP_MS = 420L

    /**
     * Delege ao [FormFillPipeline]: vários blocos por ecrã, toque só com âncora de pergunta
     * ou por centro OCR dentro do bloco.
     */
    private fun trySingleCardOcrDriven(
        appContext: Context,
        profile: InspectionProfile,
        service: MyAccessibilityService,
        ocrLines: List<OcrTextExtractor.OcrTextLine>,
        readLinesForRules: List<String>,
        fullScreen: android.graphics.Bitmap?,
        fullScreenBlob: String,
        bitmapW: Int,
        bitmapH: Int,
        onFeedback: (String, Long) -> Unit,
    ): StepOutcome {
        if (readLinesForRules.isEmpty()) return StepOutcome.NoAction
        val modalOpen = isApplyModalOpen(readLinesForRules)
        return when (val r = FormFillPipeline.runOneFormStep(
            appContext,
            profile,
            service,
            ocrLines,
            readLinesForRules,
            fullScreen,
            bitmapW,
            bitmapH,
            fullScreenBlob,
            modalOpen,
            onFeedback,
        )) {
            is FormStepResult.Clicked -> StepOutcome.Clicked(
                r.label, r.modalOpen,
            )
            is FormStepResult.CardAdvanced -> StepOutcome.CardAdvanced
            is FormStepResult.NoAction -> StepOutcome.NoAction
            is FormStepResult.StopWithMessage -> StepOutcome.StopHint(r.message)
        }
    }

    private sealed class StepOutcome {
        data class Clicked(val label: String, val modalOpen: Boolean) : StepOutcome()
        data object NoAction : StepOutcome()
        data object CardAdvanced : StepOutcome()
        data class StopHint(val message: String) : StepOutcome()
    }

    @Volatile
    private var sessionRunning = false

    fun tryStartSession(): Boolean = synchronized(this) {
        if (sessionRunning) return false
        sessionRunning = true
        true
    }

    fun endSession() {
        synchronized(this) { sessionRunning = false }
    }

    fun runSession(
        appContext: Context,
        profile: InspectionProfile,
        service: MyAccessibilityService,
        onFeedback: (String, Long) -> Unit,
    ) {
        var steps = 0
        var clicks = 0
        var noActionStreak = 0
        var modalOptionClickedPendingApply = false

        try {
            Log.i(TAG, "runtime_mode=$RUNTIME_MODE profile=${profile.name}")
            onFeedback(appContext.getString(R.string.feedback_orchestration_started), 3500L)

            sessionLoop@ while (steps++ < MAX_STEPS) {
                var ocrForBlocks: List<OcrTextExtractor.OcrTextLine>? = null
                var sessionBitmap: android.graphics.Bitmap? = null
                var ocrBitmapW = 0
                var ocrBitmapH = 0
                if (ScreenCaptureHolder.hasProjection()) {
                    val p = ScreenCaptureHolder.getProjection()
                    if (p != null) {
                        try {
                            val bm = ScreenshotManager.captureScreenBitmap(appContext, p, 0)
                            if (bm != null) {
                                ocrBitmapW = bm.width
                                ocrBitmapH = bm.height
                                sessionBitmap = bm
                                OcrTextExtractor.recognizeSync(bm).fold(
                                    onSuccess = { (lines, _) ->
                                        ocrForBlocks = lines.sortedBy { it.y } // permitir vazio (ecrã sem texto ML Kit)
                                    },
                                    onFailure = { e ->
                                        Log.w(TAG, "OCR failed, will use a11y text for rules", e)
                                    },
                                )
                            } else {
                                Log.w(TAG, "captureScreenBitmap null, a11y-only read for this pass")
                            }
                        } catch (e: Exception) {
                            Log.w(TAG, "OCR/capture", e)
                        }
                    }
                } else {
                    Log.d(TAG, "no media projection, this cycle: a11y (no *Required* colour / icon_next on screenshot)")
                }

                val a11yTexts: List<String> = try {
                    service.getVisibleTexts()
                } catch (e: Exception) {
                    Log.e(TAG, "getVisibleTexts", e)
                    emptyList()
                }
                val readLinesForRules: List<String> = a11yTexts.ifEmpty {
                    ocrForBlocks?.map { it.text } ?: emptyList()
                }
                if (readLinesForRules.isEmpty()) {
                    onFeedback(appContext.getString(R.string.feedback_no_texts), 7000L)
                    sessionBitmap?.let { b -> if (!b.isRecycled) b.recycle() }
                    return
                }

                if (steps == 1) {
                    Log.d(
                        TAG,
                        "firstPass capture=${sessionBitmap != null} ocr=${ocrForBlocks?.size ?: 0} a11y=${a11yTexts.size} " +
                            "read=${readLinesForRules.size} preview=${readLinesForRules.take(10)}",
                    )
                }

                // A verificação de Comments/Check Out foi movida para o FormFillPipeline,
                // que a executa APÓS processar blocos com Required vermelho.
                // Isso evita parar prematuramente quando "CHECK OUT" e "Comments" são
                // visíveis na tela mas ainda há perguntas Required RED acima.

                // Se estamos num modal com botão Apply e acabámos de escolher uma opção, tenta fechar.
                val modalOpen = isApplyModalOpen(a11yTexts)
                if (modalOpen && modalOptionClickedPendingApply) {
                    if (service.clickByText("Apply")) {
                        FormPipelineLog.action(
                            kind = "Orchestrator",
                            detail = "modal apply clicked after option selection",
                            source = FormPipelineLog.SRC_ORCHESTRATOR_APPLY,
                        )
                        modalOptionClickedPendingApply = false
                        clicks++
                        noActionStreak = 0
                        Thread.sleep(CLICK_SETTLE_MS)
                        sessionBitmap?.let { b -> if (!b.isRecycled) b.recycle() }
                        continue
                    }
                    if (MyAccessibilityService.isApplyModalAnsweredFor(service, null)) {
                        Thread.sleep(240L)
                        sessionBitmap?.let { b -> if (!b.isRecycled) b.recycle() }
                        continue
                    }
                } else if (!modalOpen) {
                    modalOptionClickedPendingApply = false
                }

                // FI writes are now routed only through form/FormActionExecutor + visual guard.
                // Legacy direct text-fill path is intentionally disabled.

                val fullScreenBlob = readLinesForRules.joinToString(" | ")
                val ocrLineList = ocrForBlocks.orEmpty()
                val hadVisualContextThisStep = sessionBitmap != null && ocrLineList.isNotEmpty()
                val bw = sessionBitmap?.width?.takeIf { it > 0 } ?: ocrBitmapW
                val bh = sessionBitmap?.height?.takeIf { it > 0 } ?: ocrBitmapH
                val wSafe = if (bw > 0) bw else 1
                val hSafe = if (bh > 0) bh else 1
                var stepOutcome: StepOutcome = trySingleCardOcrDriven(
                    appContext,
                    profile,
                    service,
                    ocrLineList,
                    readLinesForRules,
                    fullScreen = sessionBitmap,
                    fullScreenBlob = fullScreenBlob,
                    bitmapW = wSafe,
                    bitmapH = hSafe,
                    onFeedback = onFeedback,
                )
                if (stepOutcome is StepOutcome.NoAction) {
                    // Guard conservador global: evitar qualquer caminho fora do pipeline
                    // para não sobrescrever resposta já preenchida (ex.: "None" já marcado).
                    Log.d(TAG, "pipeline returned NoAction; skipping AI/vision fallback to preserve block guard authority")
                }
                sessionBitmap?.let { b -> if (!b.isRecycled) b.recycle() }
                sessionBitmap = null

                when (stepOutcome) {
                    is StepOutcome.Clicked -> {
                        clicks++
                        noActionStreak = 0
                        modalOptionClickedPendingApply = stepOutcome.modalOpen && stepOutcome.label.lowercase() != "apply"
                        Thread.sleep(CLICK_SETTLE_MS)
                    }
                    is StepOutcome.CardAdvanced -> {
                        noActionStreak = 0
                        // O atraso já é aplicado em [NextQuestionNavigation.moveToNextQuestion].
                    }
                    is StepOutcome.NoAction -> {
                        noActionStreak++
                        if (noActionStreak >= NO_ACTION_ITERATIONS_BEFORE_STOP) {
                            onFeedback(
                                appContext.getString(R.string.feedback_orchestration_stagnant, clicks),
                                8000L,
                            )
                            return
                        }
                        if (!hadVisualContextThisStep) {
                            Log.w(TAG, "no action with no visual context -> hold (no orchestrator scroll)")
                            if (!ScreenCaptureHolder.hasProjection() && noActionStreak >= 3) {
                                onFeedback(
                                    "Captura de tela indisponível. Reautorize a captura para continuar com segurança.",
                                    9000L,
                                )
                                return
                            }
                            Thread.sleep(NO_VISUAL_CONTEXT_SLEEP_MS)
                        } else {
                            // Scroll é exclusivo do pipeline (CardAdvanced). Aqui só aguardamos retry.
                            Thread.sleep(280L)
                        }
                    }
                    is StepOutcome.StopHint -> {
                        onFeedback(stepOutcome.message, 9000L)
                        return
                    }
                }
            }

            onFeedback(appContext.getString(R.string.feedback_orchestration_max_steps, clicks), 7000L)
        } finally {
            endSession()
        }
    }

    private fun isApplyModalOpen(visibleTexts: List<String>): Boolean =
        visibleTexts.any { it.trim().equals("Apply", ignoreCase = true) }


    fun startOnExecutor(
        appContext: Context,
        profile: InspectionProfile,
        service: MyAccessibilityService,
        executor: Executor,
        mainHandler: Handler,
        onFeedbackMainThread: (String, Long) -> Unit,
    ) {
        val safe: (String, Long) -> Unit = { msg, dur ->
            mainHandler.post { onFeedbackMainThread(msg, dur) }
        }
        executor.execute {
            runSession(appContext, profile, service, safe)
        }
    }
}
