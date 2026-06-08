package com.example.safeguardassistant.form

import android.graphics.Bitmap
import android.graphics.Rect
import android.util.Log
import kotlin.math.max
import kotlin.math.min

/**
 * Preenche [QuestionBlockF.answered], [selectedAnswer] e [answerState] com base em a11y
 * (preferencial) e opções conhecidas do bloco.
 */
object AnswerStateDetector {

    enum class VisualGuardState {
        ANSWERED,
        UNANSWERED,
        UNKNOWN,
    }

    data class VisualGuardResult(
        val state: VisualGuardState,
        val reason: String,
    )

    private const val TAG = "AnswerStateDetector"
    private val radioOptionLabels = setOf(
        "yes", "no", "broker", "owner", "unknown", "direct contact",
    )
    private val sectionHeaders = setOf(
        "main structure", "loan information", "general", "check out", "checkout",
    )
    private val valueIgnore = setOf(
        "yes", "no", "broker", "owner", "unknown", "direct contact", "required",
        "not for sale", "stable", "occupied", "vacant", "none", "select",
    )

    fun applyAll(
        @Suppress("UNUSED_PARAMETER") service: com.example.safeguardassistant.MyAccessibilityService,
        blocks: List<QuestionBlockF>,
        a11y: List<AccessibilityTextNode>,
        ocrLinesRaw: List<com.example.safeguardassistant.OcrTextExtractor.OcrTextLine>,
        screenshot: Bitmap?,
    ) {
        for (b in blocks) {
            applyBlock(b, a11y, ocrLinesRaw, screenshot)
        }
    }

    private fun applyBlock(
        b: QuestionBlockF,
        a11y: List<AccessibilityTextNode>,
        ocrLinesRaw: List<com.example.safeguardassistant.OcrTextExtractor.OcrTextLine>,
        screenshot: Bitmap?,
    ) {
        val expanded = expandedBlockRect(b)
        val inRect = nodesInRect(a11y, expanded)
        val markedCount = inRect.count { it.isChecked || it.isSelected }
        FormPipelineLog.answerProbe(
            blockId = b.id,
            expandedBounds = expanded,
            inRectCount = inRect.size,
            markedCount = markedCount,
            detail = "question=${b.questionText.take(64)}",
        )
        b.answerReason = null
        b.selectedAnswer = null
        b.answered = false
        b.answerState = AnswerStatus.UNANSWERED

        // 0) Detectar cor do badge Required (verde/vermelho) — resultado definitivo.
        val badgeColor = detectRequiredBadgeColor(b, ocrLinesRaw, screenshot)
        b.requiredBadgeColor = badgeColor

        // 1) Required badge verde dentro do bloco => já respondida — pular.
        if (badgeColor == RequiredBadgeColor.GREEN) {
            markAnswered(b, reason = "required-green-badge", selected = null)
            return
        }

        // Se badge é vermelho, sabemos que precisa de resposta → manter UNANSWERED e
        // não perder tempo verificando se radio/checkbox parece selecionado (pode ser
        // estado residual de outra pergunta). O badge vermelho é a fonte de verdade.
        if (badgeColor == RequiredBadgeColor.RED) {
            Log.i(TAG, "required RED badge -> UNANSWERED | block=${b.id} Q=${b.questionText.take(48)}")
            // Manter UNANSWERED — este bloco PRECISA de resposta.
            return
        }

        // Badge UNKNOWN — fallback para heurísticas existentes.

        // Segurança adicional: qualquer nó marcado/selecionado dentro do bloco
        // indica que já existe resposta nesse bloco.
        val anyMarked = inRect.firstOrNull { it.isChecked || it.isSelected }
        if (anyMarked != null) {
            val selected = anyMarked.text.trim().takeIf { it.isNotEmpty() }
            markAnswered(b, reason = "selected-node-in-block", selected = selected)
            return
        }

        // 2) Rádio selecionado no bloco (a11y).
        for (o in b.options) {
            val n = inRect.find { it.text.equals(o.label, true) }
            if (n != null && (n.isChecked || n.isSelected)) {
                markAnswered(b, reason = "radio-selected-a11y", selected = o.label)
                return
            }
        }

        // 2) Controle visual selecionado (radio/checkbox) perto de opções do bloco.
        if (hasSelectedChoiceVisual(b, screenshot)) {
            markAnswered(b, reason = "choice-selected-visual", selected = null)
            return
        }

        // 3) Campo/drowdown com valor dentro do bloco.
        val value = detectFieldValueInsideBlock(b, inRect)
        if (value != null) {
            markAnswered(b, reason = "field-value", selected = value)
            return
        }

        // 4) Se estiver incerto, trata como já respondida por segurança.
        if (isUncertainBlock(b)) {
            b.answerState = AnswerStatus.UNCERTAIN
            b.answered = true
            b.answerReason = "uncertain"
            b.selectedAnswer = null
            Log.i(TAG, "already answered -> skip | block=${b.id} reason=uncertain")
            return
        }
    }

