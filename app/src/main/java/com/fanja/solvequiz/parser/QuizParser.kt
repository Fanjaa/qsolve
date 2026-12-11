package com.fanja.solvequiz.parser

import android.graphics.Rect
import com.fanja.solvequiz.data.GeminiAnswer
import com.fanja.solvequiz.data.ParsedQuiz
import com.fanja.solvequiz.data.QuizOption
import com.fanja.solvequiz.data.ReadSource
import com.fanja.solvequiz.data.ScreenTextNode
import java.security.MessageDigest
import kotlin.math.abs

/**
 * Dynamic, coordinate-agnostic quiz parser for both Accessibility UI trees
 * and ML Kit OCR text blocks.
 */
object QuizParser {

    private val PROGRESS_REGEX = Regex(
        """^(soal|pertanyaan|question|quiz|no\.?)\s*\d+\s*(/|dari|of)\s*\d+$|^\d+\s*/\s*\d+$""",
        RegexOption.IGNORE_CASE
    )
    private val TIMER_REGEX = Regex(
        """^(detik\s*tersisa|sisa\s*waktu|waktu\s*tersisa|time\s*left|timer|waktu|skor|score|poin|point|nyawa|streak).*$|^\d{1,3}([.,]\d+)?\s*(s|sec|detik|dtk)?$|^\d{1,2}:\d{2}$""",
        RegexOption.IGNORE_CASE
    )
    private val INSTRUCTION_REGEX = Regex(
        """^(pilih|tap|klik|jawab|select|choose)\s+(satu\s+)?(jawaban|opsi|pilihan|the\s+correct).*$""",
        RegexOption.IGNORE_CASE
    )
    private val NON_OPTION_ACTION_REGEX = Regex(
        """^(lanjut|lanjutkan|selanjutnya|next|next\s+question|lewati|skip|kirim|kirim\s+jawaban|submit|submit\s+answer|kembali|back|bantuan|hint|selesai|finish|done|mulai|start|berikutnya|soal\s+berikutnya|soal\s+selanjutnya|continue|check|cek|konfirmasi|confirm|simpan\s*&\s*lanjut|save\s*&\s*next)(\s*[>→»❯›▸▶])?$""",
        RegexOption.IGNORE_CASE
    )
    private val NEXT_SUBMIT_REGEX = Regex(
        """^(lanjut|lanjutkan|selanjutnya|next|next\s+question|berikutnya|soal\s+berikutnya|soal\s+selanjutnya|continue|submit|submit\s+answer|kirim|kirim\s+jawaban|check|cek|selesai|finish|done|konfirmasi|confirm|simpan\s*&\s*lanjut|save\s*&\s*next)(\s*[>→»❯›▸▶])?$""",
        RegexOption.IGNORE_CASE
    )

    private val INLINE_OPTION_REGEX = Regex(
        """^\(?([A-F])\)?[\.\)\:\-\s]\s*(.+)$""",
        RegexOption.IGNORE_CASE
    )
    private val STANDALONE_LETTER_REGEX = Regex(
        """^\(?([A-F])\)?[\.\)\:]?$""",
        RegexOption.IGNORE_CASE
    )

