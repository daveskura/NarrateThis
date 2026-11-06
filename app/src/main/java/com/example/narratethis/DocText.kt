package com.example.narratethis

import java.text.BreakIterator
import java.util.Locale

/** One spoken unit (usually a sentence). [start]/[end] are offsets into [DocText.text]. */
data class Chunk(val start: Int, val end: Int, val paragraph: Int)

/**
 * A paragraph of the document and the range of chunks it contains. [heading] is the heading
 * level (0 = title, 1 = Heading 1, ...) when the source document marked it as a heading.
 */
data class Paragraph(
    val start: Int,
    val end: Int,
    val firstChunk: Int,
    val lastChunk: Int,
    val heading: Int? = null,
)

/** A chapter: the paragraph it starts at and its title. */
data class Chapter(val paragraph: Int, val title: String)

/** First of the private-use characters that mark a heading line (see [headingMarker]). */
private const val HEADING_MARK = ''
private const val MAX_HEADING_LEVEL = 9

/**
 * The invisible character put at the start of a heading line: one per level, title = 0.
 * It is never spoken or shown, and keeps the heading information in the saved text.
 */
fun headingMarker(level: Int): Char = HEADING_MARK + level.coerceIn(0, MAX_HEADING_LEVEL)

private fun headingLevel(c: Char): Int? =
    (c - HEADING_MARK).takeIf { it in 0..MAX_HEADING_LEVEL }

private fun isBlank(c: Char) = c.isWhitespace() || headingLevel(c) != null

private const val NUMBER_WORD = "one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|" +
    "thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen|twenty|thirty|forty|fifty|" +
    "sixty|seventy|eighty|ninety|hundred"

/** Lines like "Chapter 3: The Storm", "PART II", "Book Twenty-One - Exile". */
private val NUMBERED_CHAPTER = Regex(
    """^(chapter|part|book|act)\s+(\d+|[ivxlcdm]+|($NUMBER_WORD)([\s-]($NUMBER_WORD))?)\s*([:.\-–—]\s*.*)?$""",
    RegexOption.IGNORE_CASE,
)

/** Lines like "Prologue" or "Epilogue: Ten Years Later". */
private val NAMED_CHAPTER = Regex(
    """^(prologue|epilogue|preface|foreword|afterword|introduction|interlude)\s*([:.\-–—]\s*.*)?$""",
    RegexOption.IGNORE_CASE,
)

/**
 * A document split into paragraphs and sentence-sized chunks for text-to-speech.
 * Positions are remembered as character offsets so they survive small edits to the doc.
 */
class DocText(val text: String, maxChunkLength: Int = 3000) {
    val chunks: List<Chunk>
    val paragraphs: List<Paragraph>
    val chapters: List<Chapter>

    init {
        val chunkList = mutableListOf<Chunk>()
        val paragraphList = mutableListOf<Paragraph>()
        val sentences = BreakIterator.getSentenceInstance(Locale.getDefault())

        var lineStart = 0
        while (lineStart <= text.length) {
            val newline = text.indexOf('\n', lineStart).let { if (it < 0) text.length else it }
            val (pStart, pEnd) = trimRange(lineStart, newline)
            val heading = (lineStart until pStart).firstNotNullOfOrNull { headingLevel(text[it]) }
            if (pStart < pEnd && text.substring(pStart, pEnd).any { it.isLetterOrDigit() }) {
                val first = chunkList.size
                val paragraphIndex = paragraphList.size
                sentences.setText(text.substring(pStart, pEnd))
                var s = sentences.first()
                var e = sentences.next()
                while (e != BreakIterator.DONE) {
                    val (cs, ce) = trimRange(pStart + s, pStart + e)
                    if (cs < ce) splitLong(cs, ce, maxChunkLength) { a, b ->
                        chunkList += Chunk(a, b, paragraphIndex)
                    }
                    s = e
                    e = sentences.next()
                }
                if (chunkList.size > first) {
                    paragraphList += Paragraph(pStart, pEnd, first, chunkList.size - 1, heading)
                }
            }
            lineStart = newline + 1
        }
        chunks = chunkList
        paragraphs = paragraphList
        chapters = findChapters()
    }

    /**
     * Chapters are the document's top-level headings (plus its title). Documents without
     * heading styles fall back to lines that look like chapter titles ("Chapter 3", "Prologue").
     */
    private fun findChapters(): List<Chapter> {
        val topLevel = paragraphs.mapNotNull { it.heading }.filter { it > 0 }.minOrNull()
        val styled = paragraphs.indices.filter { i ->
            val h = paragraphs[i].heading
            h != null && (h == 0 || h == topLevel)
        }
        val starts = styled.ifEmpty {
            paragraphs.indices.filter { i ->
                val t = paragraphText(i)
                t.length <= 80 && (NUMBERED_CHAPTER.matches(t) || NAMED_CHAPTER.matches(t))
            }
        }
        return starts.map { Chapter(it, paragraphText(it)) }
    }

    /** Index of the chapter containing the given paragraph, or -1 if it comes before the first. */
    fun chapterAt(paragraph: Int): Int = chapters.indexOfLast { it.paragraph <= paragraph }

    fun chunkText(index: Int): String = chunks[index].let { text.substring(it.start, it.end) }

    fun paragraphText(index: Int): String = paragraphs[index].let { text.substring(it.start, it.end) }

    /** Index of the chunk containing (or following) the given character offset. */
    fun chunkAtOffset(offset: Int): Int {
        if (chunks.isEmpty()) return 0
        val i = chunks.indexOfFirst { it.end > offset }
        return if (i < 0) chunks.lastIndex else i
    }

    private fun trimRange(start: Int, end: Int): Pair<Int, Int> {
        var s = start
        var e = end
        while (s < e && isBlank(text[s])) s++
        while (e > s && isBlank(text[e - 1])) e--
        return s to e
    }

    /** Breaks an overly long sentence at word boundaries so the TTS engine accepts it. */
    private inline fun splitLong(start: Int, end: Int, max: Int, emit: (Int, Int) -> Unit) {
        var s = start
        while (end - s > max) {
            var cut = text.lastIndexOf(' ', s + max)
            if (cut <= s) cut = s + max
            emit(s, cut)
            s = cut
            while (s < end && text[s].isWhitespace()) s++
        }
        if (s < end) emit(s, end)
    }
}
