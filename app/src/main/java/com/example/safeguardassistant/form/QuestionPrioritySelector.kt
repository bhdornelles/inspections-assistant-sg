package com.example.safeguardassistant.form

object QuestionPrioritySelector {

    /**
     * Candidatos em ordem de prioridade (topo → baixo):
     * - Modo estrito: só Required RED + UNANSWERED
     * - Modo normal: Required RED, depois Required UNKNOWN, depois opcionais
     */
    fun selectNextToFill(
        blocks: List<QuestionBlockF>,
        onlyRequiredRed: Boolean = false,
    ): QuestionBlockF? = orderedCandidates(blocks, onlyRequiredRed).firstOrNull()

    fun orderedCandidates(
        blocks: List<QuestionBlockF>,
        onlyRequiredRed: Boolean = false,
    ): List<QuestionBlockF> {
        val sorted = blocks.sortedBy { it.bounds.top }
        val requiredRed = sorted.filter {
            it.required &&
                it.answerState == AnswerStatus.UNANSWERED &&
                it.requiredBadgeColor == RequiredBadgeColor.RED
        }
        if (onlyRequiredRed) return requiredRed

        val requiredUnknown = sorted.filter {
            it.required &&
                it.answerState == AnswerStatus.UNANSWERED &&
                it.requiredBadgeColor == RequiredBadgeColor.UNKNOWN
        }
        val optional = sorted.filter { !it.required && it.answerState == AnswerStatus.UNANSWERED }
        return requiredRed + requiredUnknown + optional
    }

    /** Tela tratada quando não há Required RED pendente (modo estrito). */
    fun allAnsweredOrHandled(
        blocks: List<QuestionBlockF>,
        onlyRequiredRed: Boolean = false,
    ): Boolean {
        if (blocks.isEmpty()) return true
        if (onlyRequiredRed) {
            return blocks.none {
                it.required &&
                    it.answerState == AnswerStatus.UNANSWERED &&
                    it.requiredBadgeColor == RequiredBadgeColor.RED
            }
        }
        return blocks.all {
            it.answerState == AnswerStatus.ANSWERED ||
                it.answerState == AnswerStatus.UNCERTAIN
        }
    }
}