    fun parse(
        rawNodes: List<ScreenTextNode>,
        screenWidth: Int,
        screenHeight: Int,
        source: ReadSource
    ): ParsedQuiz? {
        if (rawNodes.isEmpty() || screenHeight <= 0 || screenWidth <= 0) return null

        val filtered = rawNodes
            .map { it.copy(text = it.text.replace('\n', ' ').replace(Regex("\\s+"), " ").trim()) }
            .filter { node ->
                node.text.isNotEmpty() &&
                    node.bounds.width() > 4 &&
                    node.bounds.height() > 4 &&
                    node.bounds.bottom > 0 &&
                    node.bounds.top < screenHeight &&
                    !isNoiseText(node.text, node.bounds, screenHeight)
            }
            .sortedWith(compareBy<ScreenTextNode> { it.bounds.top }.thenBy { it.bounds.left })

        if (filtered.isEmpty()) return null

        // Strategy A: Explicit A/B/C/D options (inline or split label + text)
        val usedIndices = mutableSetOf<Int>()
        val explicitOptions = extractExplicitOptions(filtered, usedIndices)

        // Strategy B: Fallback to clickable option cards if no explicit A/B/C/D labels exist
        val options = if (explicitOptions.size >= 2) {
            explicitOptions
        } else {
            usedIndices.clear()
            extractImplicitClickableOptions(filtered, usedIndices, screenWidth, screenHeight)
        }

        if (options.isEmpty()) return null

        val firstOptionTop = options.minOf { it.bounds.top }

        // Question nodes are non-option nodes positioned above the first option
        val questionCandidates = filtered.filterIndexed { index, node ->
            index !in usedIndices &&
                node.bounds.bottom <= firstOptionTop + 24 &&
                node.text.length >= 4
        }

        val questionText = questionCandidates
            .joinToString(" ") { it.text }
            .replace(Regex("\\s+"), " ")
            .trim()

        if (questionText.length < 3) return null

        val bottomEdgeThreshold = (screenHeight * 0.96f).toInt()
        val anyOptionClipped = options.any {
            it.bounds.bottom >= bottomEdgeThreshold && it.bounds.height() < (screenHeight * 0.25f).toInt()
        }
        val needsScroll = options.size < 2 || anyOptionClipped

        val cleanForHash = questionText
            .lowercase()
            .replace(Regex("""\b\d{1,2}:\d{2}\b"""), "")
            .replace(Regex("""\b\d+([.,]\d+)?\s*(s|sec|detik|dtk)\b"""), "")
            .replace(Regex("\\s+"), " ")
            .trim()
        val hash = sha256(cleanForHash)

        return ParsedQuiz(
            question = questionText,
            options = options,
            questionHash = hash,
            needsScroll = needsScroll,
            source = source
        )
    }

    private fun isNoiseText(text: String, bounds: Rect, screenHeight: Int): Boolean {
        // Ignore status bar clock/battery at the very top
        if (bounds.top < screenHeight * 0.035f && text.length <= 8) return true
        if (PROGRESS_REGEX.matches(text)) return true
        if (TIMER_REGEX.matches(text)) return true
        if (INSTRUCTION_REGEX.matches(text)) return true
        if (NON_OPTION_ACTION_REGEX.matches(text)) return true
        return false
    }

    private fun extractExplicitOptions(
        nodes: List<ScreenTextNode>,
        usedIndices: MutableSet<Int>
    ): List<QuizOption> {
        val found = mutableMapOf<String, QuizOption>()

        for (i in nodes.indices) {
            if (i in usedIndices) continue
            val node = nodes[i]

            val inlineMatch = INLINE_OPTION_REGEX.matchEntire(node.text)
            if (inlineMatch != null) {
                val letter = inlineMatch.groupValues[1].uppercase()
                val optText = inlineMatch.groupValues[2].trim()
                if (optText.isNotEmpty() && !found.containsKey(letter)) {
                    found[letter] = QuizOption(letter, optText, Rect(node.bounds))
                    usedIndices.add(i)
                    continue
                }
            }

            val letterMatch = STANDALONE_LETTER_REGEX.matchEntire(node.text)
            if (letterMatch != null) {
                val letter = letterMatch.groupValues[1].uppercase()
                if (found.containsKey(letter)) continue

                // Find closest adjacent text node (to the right or just below)
                val partnerIdx = findClosestOptionTextIndex(node, nodes, usedIndices, i)
                if (partnerIdx != -1) {
                    val partner = nodes[partnerIdx]
                    val mergedBounds = Rect(node.bounds).apply { union(partner.bounds) }
                    found[letter] = QuizOption(letter, partner.text, mergedBounds)
                    usedIndices.add(i)
                    usedIndices.add(partnerIdx)
                }
            }
        }

        return listOf("A", "B", "C", "D", "E", "F").mapNotNull { found[it] }
    }

