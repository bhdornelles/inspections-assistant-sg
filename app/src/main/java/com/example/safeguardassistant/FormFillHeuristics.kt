package com.example.safeguardassistant

/**
 * Critérios de paragem para o preenchimento em ciclo.
 */
object FormFillHeuristics {

    /** Secção Comments: automação para aqui; inspetor escreve manualmente. */
    fun shouldStopAtCommentsSection(visibleTexts: List<String>): Boolean {
        if (visibleTexts.isEmpty()) return false
        val blob = visibleTexts.joinToString("\n").lowercase()
        if (blob.contains("enter comments")) return true
        val hasCheckout = blob.contains("check out")
        val hasCommentsLabel = visibleTexts.any { it.trim().equals("Comments", ignoreCase = true) }
        return hasCheckout && hasCommentsLabel
    }
}
