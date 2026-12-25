package straps.message.android

import org.commonmark.Extension
import org.commonmark.ext.gfm.strikethrough.Strikethrough
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.ext.gfm.tables.TableRow
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.node.BlockQuote
import org.commonmark.node.BulletList
import org.commonmark.node.Emphasis
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.HardLineBreak
import org.commonmark.node.Heading
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.Image
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.Link
import org.commonmark.node.LinkReferenceDefinition
import org.commonmark.node.ListBlock
import org.commonmark.node.Node
import org.commonmark.node.OrderedList
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.StrongEmphasis
import org.commonmark.node.Text
import org.commonmark.node.ThematicBreak
import org.commonmark.parser.IncludeSourceSpans
import org.commonmark.parser.Parser

internal sealed interface Mark {
    data object Bold : Mark
    data object Italic : Mark
    data object Strike : Mark
    data object Code : Mark
    data object Quote : Mark
    data class Title(val level: Int) : Mark
    data class Indent(val first: Int, val rest: Int) : Mark
    data class Web(val destination: String) : Mark
}

internal data class MarkRange(val mark: Mark, val start: Int, val end: Int)

internal sealed interface Block {
    data class Prose(val text: String, val marks: List<MarkRange> = emptyList()) : Block
    data class Code(val text: String, val quotes: Int = 0) : Block
    data class Table(val rows: List<List<Prose>>, val alignments: List<TableCell.Alignment?>, val quotes: Int = 0) : Block
}

internal object Markdown {
    const val MAX_BLOCKS = 200
    const val MAX_CELLS = 500
    const val MAX_MARKS = 1000
    const val MAX_DEPTH = 6
    const val MAX_BRACKETS = 500
    const val MAX_LENGTH = 16_384
    private val strikethrough = StrikethroughExtension.builder().requireTwoTildes(true).build()
    private val withoutTables = parser(strikethrough)
    private val withTables = parser(strikethrough, TablesExtension.builder().maxCells(10_000).build())

    private fun parser(vararg extensions: Extension) =
        Parser.builder().extensions(extensions.toList()).includeSourceSpans(IncludeSourceSpans.BLOCKS).build()

    private fun read(parser: Parser, source: String) = try {
        BlockReader(source).read(parser.parse(source))
    } catch (_: RuntimeException) { null }

    private fun marks(block: Block) = when (block) {
        is Block.Prose -> block.marks.size
        is Block.Code -> block.quotes
        is Block.Table -> block.quotes + block.rows.sumOf { row -> row.sumOf { it.marks.size } }
    }

    fun parse(source: String): List<Block> = source.takeIf { it.length <= MAX_LENGTH && it.count { char -> char == '[' } <= MAX_BRACKETS }
        ?.let { read(withTables, it) ?: read(withoutTables, it) }
        ?.takeIf { it.size in 1..MAX_BLOCKS && it.sumOf(::marks) <= MAX_MARKS } ?: listOf(Block.Prose(source))

    fun web(destination: String) = destination.all { it in '!'..'~' } &&
        (destination.startsWith("https://", true) || destination.startsWith("http://", true))
}

private fun Node.children() = generateSequence(firstChild) { it.next }

private class ProseBuilder {
    private val text = StringBuilder()
    private val marks = mutableListOf<MarkRange>()
    private var linked = false
    val length get() = text.length

    fun append(value: String) { text.append(value) }
    fun mark(mark: Mark, start: Int, end: Int = length) { if (end > start) marks.add(MarkRange(mark, start, end)) }
    fun lines(start: Int) = text.substring(start).split('\n')
    fun build() = Block.Prose(text.toString(), marks.toList())

    fun inlines(parent: Node) = parent.children().forEach(::inline)

    private fun marked(mark: Mark, node: Node) {
        val start = length
        inlines(node)
        mark(mark, start)
    }

    private fun inline(node: Node) {
        when (node) {
            is Text -> append(node.literal)
            is org.commonmark.node.Code -> { val start = length; append(node.literal); mark(Mark.Code, start) }
            is HtmlInline -> append(node.literal)
            is SoftLineBreak, is HardLineBreak -> append("\n")
            is StrongEmphasis -> marked(Mark.Bold, node)
            is Emphasis -> marked(Mark.Italic, node)
            is Strikethrough -> marked(Mark.Strike, node)
            is Link -> destination(node, node.destination)
            is Image -> destination(node, node.destination)
            else -> inlines(node)
        }
    }