    private fun markAnswered(b: QuestionBlockF, reason: String, selected: String?) {
        b.answered = true
        b.answerReason = reason
        b.answerState = AnswerStatus.ANSWERED
        b.selectedAnswer = selected
        Log.i(TAG, "already answered -> skip | block=${b.id} reason=$reason selected=$selected")
    }

    private fun isPlaceholderish(t: String): Boolean {
        val s = t.lowercase()
        if (s == "n/a" || s == "—" || s == "-") return true
        if (s == "ok") return true
        if (s.startsWith("enter ") && s.length < 22) return true
        if (s.startsWith("select ") && s.length < 28) return true
        return false
    }

    private fun detectFieldValueInsideBlock(
        b: QuestionBlockF,
        inRect: List<AccessibilityTextNode>,
    ): String? {
        val fromA11y = inRect
            .asSequence()
            .filter { it.isEditable }
            .map { it.text.trim() }
            .firstOrNull { t -> t.isNotEmpty() && !isPlaceholderish(t) && !t.equals("select", true) }
        if (fromA11y != null) return fromA11y

        val qNorm = normalizeText(b.questionText)
        val optSet = b.options.map { normalizeText(it.label) }.toSet() + radioOptionLabels
        for (line in b.ocrLinesInBand) {
            val raw = line.text.trim()
            val n = normalizeText(raw)
            if (n.isEmpty()) continue
            if (n == qNorm) continue
            if (n == "required") continue
            if (n in optSet) continue
            if (sectionHeaders.any { n.contains(it) }) continue
            if (n.contains("?")) continue
            if (isPlaceholderish(n) || n == "select") continue
            if (n.length <= 1) continue
            return raw
        }
        return null
    }

    private fun normalizeText(s: String): String =
        s.substringBefore("@@")
            .replace("\n", " ")
            .trim()
            .lowercase()
            .replace(Regex("\\s+"), " ")

    private fun isUncertainBlock(b: QuestionBlockF): Boolean {
        if (b.blockConfidence < 0.58f) return true
        if (b.questionText.isBlank()) return true
        if ((b.inputType == InputType.YES_NO || b.inputType == InputType.SINGLE_CHOICE) && b.options.isEmpty()) {
            return true
        }
        return false
    }

