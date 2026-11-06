package com.example.narratethis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DocTextTest {
    private val sample = "﻿Chapter One\r\n\r\nIt was a dark night. The wind howled!  Was anyone there?\r\n\r\n* * *\r\nThe end."

    @Test
    fun splitsIntoParagraphsAndSentences() {
        val doc = DocText(sample.removePrefix("﻿"))
        assertEquals(3, doc.paragraphs.size) // "* * *" has no words and is skipped
        assertEquals(
            listOf("Chapter One", "It was a dark night.", "The wind howled!", "Was anyone there?", "The end."),
            doc.chunks.indices.map(doc::chunkText),
        )
        assertEquals(listOf(0, 1, 1, 1, 2), doc.chunks.map { it.paragraph })
        assertEquals(1, doc.paragraphs[1].firstChunk)
        assertEquals(3, doc.paragraphs[1].lastChunk)
    }

    @Test
    fun findsChunkFromSavedOffset() {
        val doc = DocText(sample)
        assertEquals(0, doc.chunkAtOffset(0))
        assertEquals(2, doc.chunkAtOffset(doc.chunks[2].start))
        assertEquals(2, doc.chunkAtOffset(doc.chunks[2].start + 3))
        assertEquals(doc.chunks.lastIndex, doc.chunkAtOffset(100_000))
    }

    @Test
    fun splitsVeryLongSentencesAtWords() {
        val doc = DocText("word ".repeat(1000).trim() + ".", maxChunkLength = 600)
        assertTrue(doc.chunks.size > 1)
        doc.chunks.indices.forEach { i ->
            val t = doc.chunkText(i)
            assertTrue(t.length <= 600)
            assertTrue(t.startsWith("word"))
        }
    }

    @Test
    fun usesTopLevelHeadingsAsChapters() {
        val text = listOf(
            "${headingMarker(0)}My Novel",
            "A foreword paragraph.",
            "${headingMarker(1)}The Storm",
            "${headingMarker(2)}Morning",
            "Rain fell.",
            "${headingMarker(1)}The Calm",
            "All was quiet.",
        ).joinToString("\n")
        val doc = DocText(text)
        assertEquals(listOf("My Novel", "The Storm", "The Calm"), doc.chapters.map { it.title })
        assertEquals(listOf(0, 2, 5), doc.chapters.map { it.paragraph })
        // Markers are never spoken.
        assertEquals("The Storm", doc.chunkText(doc.paragraphs[2].firstChunk))
        assertEquals(2, doc.paragraphs[3].heading)
        assertEquals(1, doc.chapterAt(4)) // "Rain fell." is in "The Storm"
    }

    @Test
    fun findsChapterTitlesInPlainText() {
        val text = "Title page\nChapter 1: Arrival\nShe came.\nPart of me knew.\n" +
            "CHAPTER XII\nBook review\nChapter Twenty-One\nPrologue\nThe end."
        val doc = DocText(text)
        assertEquals(
            listOf("Chapter 1: Arrival", "CHAPTER XII", "Chapter Twenty-One", "Prologue"),
            doc.chapters.map { it.title },
        )
        assertEquals(-1, doc.chapterAt(0)) // the title page comes before the first chapter
    }

    @Test
    fun readsWordHeadingStyles() {
        assertEquals(0, styleHeadingLevel("Title"))
        assertEquals(1, styleHeadingLevel("Heading1"))
        assertEquals(2, styleHeadingLevel("heading 2"))
        assertEquals(null, styleHeadingLevel("Normal"))
    }

    @Test
    fun emptyDocumentHasNoChunks() {
        val doc = DocText("  \n\n ")
        assertEquals(0, doc.chunks.size)
        assertEquals(0, doc.chunkAtOffset(5))
    }
}
