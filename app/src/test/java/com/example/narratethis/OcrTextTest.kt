package com.example.narratethis

import org.junit.Assert.assertEquals
import org.junit.Test

class OcrTextTest {
    @Test
    fun joinsLinesOfABlockIntoOneParagraph() {
        val text = joinOcrBlocks(
            listOf(
                listOf("Chapter 1"),
                listOf("It was a dark and", "stormy night. The narra-", "tion began."),
                listOf("A well-", "Known fact."),
            )
        )
        assertEquals(
            "Chapter 1\nIt was a dark and stormy night. The narration began.\nA well- Known fact.",
            text,
        )
    }

    @Test
    fun dropsPageNumbers() {
        val text = joinOcrBlocks(
            listOf(listOf("Some text."), listOf("12"), listOf("- 13 -"), listOf("Page 4 of 20"))
        )
        assertEquals("Some text.", text)
    }

    @Test
    fun keepsYearsAndShortHeadings() {
        assertEquals("1984\nPart One", joinOcrBlocks(listOf(listOf("1984"), listOf("Part One"))))
    }
}