    /**
     * Detecta a cor do badge "Required" dentro do bloco: [RequiredBadgeColor.GREEN] se
     * já respondida, [RequiredBadgeColor.RED] se precisa responder, [RequiredBadgeColor.UNKNOWN]
     * se não encontrou badge ou não conseguiu determinar.
     *
     * Isso permite ao pipeline pular perguntas com badge verde e focar‐se APENAS
     * nas que têm badge vermelho, reduzindo drasticamente o número de interações.
     */
    fun detectRequiredBadgeColor(
        b: QuestionBlockF,
        ocrLinesRaw: List<com.example.safeguardassistant.OcrTextExtractor.OcrTextLine>,
        screenshot: Bitmap?,
    ): RequiredBadgeColor {
        val bm = screenshot ?: return RequiredBadgeColor.UNKNOWN
        if (bm.isRecycled) return RequiredBadgeColor.UNKNOWN
        val cy = (b.bounds.top + b.bounds.bottom) / 2
        val vPad = max(18, b.bounds.height() / 2 + 8)
        // Badge "Required" fica à direita da pergunta — não restringir X ao bounds do bloco.
        val requiredLines = ocrLinesRaw.filter { line ->
            val n = normalizeText(line.text)
            val lineCy = line.y + line.height / 2
            val inVerticalBand = lineCy >= cy - vPad && lineCy <= cy + vPad
            inVerticalBand && n.startsWith("required")
        }
        if (requiredLines.isNotEmpty()) {
            val fromOcr = classifyBadgeFromLines(requiredLines, bm, b.id)
            if (fromOcr != RequiredBadgeColor.UNKNOWN) return fromOcr
        }
        // Fallback: amostra região direita do ecrã alinhada ao bloco (badge sem OCR legível).
        if (b.required) {
            val rightRoi = Rect(
                (bm.width * 0.68f).toInt().coerceIn(0, bm.width - 2),
                max(0, b.bounds.top - 6),
                bm.width - 1,
                min(bm.height - 1, b.bounds.bottom + 6),
            )
            if (rightRoi.width() > 8 && rightRoi.height() > 4) {
                val (greenRatio, redRatio) = colorRatiosInRoi(bm, rightRoi)
                if (greenRatio > 0.14f) {
                    Log.d(TAG, "badge GREEN (right-roi) block=${b.id} greenRatio=$greenRatio")
                    return RequiredBadgeColor.GREEN
                }
                if (redRatio > 0.08f) {
                    Log.d(TAG, "badge RED (right-roi) block=${b.id} redRatio=$redRatio")
                    return RequiredBadgeColor.RED
                }
            }
        }
        return RequiredBadgeColor.UNKNOWN
    }

    private fun classifyBadgeFromLines(
        requiredLines: List<com.example.safeguardassistant.OcrTextExtractor.OcrTextLine>,
        bm: Bitmap,
        blockId: String,
    ): RequiredBadgeColor {
        var bestGreen = 0f
        var bestRed = 0f
        for (line in requiredLines) {
            val left = max(0, line.x - max(10, line.width / 3))
            val top = max(0, line.y - max(8, line.height / 2))
            val right = min(bm.width - 1, line.x + line.width + max(16, line.width / 2))
            val bottom = min(bm.height - 1, line.y + line.height + max(10, line.height / 2))
            val roi = Rect(left, top, right, bottom)
            if (roi.width() <= 0 || roi.height() <= 0) continue
            val (greenRatio, redRatio) = colorRatiosInRoi(bm, roi)
            bestGreen = max(bestGreen, greenRatio)
            bestRed = max(bestRed, redRatio)
        }
        if (bestGreen > 0.14f) {
            Log.d(TAG, "badge GREEN detected for block=$blockId greenRatio=$bestGreen")
            return RequiredBadgeColor.GREEN
        }
        if (bestRed > 0.08f) {
            Log.d(TAG, "badge RED detected for block=$blockId redRatio=$bestRed")
            return RequiredBadgeColor.RED
        }
        // Texto "Required" visível sem verde dominante → tratar como pendente.
        if (requiredLines.isNotEmpty() && bestGreen < 0.06f) {
            Log.d(TAG, "badge RED inferred (required text, no green) block=$blockId")
            return RequiredBadgeColor.RED
        }
        return RequiredBadgeColor.UNKNOWN
    }

    private fun colorRatiosInRoi(bm: Bitmap, roi: Rect): Pair<Float, Float> {
        var total = 0
        var greenish = 0
        var reddish = 0
        var y = roi.top
        while (y <= roi.bottom) {
            var x = roi.left
            while (x <= roi.right) {
                val c = bm.getPixel(x, y)
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val bCh = c and 0xFF
                if (g > r + 16 && g > bCh + 16 && g > 88) greenish++
                if (r > g + 24 && r > bCh + 16 && r > 105) reddish++
                total++
                x += 2
            }
            y += 2
        }
        if (total == 0) return 0f to 0f
        return greenish.toFloat() / total.toFloat() to reddish.toFloat() / total.toFloat()
    }

    /** Verifica se uma opção específica (ex. "No") parece selecionada visualmente no bloco. */
    fun isOptionVisuallySelected(
        block: QuestionBlockF,
        optionLabel: String,
        screenshot: Bitmap?,
    ): Boolean {
        val bm = screenshot ?: return false
        if (bm.isRecycled) return false
        val target = normalizeText(optionLabel)
        if (target.isEmpty()) return false
        for (line in block.ocrLinesInBand) {
            val n = normalizeText(line.text)
            if (n.isEmpty() || n == "required") continue
            if (!optionMatches(n, target)) continue
            if (looksLikeFilledRadioNearLine(bm, line) || looksLikeCheckedBoxNearLine(bm, line)) {
                return true
            }
        }
        return false
    }