    private fun destination(node: Node, target: String) {
        if (target.isEmpty()) {
            append(if (node is Image) "![" else "[")
            inlines(node)
            append("]()")
            return
        }
        val start = length
        val nested = linked
        linked = nested || Markdown.web(target)
        inlines(node)
        linked = nested
        val shown = text.substring(start)
        if (shown.isBlank()) append(target)
        if (Markdown.web(target) && nested && node is Image) return
        if (Markdown.web(target) && !nested) mark(Mark.Web(target), start)
        else if (shown.isNotBlank() && target != shown && target != "mailto:$shown") append(" ($target)")
    }
}

private class BlockReader(private val source: String) {
    private data class Place(val separator: String, val depth: Int = 0, val quotes: Int = 0)
    private val blocks = mutableListOf<Block>()
    private var prose = ProseBuilder()
    private var marker = ""
    private var cells = 0

    fun read(document: Node): List<Block> {
        children(document, Place("\n\n"), "\n\n")
        flush()
        return blocks
    }

    private fun flush() {
        val built = prose.build()
        if (built.text.isNotBlank()) blocks.add(built)
        prose = ProseBuilder()
    }

    private fun children(parent: Node, place: Place, between: String) = parent.children().forEachIndexed { i, child ->
        block(child, if (i == 0) place else place.copy(separator = between))
    }

    private fun block(node: Node, place: Place) {
        when (node) {
            is Paragraph -> leaf(place) { inlines(node) }
            is Heading -> leaf(place) { val start = length; inlines(node); mark(Mark.Title(node.level), start) }
            is HtmlBlock -> leaf(place) { append(node.literal) }
            is ThematicBreak -> leaf(place) { append("────────") }
            is BlockQuote -> children(node, place.copy(quotes = (place.quotes + 1).coerceAtMost(Markdown.MAX_DEPTH)), "\n\n")
            is ListBlock -> list(node, place)
            is FencedCodeBlock -> separate(place, Block.Code(node.literal.removeSuffix("\n"), place.quotes))
            is IndentedCodeBlock -> separate(place, Block.Code(node.literal.removeSuffix("\n"), place.quotes))
            is TableBlock -> separate(place, table(node, place.quotes))
            is LinkReferenceDefinition -> leaf(place) { append(source(node)) }
            else -> children(node, place, "\n\n")
        }
    }

    private fun list(list: ListBlock, place: Place) {
        val between = if (list.isTight) "\n" else "\n\n"
        val first = (list as? OrderedList)?.markerStartNumber ?: 1
        val delimiter = (list as? OrderedList)?.markerDelimiter ?: "."
        list.children().forEachIndexed { i, item ->
            marker += if (list is BulletList) "• " else "${first.toLong() + i}$delimiter "
            val depth = (place.depth + 1).coerceAtMost(Markdown.MAX_DEPTH)
            val inside = place.copy(separator = if (i == 0) place.separator else between, depth = depth)
            children(item, inside, between)
            if (marker.isNotEmpty()) leaf(inside) {}
        }
    }

    private fun leaf(place: Place, content: ProseBuilder.() -> Unit) {
        if (prose.length > 0) prose.append(place.separator)
        val start = prose.length
        val hanging = marker.isNotEmpty()
        prose.append(marker)
        marker = ""
        prose.content()
        repeat(place.quotes) { prose.mark(Mark.Quote, start) }
        if (place.depth == 0) return
        val rest = if (hanging) start + prose.lines(start).first().length else start
        if (hanging) prose.mark(Mark.Indent(place.depth - 1, place.depth), start, rest)
        prose.mark(Mark.Indent(place.depth, place.depth), if (hanging) rest + 1 else rest)
    }

    private fun separate(place: Place, block: Block) {
        if (marker.isNotEmpty()) leaf(place) {}
        flush()
        blocks.add(block)
    }

    private fun source(node: Node) = node.sourceSpans.joinToString("\n") { source.substring(it.inputIndex, it.inputIndex + it.length) }

    private fun table(table: TableBlock, quotes: Int): Block {
        val rows = table.children().flatMap { it.children() }.filterIsInstance<TableRow>()
            .map { row -> row.children().filterIsInstance<TableCell>().toList() }.toList()
        val written = source(table)
        cells += rows.sumOf { it.size }
        if (cells > Markdown.MAX_CELLS || written.lines().any { columns(it) > rows.first().size })
            return Block.Code(written, quotes)
        return Block.Table(
            rows.map { row -> row.map { cell -> ProseBuilder().apply { inlines(cell) }.build() } },
            rows.first().map { it.alignment }, quotes
        )
    }

    private fun columns(line: String) = line.trim().removePrefix("|").replace(Regex("(?<!\\\\)\\|$"), "").split(Regex("(?<!\\\\)\\|")).size
}
