package com.example.safeguardassistant.form

import android.graphics.Bitmap
import android.graphics.Rect
import com.example.safeguardassistant.OcrTextExtractor
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Âncora primária: cada badge "Required" no ecrã → bloco de pergunta com cor RED/GREEN.
 */
object BadgeScanner {

    private val idGen = AtomicInteger(0)

    private val sectionHeaders = setOf(
        "loan information", "general", "main structure", "detached structures",
        "yard", "utilities", "check out", "checkout", "general condition", "damages",
    )
    private val optionLabels = setOf(
        "yes", "no", "unknown", "none", "select", "good", "fair", "poor", "stable",
        "occupied", "owner", "non-owner", "broker", "not for sale", "direct contact",
        "1", "2", "3", "4", "snow covered",
    )

    fun scan(
        ocrLinesRaw: List<OcrTextExtractor.OcrTextLine>,
        screenshot: Bitmap?,
        screenW: Int,
        screenH: Int,
    ): List<QuestionBlockF> {
        if (ocrLinesRaw.isEmpty()) return emptyList()
        val sorted = ocrLinesRaw
            .filter { it.text.trim().isNotEmpty() }
            .sortedBy { it.y }
        val badgeLines = sorted.filter { line ->
            normalize(line.text).startsWith("required")
        }
        if (badgeLines.isEmpty()) return emptyList()

        val blocks = badgeLines.mapIndexed { index, badgeLine ->
            val nextBadgeY = badgeLines.getOrNull(index + 1)?.y ?: (screenH + 1000)
            val badgeColor = classifyBadgeAtLine(badgeLine, ocrLinesRaw, screenshot, screenW)
            val questionLine = findQuestionLine(sorted, badgeLine, badgeLines, index)
            val questionText = questionLine?.text?.trim().orEmpty()
                .ifBlank { "[unknown question]" }
            val bandTop = questionLine?.y ?: max(0, badgeLine.y - 40)
            val bandBottom = nextBadgeY
            val inBand = sorted.filter { it.y >= bandTop && it.y < bandBottom }
            val options = inBand
                .filter { it !== questionLine && it !== badgeLine }
                .filter { isOptionLine(it.text) }
                .map { line ->
                    QuestionOptionF(
                        label = line.text.trim(),
                        normalizedLabel = line.text.trim().lowercase(Locale.ROOT),
                        bounds = Rect(
                            line.x,
                            line.y,
                            line.x + line.width.coerceAtLeast(1),
                            line.y + line.height.coerceAtLeast(1),
                        ),
                    )
                }
            val bounds = blockBounds(inBand, questionLine, badgeLine, screenW, screenH)
            val inputType = inferInputType(questionText, options.map { it.label }, inBand)
            val answered = badgeColor == RequiredBadgeColor.GREEN
            QuestionBlockF(
                id = "bf_${index}_${idGen.incrementAndGet()}",
                questionText = questionText,
                normalizedQuestion = questionText.lowercase(Locale.ROOT),
                options = options,
                inputType = inputType,
                required = true,
                answered = answered,
                answerReason = if (answered) "required-green-badge" else null,
                answerState = if (answered) AnswerStatus.ANSWERED else AnswerStatus.UNANSWERED,
                requiredBadgeColor = badgeColor,
                bounds = bounds,
                blockConfidence = if (questionText != "[unknown question]") 0.9f else 0.4f,
                source = SourceBlend.OCR,
                ocrLinesInBand = inBand,
            )
        }
        return blocks.sortedBy { it.bounds.top }
    }

    fun pendingRedTopToBottom(blocks: List<QuestionBlockF>): List<QuestionBlockF> =
        blocks.filter {
            it.requiredBadgeColor == RequiredBadgeColor.RED &&
                it.answerState == AnswerStatus.UNANSWERED &&
                !isNoiseQuestion(it.questionText)
        }.sortedBy { it.bounds.top }

    private fun isNoiseQuestion(question: String): Boolean {
        val n = question.lowercase(Locale.ROOT)
        if (n.contains("safeguard properties")) return true
        if (n.contains("marpat") || n.contains("abingdon")) return true
        if (n.matches(Regex(".*\\d{5}(-\\d{4})?.*"))) return true
        return false
    }

    fun hasRedPending(blocks: List<QuestionBlockF>): Boolean =
        blocks.any {
            it.requiredBadgeColor == RequiredBadgeColor.RED &&
                it.answerState == AnswerStatus.UNANSWERED
        }