    private fun optionMatches(ocrNorm: String, targetNorm: String): Boolean {
        if (ocrNorm == targetNorm) return true
        val stripped = ocrNorm.removePrefix("o ").trim()
        if (stripped == targetNorm) return true
        return ocrNorm.contains(targetNorm) && targetNorm.length >= 2
    }

    private fun hasSelectedChoiceVisual(
        b: QuestionBlockF,
        screenshot: Bitmap?,
    ): Boolean {
        val bm = screenshot ?: return false
        if (bm.isRecycled) return false
        val qNorm = normalizeText(b.questionText)
        for (line in b.ocrLinesInBand) {
            val n = normalizeText(line.text)
            if (n.isEmpty()) continue
            if (n == qNorm || n == "required") continue
            if (sectionHeaders.any { n.contains(it) }) continue
            // Só tenta onde parece label de opção
            if (line.height <= 0) continue
            if (looksLikeFilledRadioNearLine(bm, line) || looksLikeCheckedBoxNearLine(bm, line)) return true
        }
        return false
    }

    private fun looksLikeFilledRadioNearLine(
        bm: Bitmap,
        line: com.example.safeguardassistant.OcrTextExtractor.OcrTextLine,
    ): Boolean {
        val r = line.height.coerceIn(8, 16)
        val cy = (line.y + line.height / 2f).toInt().coerceIn(0, bm.height - 1)
        val probeXs = listOf(
            (line.x - (line.height * 1.6f)).toInt(),
            (line.x - (line.height * 1.2f)).toInt(),
            (line.x - (line.height * 0.85f)).toInt(),
        ).map { it.coerceIn(0, bm.width - 1) }
        for (cx in probeXs) {
            if (cx - r < 0 || cy - r < 0 || cx + r >= bm.width || cy + r >= bm.height) continue

            var innerSum = 0f
            var innerCount = 0
            var ringSum = 0f
            var ringCount = 0
            var innerDark = 0
            val r2 = r * r
            val innerR = (r * 0.55f)
            val innerR2 = innerR * innerR
            val ringIn = (r * 0.72f)
            val ringOut = (r * 1.0f)
            val ringIn2 = ringIn * ringIn
            val ringOut2 = ringOut * ringOut
            for (dy in -r..r) {
                for (dx in -r..r) {
                    val d2 = (dx * dx + dy * dy).toFloat()
                    if (d2 > r2) continue
                    val c = bm.getPixel(cx + dx, cy + dy)
                    val rr = ((c shr 16) and 0xFF).toFloat()
                    val gg = ((c shr 8) and 0xFF).toFloat()
                    val bb = (c and 0xFF).toFloat()
                    val lum = 0.299f * rr + 0.587f * gg + 0.114f * bb
                    if (d2 <= innerR2) {
                        innerSum += lum
                        innerCount++
                        if (lum < 95f) innerDark++
                    } else if (d2 in ringIn2..ringOut2) {
                        ringSum += lum
                        ringCount++
                    }
                }
            }
            if (innerCount == 0 || ringCount == 0) continue
            val innerAvg = innerSum / innerCount
            val ringAvg = ringSum / ringCount
            val darkRatio = innerDark.toFloat() / innerCount.toFloat()
            if ((innerAvg < 122f && ringAvg - innerAvg > 18f) || darkRatio > 0.62f) return true
        }
        return false
    }

