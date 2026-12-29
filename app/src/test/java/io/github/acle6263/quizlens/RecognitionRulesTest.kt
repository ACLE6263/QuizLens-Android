package io.github.acle6263.quizlens

import org.junit.Assert.*
import org.junit.Test

class RecognitionRulesTest {
    private fun row(id: String, a: String = "A") = QAResult(id, "选择", "两道题完全一样的题干开头", a, "")

    @Test fun lowerScreenChange() {
        val a = IntArray(3456)
        assertTrue(pageChanged(a, a.copyOf().apply { fill(180, 2600, 2630) }))
    }
    @Test fun smallAnimationIgnored() {
        val a = IntArray(3456)
        assertFalse(pageChanged(a, a.copyOf().apply { fill(255, 0, 10) }))
    }
    @Test fun overlaysIgnored() {
        val a = IntArray(3456)
        assertFalse(pageChanged(a, a.copyOf().apply { fill(-1, 20, 1200) }))
    }
    @Test fun sliceCoverage() {
        val spans = sliceRanges(1080, 9000)
        assertEquals(0, spans.first().first)
        assertEquals(8999, spans.last().last)
        assertTrue(spans.zipWithNext().all { (a,b) -> a.last > b.first })
    }
    @Test(expected = IllegalArgumentException::class) fun noSilentTruncation() {
        sliceRanges(1080, 90000)
    }
    @Test fun preserveOrderAndDeduplicate() {
        val rows = mergeSlices(listOf(listOf(row("6"),row("7")), listOf(row("7"),row("8"))))
        assertEquals(listOf("6","7","8"), rows.map { it.no })
    }
    @Test fun conflictingAnswers() {
        assertEquals("", mergeSlices(listOf(listOf(row("7")),listOf(row("7","B")))).single().answer)
    }
    @Test fun failedNotCounted() {
        assertEquals("已答 1 题 · 1 项待核对 · 预期 2 题，请核对", resultSummary(listOf(row("6"),row("7","")),2))
    }
    @Test fun normalizeChoice() {
        assertEquals("AC", checkedAnswer("choice","a、c"))
        assertEquals("", checkedAnswer("choice","2:A;3:C"))
        assertEquals("", checkedAnswer("choice","null"))
    }
    @Test fun normalizeJudge() {
        assertEquals("正确", checkedAnswer("judge","✓"))
        assertEquals("错误", checkedAnswer("判断题","错"))
        assertEquals("", checkedAnswer("judge","可能"))
    }
    @Test fun preserveBlank() {
        assertEquals("3.14", checkedAnswer("blank","3.14"))
    }
    @Test fun bubbleUsesShortAnswersOnly() {
        assertTrue(fitsBubble("ACD"))
        assertTrue(fitsBubble("正确"))
        assertFalse(fitsBubble(""))
        assertFalse(fitsBubble("ABCD"))
        assertFalse(fitsBubble("A\nB"))
    }
    @Test fun panelAvoidsTheSelectedRegion() {
        assertEquals(700, preferredPanelY(40, 700, 180, 100, 60, 600))
        assertEquals(40, preferredPanelY(40, 700, 180, 600, 500, 800))
        assertEquals(100, preferredPanelY(40, 700, 180, 100, 400, 800))
    }
}