    private fun findClosestOptionTextIndex(
        labelNode: ScreenTextNode,
        nodes: List<ScreenTextNode>,
        usedIndices: Set<Int>,
        selfIndex: Int
    ): Int {
        var bestIdx = -1
        var bestScore = Int.MAX_VALUE
        val labelCy = labelNode.bounds.centerY()

        for (j in nodes.indices) {
            if (j == selfIndex || j in usedIndices) continue
            val candidate = nodes[j]
            if (STANDALONE_LETTER_REGEX.matches(candidate.text)) continue

            val verticalDiff = abs(candidate.bounds.centerY() - labelCy)
            val isSameRowRight = candidate.bounds.left >= labelNode.bounds.left - 16 &&
                verticalDiff <= maxOf(labelNode.bounds.height(), candidate.bounds.height(), 48)
            val isDirectlyBelow = candidate.bounds.top >= labelNode.bounds.bottom - 12 &&
                candidate.bounds.top - labelNode.bounds.bottom <= 80 &&
                abs(candidate.bounds.centerX() - labelNode.bounds.centerX()) <= 200

            if (isSameRowRight || isDirectlyBelow) {
                val dx = abs(candidate.bounds.left - labelNode.bounds.right)
                val score = verticalDiff * 3 + dx
                if (score < bestScore) {
                    bestScore = score
                    bestIdx = j
                }
            }
        }
        return bestIdx
    }

    private fun extractImplicitClickableOptions(
        nodes: List<ScreenTextNode>,
        usedIndices: MutableSet<Int>,
        screenWidth: Int,
        screenHeight: Int
    ): List<QuizOption> {
        val nextBtnTop = findNextButton(nodes, screenHeight, requireClickable = false)?.bounds?.top
            ?: screenHeight
        val minOptionTop = (screenHeight * 0.25f).toInt()
        val minOptionWidth = (screenWidth * 0.30f).toInt()
        val maxOptionHeight = (screenHeight * 0.22f).toInt()

        val clickableCandidates = nodes.withIndex().filter { (_, node) ->
            node.isClickable &&
                node.bounds.top >= minOptionTop &&
                node.bounds.bottom <= nextBtnTop + 16 &&
                node.bounds.width() >= minOptionWidth &&
                node.bounds.height() in 24..maxOptionHeight &&
                node.text.isNotBlank() &&
                !NEXT_SUBMIT_REGEX.matches(node.text)
        }

        val candidates = if (clickableCandidates.size >= 2) {
            clickableCandidates
        } else {
            // WebView fallback: some browsers do not mark <label>/radio text nodes as isClickable
            nodes.withIndex().filter { (_, node) ->
                node.bounds.top >= (screenHeight * 0.30f).toInt() &&
                    node.bounds.bottom <= nextBtnTop + 16 &&
                    node.bounds.height() in 24..maxOptionHeight &&
                    node.text.isNotBlank() &&
                    !node.text.endsWith("?") &&
                    !NEXT_SUBMIT_REGEX.matches(node.text)
            }
        }

        if (candidates.size < 2) return emptyList()

        // Find the largest contiguous vertical or 2x2 grid cluster with matching height/width
        var bestCluster = emptyList<IndexedValue<ScreenTextNode>>()
        for (startIdx in candidates.indices) {
            val anchor = candidates[startIdx].value
            val cluster = mutableListOf(candidates[startIdx])
            for (j in startIdx + 1 until candidates.size) {
                val cand = candidates[j].value
                val sameWidth = abs(cand.bounds.width() - anchor.bounds.width()) <= maxOf(anchor.bounds.width() * 0.25f, 40f)
                val sameHeight = abs(cand.bounds.height() - anchor.bounds.height()) <= maxOf(anchor.bounds.height() * 0.35f, 24f)
                val closeVertically = cand.bounds.top - cluster.last().value.bounds.bottom <= (screenHeight * 0.14f).toInt()
                if (sameWidth && sameHeight && closeVertically) {
                    cluster.add(candidates[j])
                }
            }
            if (cluster.size in 2..6 && cluster.size > bestCluster.size) {
                bestCluster = cluster
            }
        }

        val selected = if (bestCluster.size >= 2) {
            bestCluster
        } else if (clickableCandidates.size in 2..6) {
            clickableCandidates
        } else {
            return emptyList()
        }

        if (selected.size < 2) return emptyList()

        val letters = listOf("A", "B", "C", "D", "E", "F")
        return selected.mapIndexed { idx, indexedNode ->
            usedIndices.add(indexedNode.index)
            QuizOption(
                letter = letters[idx],
                text = indexedNode.value.text,
                bounds = Rect(indexedNode.value.bounds)
            )
        }
    }