    /**
     * Hard visual guard. Se não conseguir determinar com confiança, devolve [VisualGuardState.UNKNOWN].
     */
    fun detectFromScreenshot(
        blockRect: Rect,
        screenshot: Bitmap?,
    ): VisualGuardResult {
        val bm = screenshot ?: return VisualGuardResult(VisualGuardState.UNKNOWN, "no_screenshot")
        if (bm.isRecycled) return VisualGuardResult(VisualGuardState.UNKNOWN, "recycled_screenshot")
        val w = blockRect.width().coerceAtLeast(1)
        val leftPad = max(26, min(128, (w * 0.38f).toInt()))
        val rightPad = max(28, (w * 0.55f).toInt())
        val expanded = Rect(
            max(0, blockRect.left - leftPad),
            max(0, blockRect.top - 14),
            min(bm.width, blockRect.right + rightPad),
            min(bm.height, blockRect.bottom + 14),
        )
        val cropRect = blockRectForBitmap(expanded, bm) ?: return VisualGuardResult(
            VisualGuardState.UNKNOWN,
            "invalid_block_rect",
        )
        val crop = try {
            Bitmap.createBitmap(
                bm,
                cropRect.left,
                cropRect.top,
                cropRect.width().coerceAtLeast(1),
                cropRect.height().coerceAtLeast(1),
            )
        } catch (_: Exception) {
            return VisualGuardResult(VisualGuardState.UNKNOWN, "crop_failed")
        }
        return try {
            val ocrLines = com.example.safeguardassistant.OcrTextExtractor.recognizeSync(crop)
                .getOrNull()
                ?.first
                ?.filter { it.text.trim().isNotEmpty() }
                .orEmpty()
            if (ocrLines.isEmpty()) {
                return VisualGuardResult(VisualGuardState.UNKNOWN, "ocr_empty_in_crop")
            }
            if (hasGreenRequiredInCrop(crop, ocrLines)) {
                return VisualGuardResult(VisualGuardState.ANSWERED, "green_required_badge")
            }
            if (hasGreenBadgeFallbackInCrop(crop, ocrLines)) {
                return VisualGuardResult(VisualGuardState.ANSWERED, "green_badge_fallback")
            }
            if (hasVisualSelectedRadioInCrop(crop, ocrLines)) {
                return VisualGuardResult(VisualGuardState.ANSWERED, "selected_radio_visual")
            }
            if (hasVisualFieldValueInCrop(ocrLines)) {
                return VisualGuardResult(VisualGuardState.ANSWERED, "field_value_visual")
            }
            val hasOptionLike = ocrLines.any { l ->
                val n = normalizeText(l.text)
                n in valueIgnore || n == "yes" || n == "no"
            }
            if (hasOptionLike) {
                // Conservador: opções visíveis sem prova de seleção/valor ainda é ambíguo.
                return VisualGuardResult(VisualGuardState.UNKNOWN, "options_visible_ambiguous")
            }
            VisualGuardResult(VisualGuardState.UNKNOWN, "insufficient_visual_confidence")
        } finally {
            if (!crop.isRecycled) crop.recycle()
        }
    }

    private fun blockRectForBitmap(blockRect: Rect, bm: Bitmap): Rect? {
        val l = blockRect.left.coerceIn(0, bm.width - 1)
        val t = blockRect.top.coerceIn(0, bm.height - 1)
        val r = blockRect.right.coerceIn(l + 1, bm.width)
        val b = blockRect.bottom.coerceIn(t + 1, bm.height)
        if (r <= l || b <= t) return null
        return Rect(l, t, r, b)
    }

    private fun hasGreenRequiredInCrop(
        crop: Bitmap,
        lines: List<com.example.safeguardassistant.OcrTextExtractor.OcrTextLine>,
    ): Boolean {
        val req = lines.filter { normalizeText(it.text).startsWith("required") }
        if (req.isEmpty()) return false
        for (line in req) {
            val rois = listOf(
                Rect(
                    max(0, line.x - max(8, line.width / 4)),
                    max(0, line.y - max(6, line.height / 3)),
                    min(crop.width - 1, line.x + line.width + max(12, line.width / 3)),
                    min(crop.height - 1, line.y + line.height + max(8, line.height / 3)),
                ),
                Rect(
                    max(0, line.x - max(14, line.width / 3)),
                    max(0, line.y - max(9, line.height / 2)),
                    min(crop.width - 1, line.x + line.width + max(18, line.width / 2)),
                    min(crop.height - 1, line.y + line.height + max(11, line.height / 2)),
                ),
            )
            for (roi in rois) {
                if (roi.right <= roi.left || roi.bottom <= roi.top) continue
                if (isGreenDominantRegion(crop, roi, 0.16f)) return true
            }
        }
        return false
    }

