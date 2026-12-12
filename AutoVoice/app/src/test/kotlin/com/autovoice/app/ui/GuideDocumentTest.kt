package com.autovoice.app.ui

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class GuideDocumentTest {
    @Test fun `title intro and mixed day headings remain in reading order`() {
        val parsed = parseGuide("""
            # 杭州两日游
            从西湖到运河
            ## 第一天：西湖
            ### 上午
            参观[孤山](https://example.org)
            ---
            **Day 2 ｜运河**
            去老街
        """.trimIndent())
        assertEquals("杭州两日游", parsed.title)
        assertEquals(listOf("", "第一天", "第二天"), parsed.chapters.map { it.day })
        assertEquals(listOf("", "西湖", "运河"), parsed.chapters.map { it.heading })
        assertEquals("从西湖到运河", parsed.chapters.first().markdown)
        assertTrue(parsed.chapters[1].markdown.contains("[孤山](https://example.org)"))
        assertEquals("去老街", parsed.chapters.last().markdown)
    }

    @Test fun `a growing chapter does not change earlier chapters`() {
        val head = "第 1 日：市区\n早餐\n## D2"
        val before = parseGuide(head)
        val after = parseGuide(head + " · 古镇\n午饭")
        assertEquals(before.chapters.first(), after.chapters.first())
        assertEquals("第一天", before.chapters.first().day)
        assertEquals("第二天", after.chapters.last().day)
        assertEquals("古镇", after.chapters.last().heading)
    }

    @Test fun `table rows keep labels and fallback text is not lost`() {
        val doc = parseGuide("| 时间 | 地点 |\n| :--- | ---: |\n| 上午 | 断桥 |\n| 下午 | 苏堤 |\n\n备注")
        val body = doc.chapters.single().markdown
        assertTrue(body.contains("**时间**　上午"))
        assertTrue(body.contains("**地点**　苏堤"))
        assertTrue(body.endsWith("备注"))
        assertFalse(body.contains('|'))
        assertEquals("今天去公园", parseGuide("今天去公园").chapters.single().markdown)
        assertTrue(parseGuide("").chapters.isEmpty())
    }
}