    private fun classifyBadgeAtLine(
        badgeLine: OcrTextExtractor.OcrTextLine,
        ocrLinesRaw: List<OcrTextExtractor.OcrTextLine>,
        screenshot: Bitmap?,
        screenW: Int,
    ): RequiredBadgeColor {
        val block = QuestionBlockF(
            id = "syn",
            questionText = "",
            normalizedQuestion = "",
            options = emptyList(),
            inputType = InputType.UNKNOWN,
            required = true,
            bounds = Rect(
                0,
                max(0, badgeLine.y - 10),
                screenW.coerceAtLeast(1),
                badgeLine.y + badgeLine.height + 14,
            ),
            ocrLinesInBand = listOf(badgeLine),
        )
        val detected = AnswerStateDetector.detectRequiredBadgeColor(block, ocrLinesRaw, screenshot)
        if (detected != RequiredBadgeColor.UNKNOWN) return detected
        // Badge sólido vermelho com texto branco: se OCR achou "required", tratar como RED.
        return RequiredBadgeColor.RED
    }

    private fun findQuestionLine(
        sorted: List<OcrTextExtractor.OcrTextLine>,
        badgeLine: OcrTextExtractor.OcrTextLine,
        allBadges: List<OcrTextExtractor.OcrTextLine>,
        badgeIndex: Int,
    ): OcrTextExtractor.OcrTextLine? {
        val badgeCy = badgeLine.y + badgeLine.height / 2
        val prevBadgeY = if (badgeIndex > 0) allBadges[badgeIndex - 1].y else -1000
        val candidates = sorted.filter { line ->
            if (line === badgeLine) return@filter false
            val n = normalize(line.text)
            if (n.startsWith("required")) return@filter false
            if (isSectionHeader(n)) return@filter false
            if (isNoiseLine(n)) return@filter false
            val cy = line.y + line.height / 2
            cy in (prevBadgeY + 4)..(badgeCy + 24) &&
                line.x < badgeLine.x + 40
        }
        return candidates
            .maxByOrNull { scoreQuestionCandidate(it.text) }
    }

    private fun scoreQuestionCandidate(text: String): Int {
        val t = text.trim()
        val n = normalize(t)
        var score = t.length
        if ('?' in t) score += 80
        if (n in optionLabels) score -= 100
        if (t.length <= 3) score -= 50
        return score
    }

    private fun blockBounds(
        inBand: List<OcrTextExtractor.OcrTextLine>,
        questionLine: OcrTextExtractor.OcrTextLine?,
        badgeLine: OcrTextExtractor.OcrTextLine,
        screenW: Int,
        screenH: Int,
    ): Rect {
        val lines = if (inBand.isNotEmpty()) inBand else listOfNotNull(questionLine, badgeLine)
        var l = lines.minOf { it.x }
        var t = lines.minOf { it.y }
        var r = lines.maxOf { it.x + it.width.coerceAtLeast(0) }
        var b = lines.maxOf { it.y + it.height.coerceAtLeast(0) }
        l = l.coerceIn(0, screenW)
        t = t.coerceIn(0, screenH)
        r = r.coerceAtLeast(l + 4).coerceAtMost(screenW.coerceAtLeast(1))
        b = b.coerceAtLeast(t + 4).coerceAtMost(screenH.coerceAtLeast(1))
        return Rect(l, t, r, b)
    }

    private fun inferInputType(
        question: String,
        options: List<String>,
        inBand: List<OcrTextExtractor.OcrTextLine>,
    ): InputType {
        val q = question.lowercase(Locale.ROOT)
        val olow = options.map { it.lowercase(Locale.ROOT) }
        if (olow.size == 2 && olow.toSet() == setOf("yes", "no")) return InputType.YES_NO
        if (inBand.any { normalize(it.text) == "select" } ||
            options.any { it.equals("select", true) }
        ) {
            return InputType.DROPDOWN
        }
        if (q.contains("grass height") || q.contains("inches")) return InputType.NUMBER
        if (q.contains("evidence") || q.contains("what did they") || q.contains("comments")) {
            return InputType.TEXT
        }
        if (q.contains("property value") || q.any { it.isDigit() }) return InputType.NUMBER
        return if (options.size > 1) InputType.SINGLE_CHOICE else InputType.UNKNOWN
    }

    private fun isOptionLine(text: String): Boolean {
        val n = normalize(text)
        if (n.isEmpty() || n.startsWith("required")) return false
        if (isSectionHeader(n)) return false
        if (n.startsWith("enter ")) return false
        if (n == "select") return true
        return n in optionLabels || n.length <= 24
    }

    private fun isSectionHeader(n: String): Boolean =
        sectionHeaders.any { n == it || n.contains(it) } ||
            (n.length <= 22 && n == n.uppercase(Locale.ROOT) && n.contains(' '))

    private fun isNoiseLine(n: String): Boolean {
        if (n.contains("safeguard properties")) return true
        if (n.contains("camera") || n.contains("gallery") || n.contains("queue")) return true
        if (n.contains("stations")) return true
        if (n.matches(Regex(".*\\d{2}/\\d{2}/\\d{4}.*"))) return false
        return false
    }

    private fun normalize(s: String): String =
        s.substringBefore("@@")
            .replace("\n", " ")
            .trim()
            .lowercase(Locale.ROOT)
            .replace(Regex("\\s+"), " ")
}
