package straps.message

import org.commonmark.ext.gfm.tables.TableCell.Alignment
import org.junit.Assert.assertTrue
import org.junit.Test
import straps.message.android.Block
import straps.message.android.Mark
import straps.message.android.Markdown

class MarkdownTest {
    private fun checked(name: String, condition: Boolean) =
        assertTrue(name, if (System.getProperty("counterfactual") == name) !condition else condition)
    private fun prose(source: String) = Markdown.parse(source).single() as Block.Prose
    private fun Block.Prose.marked() = marks.map { it.mark to text.substring(it.start, it.end) }

    @Test fun inline() {
        val text = prose("a **b** *c* ~~d~~ `e*f*`")
        checked("markdownInline", text.text == "a b c d e*f*" &&
            text.marked() == listOf(Mark.Bold to "b", Mark.Italic to "c", Mark.Strike to "d", Mark.Code to "e*f*"))
        checked("markdownTilde", prose("lines 5~10 or 20~30") == Block.Prose("lines 5~10 or 20~30"))
        checked("markdownNested", prose("**a *b***").marked().toSet() == setOf(Mark.Italic to "b", Mark.Bold to "a b"))
        checked("markdownBreak", prose("one\ntwo").text == "one\ntwo")
        checked("markdownHtml", prose("a <b>c</b> <!-- d -->").text == "a <b>c</b> <!-- d -->" &&
            prose("<!-- hidden -->").text == "<!-- hidden -->")
        checked("markdownLiteral", prose("snake_case and 2 * 3 * 4") == Block.Prose("snake_case and 2 * 3 * 4"))
    }

    @Test fun links() {
        val web = "https://example.com/a"
        checked("markdownLink", prose("[docs]($web)").let { it.text == "docs" && it.marked() == listOf(Mark.Web(web) to "docs") })
        checked("markdownLinkEmpty", prose("[]($web)").marked() == listOf(Mark.Web(web) to web))
        checked("markdownLinkBlank", prose("operator[]() f[*x*]() ![]()").text == "operator[]() f[x]() ![]()")
        checked("markdownLinkFile", prose("[code](src/a.kt)") == Block.Prose("code (src/a.kt)"))
        checked("markdownLinkScheme", prose("[x](intent://evil)") == Block.Prose("x (intent://evil)"))
        checked("markdownLinkControl", !Markdown.web("https://example.com/\u202Egpj") && Markdown.web("HTTPS://example.com"))
        checked("markdownImageLink", prose("[![i](https://img.example)]($web)").marked() == listOf(Mark.Web(web) to "i") &&
            prose("[![i](file.png)]($web)").text == "i (file.png)")
        checked("markdownLinkImage", prose("![a [b](http://x.com/1) c]($web)").text == "a b (http://x.com/1) c")
        checked("markdownMail", prose("<mailto:a@b.com> <a@b.com>").text == "mailto:a@b.com a@b.com")
        checked("markdownImage", prose("![plot]($web)").marked() == listOf(Mark.Web(web) to "plot"))
    }