    private fun hasVisualSelectedRadioInCrop(
        crop: Bitmap,
        lines: List<com.example.safeguardassistant.OcrTextExtractor.OcrTextLine>,
    ): Boolean {
        for (line in lines) {
            val n = normalizeText(line.text)
            if (n.isEmpty() || n == "required") continue
            if (sectionHeaders.any { n.contains(it) }) continue
            if (!isLikelyOptionLabelForVisual(n)) continue
            if (looksLikeFilledRadioNearLine(crop, line) || looksLikeCheckedBoxNearLine(crop, line)) return true
        }
        return false
    }

    private fun hasVisualFieldValueInCrop(
        lines: List<com.example.safeguardassistant.OcrTextExtractor.OcrTextLine>,
    ): Boolean {
        for (line in lines) {
            val raw = line.text.trim()
            val n = normalizeText(raw)
            if (n.isEmpty()) continue
            if (n in valueIgnore) continue
            if (sectionHeaders.any { n.contains(it) }) continue
            if (n.contains("?")) continue
            if (isPlaceholderish(n)) continue
            if (isLikelyOptionLabelForVisual(n)) continue
            // número/data/texto curto sem aparência de pergunta
            val looksLikeDate = Regex("\\b\\d{2}/\\d{2}/\\d{4}\\b").containsMatchIn(raw)
            val looksLikeTime = Regex("\\b\\d{1,2}:\\d{2}\\b").containsMatchIn(raw)
            val hasDigits = raw.any { it.isDigit() }
            val hasMultiWord = raw.contains(" ") && raw.split(" ").count { it.isNotBlank() } >= 2
            val looksLikeValue = looksLikeDate ||
                looksLikeTime ||
                Regex("^\\d{1,6}(\\.\\d+)?$").matches(raw) ||
                (raw.length in 2..40 && !raw.endsWith("?") && (hasDigits || hasMultiWord))
            if (looksLikeValue) return true
        }
        return false
    }

    private fun hasGreenBadgeFallbackInCrop(
        crop: Bitmap,
        lines: List<com.example.safeguardassistant.OcrTextExtractor.OcrTextLine>,
    ): Boolean {
        if (lines.isEmpty()) return false
        // Fallback: procura mancha verde retangular no lado direito, alinhada
        // horizontalmente com alguma linha do bloco (onde costuma estar o badge Required).
        for (line in lines) {
            val n = normalizeText(line.text)
            if (n.contains("main structure") || n.contains("check out")) continue
            val y0 = max(0, line.y - 4)
            val y1 = min(crop.height - 1, line.y + line.height + 4)
            if (y1 <= y0) continue
            val rois = listOf(
                Rect(
                    (crop.width * 0.62f).toInt().coerceIn(0, crop.width - 1),
                    y0,
                    (crop.width * 0.98f).toInt().coerceIn(1, crop.width - 1),
                    y1,
                ),
                Rect(
                    (crop.width * 0.72f).toInt().coerceIn(0, crop.width - 1),
                    y0,
                    (crop.width * 0.98f).toInt().coerceIn(1, crop.width - 1),
                    y1,
                ),
            )
            for (roi in rois) {
                if (roi.right <= roi.left || roi.bottom <= roi.top) continue
                if (isGreenDominantRegion(crop, roi, 0.20f)) return true
            }
        }
        return false
    }

    private fun isLikelyOptionLabelForVisual(normalized: String): Boolean {
        if (normalized in radioOptionLabels) return true
        if (normalized in valueIgnore) return true
        if (normalized.contains("?")) return false
        val words = normalized.split(" ").filter { it.isNotBlank() }
        return normalized.length <= 14 && words.size in 1..3
    }

