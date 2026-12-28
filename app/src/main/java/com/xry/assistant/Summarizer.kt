package com.xry.assistant

/** Offline extractive summary: keeps the sentences whose words are most frequent in the text. */
object Summarizer {
    private val stopWords = ("في من على الى عن مع هذا هذه التي الذي ان او ثم لا ما كان كل قد هو هي و " +
        "the a an of to in and is are was for on that this with as it be by or at from").split(' ').map(Commands::normalize).toSet()

    private fun tokens(s: String) = Regex("[\\p{L}\\p{N}]+").findAll(Commands.normalize(s)).map { it.value }
        .filter { it.length > 1 && it !in stopWords }.toList()

    fun summarize(text: String, max: Int = 4): String {
        val sentences = text.split(Regex("(?<=[.!?؟])\\s+|\\n+")).map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        // Short fragments on a screen are mostly buttons and labels.
        val candidates = sentences.filter { tokens(it).size >= 4 }
        if (candidates.size <= max) return candidates.ifEmpty { sentences }.joinToString("\n") { "• $it" }
        val freq = candidates.flatMap(::tokens).groupingBy { it }.eachCount()
        return candidates.withIndex()
            .sortedByDescending { (_, s) -> tokens(s).let { t -> t.sumOf { freq.getValue(it) }.toDouble() / (t.size + 5) } }
            .take(max).sortedBy { it.index }.joinToString("\n") { "• ${it.value}" }
    }
}