    @Test fun blocks() {
        checked("markdownMerged", prose("# Title\n\nbody\n\n> said\n\n---").let {
            it.text == "Title\n\nbody\n\nsaid\n\n────────" && it.marked() == listOf(Mark.Title(1) to "Title", Mark.Quote to "said")
        })
        val list = prose("intro\n\n3. a\n   more\n   - b\n4. c")
        checked("markdownList", list.text == "intro\n\n3. a\nmore\n• b\n4. c")
        checked("markdownIndent", list.marked() == listOf(Mark.Indent(0, 1) to "3. a", Mark.Indent(1, 1) to "more",
            Mark.Indent(1, 2) to "• b", Mark.Indent(0, 1) to "4. c"))
        checked("markdownDelimiter", prose("1) a\n2) b").text == "1) a\n2) b")
        checked("markdownLoose", prose("- a\n\n- b").text == "• a\n\n• b")
        checked("markdownItemEmpty", prose("- a\n-\n- c").text == "• a\n• \n• c")
        checked("markdownItemCode", Markdown.parse("- a\n\n  ```\n  x\n  ```\n- b").map { (it as? Block.Prose)?.text ?: it } ==
            listOf("• a", Block.Code("x"), "• b"))
        checked("markdownItemCodeFirst", Markdown.parse("- ```\n  x\n  ```").map { (it as? Block.Prose)?.text ?: it } ==
            listOf("• ", Block.Code("x")))
        checked("markdownQuotedCode", Markdown.parse("> ```\n> x\n> ```") == listOf(Block.Code("x", 1)) &&
            (Markdown.parse("> | a |\n> |---|\n> | 1 |").single() as Block.Table).quotes == 1)
        checked("markdownFence", Markdown.parse("```kotlin\nif (a)\n    b()\n\n```") == listOf(Block.Code("if (a)\n    b()\n")))
        checked("markdownUnclosed", Markdown.parse("a\n\n```\nb **c**") == listOf(Block.Prose("a"), Block.Code("b **c**")))
        val table = Markdown.parse("| a | b | c |\n|---|:-:|--:|\n| **1** | 2 | 3 |").single() as Block.Table
        checked("markdownTable", table.rows.map { row -> row.map { it.text } } == listOf(listOf("a", "b", "c"), listOf("1", "2", "3")) &&
            table.rows[1][0].marked() == listOf(Mark.Bold to "1"))
        checked("markdownAlignment", table.alignments == listOf(null, Alignment.CENTER, Alignment.RIGHT))
    }

    @Test fun fallback() {
        checked("markdownBlank", prose(" \n") == Block.Prose(" \n"))
        checked("markdownDefinition", prose("[a]\n\n[a]: https://e.com\n[b]: https://e.com").let {
            it.text == "a\n\n[a]: https://e.com\n\n[b]: https://e.com" && it.marked() == listOf(Mark.Web("https://e.com") to "a")
        })
        val extra = "| a | b |\n|---|---|\n| 1 | 2 | 3 |"
        checked("markdownTableExtra", Markdown.parse(extra) == listOf(Block.Code(extra)))
        checked("markdownTablePipe", Markdown.parse("| a | b |\n|---|---|\n| 1 \\| 2 | 3 |").single() is Block.Table)
        fun grid(rows: Int) = "|a".repeat(200) + "|\n" + "|-".repeat(200) + "|\n" + "1|\n".repeat(rows)
        checked("markdownTableLarge", Markdown.parse(grid(10)).single() is Block.Code)
        checked("markdownTableHuge", prose("**x**\n\n" + grid(2000)).marked().first() == Mark.Bold to "x")
        checked("markdownTableTotal", Markdown.parse(grid(1) + "\n" + grid(1)).map { it is Block.Table } == listOf(true, false))
        val styled = "**a** b ".repeat(Markdown.MAX_MARKS + 1)
        checked("markdownManyMarks", Markdown.parse(styled) == listOf(Block.Prose(styled)))
        val quoted = (">".repeat(50) + "```\n\n").repeat(199)
        checked("markdownManyQuotes", Markdown.parse(quoted) == listOf(Block.Prose(quoted)))
        checked("markdownManyBrackets", listOf("[", "![").map { it.repeat(400) + "[a](b)".repeat(101) }
            .all { Markdown.parse(it) == listOf(Block.Prose(it)) })
        val long = "**a** " + "b".repeat(Markdown.MAX_LENGTH - 6)
        checked("markdownLength", prose(long).text.length == Markdown.MAX_LENGTH - 4 && prose(long + "b") == Block.Prose(long + "b"))
        checked("markdownDepth", prose("- ".repeat(30) + "x").marks.map { it.mark } == listOf(Mark.Indent(5, 6)) &&
            prose(">".repeat(50) + "x").marks.size == Markdown.MAX_DEPTH)
        checked("markdownLongItem", prose("- a\n" + "b\n".repeat(8_000)).marks.size == 2)
        val many = "a\n\n```\nb\n```\n\n".repeat(Markdown.MAX_BLOCKS)
        checked("markdownManyBlocks", Markdown.parse(many) == listOf(Block.Prose(many)))
        val deep = ">".repeat(Markdown.MAX_LENGTH)
        checked("markdownDeep", prose(deep).text.isNotBlank())
    }
}