    private fun looksLikeCheckedBoxNearLine(
        bm: Bitmap,
        line: com.example.safeguardassistant.OcrTextExtractor.OcrTextLine,
    ): Boolean {
        val s = line.height.coerceIn(10, 20)
        val cy = (line.y + line.height / 2f).toInt().coerceIn(0, bm.height - 1)
        val probeXs = listOf(
            (line.x - (line.height * 1.8f)).toInt(),
            (line.x - (line.height * 1.35f)).toInt(),
            (line.x - (line.height * 1.0f)).toInt(),
        ).map { it.coerceIn(0, bm.width - 1) }
        for (cx in probeXs) {
            val left = (cx - s / 2).coerceIn(0, bm.width - 1)
            val top = (cy - s / 2).coerceIn(0, bm.height - 1)
            val right = (left + s).coerceIn(left + 1, bm.width - 1)
            val bottom = (top + s).coerceIn(top + 1, bm.height - 1)
            if (right <= left || bottom <= top) continue

            val w = (right - left).coerceAtLeast(1)
            val h = (bottom - top).coerceAtLeast(1)
            val padX = (w * 0.2f).toInt().coerceAtLeast(1)
            val padY = (h * 0.2f).toInt().coerceAtLeast(1)

            var innerTotal = 0
            var innerDark = 0
            var innerVeryDark = 0
            var edgeTotal = 0
            var edgeDark = 0
            var y = top
            while (y <= bottom) {
                var x = left
                while (x <= right) {
                    val c = bm.getPixel(x, y)
                    val r = (c shr 16) and 0xFF
                    val g = (c shr 8) and 0xFF
                    val b = c and 0xFF
                    val lum = 0.299f * r + 0.587f * g + 0.114f * b
                    val isEdge = (x - left) <= 1 || (right - x) <= 1 || (y - top) <= 1 || (bottom - y) <= 1
                    val inInner = x >= left + padX && x <= right - padX && y >= top + padY && y <= bottom - padY
                    if (isEdge) {
                        edgeTotal++
                        if (lum < 130f) edgeDark++
                    }
                    if (inInner) {
                        innerTotal++
                        if (lum < 112f) innerDark++
                        if (lum < 82f) innerVeryDark++
                    }
                    x += 1
                }
                y += 1
            }
            if (innerTotal == 0 || edgeTotal == 0) continue
            val innerDarkRatio = innerDark.toFloat() / innerTotal.toFloat()
            val innerVeryDarkRatio = innerVeryDark.toFloat() / innerTotal.toFloat()
            val edgeDarkRatio = edgeDark.toFloat() / edgeTotal.toFloat()
            if ((innerDarkRatio > 0.38f && edgeDarkRatio > 0.26f) || innerVeryDarkRatio > 0.22f) return true
        }
        return false
    }

    private fun isGreenDominantRegion(crop: Bitmap, roi: Rect, baseRatio: Float): Boolean {
        var total = 0
        var greenish = 0
        var lumSum = 0f
        var y = roi.top
        while (y <= roi.bottom) {
            var x = roi.left
            while (x <= roi.right) {
                val c = crop.getPixel(x, y)
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val lum = 0.299f * r + 0.587f * g + 0.114f * b
                lumSum += lum
                total++
                x += 2
            }
            y += 2
        }
        if (total == 0) return false
        val avgLum = lumSum / total.toFloat()
        val gFloor = if (avgLum < 95f) 78 else 92
        val ratioThreshold = if (avgLum < 95f) max(0.12f, baseRatio - 0.05f) else baseRatio

        y = roi.top
        while (y <= roi.bottom) {
            var x = roi.left
            while (x <= roi.right) {
                val c = crop.getPixel(x, y)
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                if (g > r + 16 && g > b + 16 && g > gFloor) greenish++
                x += 2
            }
            y += 2
        }
        return greenish.toFloat() / total.toFloat() > ratioThreshold
    }

    private fun nodesInRect(
        a11y: List<AccessibilityTextNode>,
        r: Rect,
    ): List<AccessibilityTextNode> {
        if (r.isEmpty) return emptyList()
        return a11y.filter { n ->
            val b = n.bounds
            val cx = (b.left + b.right) / 2
            val cy = (b.top + b.bottom) / 2
            rectContainsPoint(r, cx, cy) || Rect.intersects(b, r)
        }
    }

    /** Bordas esquerda/topo inclusivas, direita/fundo exclusivas (como [Rect.contains]). */
    private fun rectContainsPoint(rect: Rect, x: Int, y: Int): Boolean =
        x >= rect.left && x < rect.right && y >= rect.top && y < rect.bottom

    /**
     * O OCR por vezes gera bounds muito justos (ou corta a bolinha do rádio).
     * Expandimos um pouco para não perder o estado marcado no mesmo bloco.
     */
    private fun expandedBlockRect(b: QuestionBlockF): Rect {
        val src = b.bounds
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
}