    /**
     * Matches Gemini's JSON answer against currently visible options.
     * Prioritizes option text match, falling back to option letter if text was truncated.
     */
    fun matchOption(answer: GeminiAnswer, options: List<QuizOption>): QuizOption? {
        if (options.isEmpty()) return null
        val targetText = normalize(answer.text)
        val targetLetter = answer.answer.trim().uppercase()

        if (targetText.isNotEmpty()) {
            // 1. Exact normalized match
            options.firstOrNull { normalize(it.text) == targetText }?.let { return it }

            // 2. Containment match (handles truncated option text)
            options.firstOrNull {
                val normOpt = normalize(it.text)
                normOpt.contains(targetText) || targetText.contains(normOpt)
            }?.let { return it }

            // 3. Best word-overlap score
            val targetTokens = targetText.split(" ").filter { it.isNotBlank() }.toSet()
            if (targetTokens.isNotEmpty()) {
                val best = options.maxByOrNull { opt ->
                    val optTokens = normalize(opt.text).split(" ").filter { it.isNotBlank() }.toSet()
                    optTokens.intersect(targetTokens).size
                }
                if (best != null) {
                    val bestTokens = normalize(best.text).split(" ").filter { it.isNotBlank() }.toSet()
                    if (bestTokens.intersect(targetTokens).isNotEmpty()) {
                        return best
                    }
                }
            }
        }

        // 4. Fallback to option letter
        if (targetLetter.isNotEmpty()) {
            return options.firstOrNull { it.letter.equals(targetLetter, ignoreCase = true) }
        }
        return null
    }

    /**
     * Finds a Next / Continue / Submit button if present in the lower area of the screen.
     */
    fun findNextButton(
        rawNodes: List<ScreenTextNode>,
        screenHeight: Int,
        requireClickable: Boolean = true
    ): ScreenTextNode? {
        if (rawNodes.isEmpty() || screenHeight <= 0) return null
        val minTop = (screenHeight * 0.20f).toInt()
        return rawNodes
            .asSequence()
            .map { it.copy(text = it.text.replace('\n', ' ').replace(Regex("\\s+"), " ").trim()) }
            .filter { node ->
                (!requireClickable || node.isClickable) &&
                    node.bounds.top >= minTop &&
                    node.bounds.width() > 10 &&
                    node.bounds.height() > 10 &&
                    NEXT_SUBMIT_REGEX.matches(node.text)
            }
            .maxByOrNull { it.bounds.bottom }
    }

    fun isSameQuestion(q1: String, q2: String): Boolean {
        val t1 = normalize(q1).split(" ").filter { it.length >= 2 && !it.all(Char::isDigit) }.toSet()
        val t2 = normalize(q2).split(" ").filter { it.length >= 2 && !it.all(Char::isDigit) }.toSet()
        if (t1.isEmpty() || t2.isEmpty()) return false
        val intersection = t1.intersect(t2).size
        val union = t1.union(t2).size
        return union > 0 && (intersection.toFloat() / union.toFloat()) >= 0.85f
    }

    private fun normalize(input: String): String =
        input.lowercase().replace(Regex("[^a-z0-9\\s]"), " ").replace(Regex("\\s+"), " ").trim()

    fun sha256(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
