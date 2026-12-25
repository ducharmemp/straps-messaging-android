package straps.message.android

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Layout
import android.text.Selection
import android.text.Spannable
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.method.ArrowKeyMovementMethod
import android.text.style.BackgroundColorSpan
import android.text.style.ClickableSpan
import android.text.style.LeadingMarginSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TableLayout
import android.widget.TableRow
import android.widget.TextView
import kotlin.math.hypot
import org.commonmark.ext.gfm.tables.TableCell.Alignment

private object SelectableLinks : ArrowKeyMovementMethod() {
    private var pressed: ClickableSpan? = null
    private var startX = 0f
    private var startY = 0f

    override fun onTouchEvent(widget: TextView, text: Spannable, event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_DOWN) {
            pressed = link(widget, text, event)
            startX = event.x
            startY = event.y
        }
        if (event.action != MotionEvent.ACTION_UP) return super.onTouchEvent(widget, text, event)
        val link = pressed
        pressed = null
        val still = hypot(event.x - startX, event.y - startY) <= ViewConfiguration.get(widget.context).scaledTouchSlop
        val unselected = Selection.getSelectionStart(text) == Selection.getSelectionEnd(text)
        if (link == null || !still || !unselected || link(widget, text, event) !== link) return super.onTouchEvent(widget, text, event)
        link.onClick(widget)
        return true
    }

    private fun link(widget: TextView, text: Spannable, event: MotionEvent): ClickableSpan? {
        val x = event.x - widget.totalPaddingLeft + widget.scrollX
        val y = event.y - widget.totalPaddingTop + widget.scrollY
        val layout = widget.layout
        if (y < 0 || y >= layout.height) return null
        val line = layout.getLineForVertical(y.toInt())
        if (x < layout.getLineLeft(line) || x > layout.getLineRight(line)) return null
        val boundary = layout.getOffsetForHorizontal(line, x)
        val before = (x < layout.getPrimaryHorizontal(boundary)) != layout.isRtlCharAt(boundary.coerceAtMost(text.length - 1))
        val character = if (before) (boundary - 1).coerceAtLeast(0) else boundary
        return text.getSpans(character, character + 1, ClickableSpan::class.java).firstOrNull()
    }
}

private class QuoteStripe(private val color: Int, private val stripe: Int, private val gap: Int) : LeadingMarginSpan {
    override fun getLeadingMargin(first: Boolean) = stripe + gap
    override fun drawLeadingMargin(
        canvas: Canvas, paint: Paint, x: Int, direction: Int, top: Int, baseline: Int, bottom: Int,
        text: CharSequence, start: Int, end: Int, first: Boolean, layout: Layout
    ) {
        val style = paint.style
        val original = paint.color
        paint.style = Paint.Style.FILL
        paint.color = color
        val edge = x + direction * stripe
        canvas.drawRect(minOf(x, edge).toFloat(), top.toFloat(), maxOf(x, edge).toFloat(), bottom.toFloat(), paint)
        paint.style = style
        paint.color = original
    }
}

internal class MarkdownBlocks(
    private val context: Context, private val ink: Int, private val accent: Int, private val fill: Int, private val open: (String) -> Unit
) {
    private fun dp(n: Int) = (n * context.resources.displayMetrics.density + 0.5f).toInt()
    private fun box() = GradientDrawable().apply { setColor(fill); cornerRadius = dp(8).toFloat() }

    fun view(block: Block, speaker: String?): View {
        val view = when (block) {
            is Block.Prose -> prose(block)
            is Block.Code -> quoted(scrolling(code(block.text)).apply { background = box() }, block.quotes)
            is Block.Table -> quoted(scrolling(table(block)), block.quotes)
        }
        if (speaker != null) firstText(view)?.apply { contentDescription = speaker + text }
        return view
    }

    private fun firstText(view: View): TextView? = when (view) {
        is TextView -> view
        is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { firstText(view.getChildAt(it)) }
        else -> null
    }

    private fun quoted(content: View, quotes: Int): View = if (quotes == 0) content else LinearLayout(context).apply {
        repeat(quotes) {
            addView(View(context).apply { setBackgroundColor(accent) }, LinearLayout.LayoutParams(dp(3), -1).apply { marginEnd = dp(9) })
        }
        addView(content)
    }

    private fun code(value: String) = text(value, 14).apply {
        typeface = Typeface.MONOSPACE
        setPadding(dp(10), dp(8), dp(10), dp(8))
    }

    private fun text(value: CharSequence, size: Int) = TextView(context).apply {
        text = value; textSize = size.toFloat(); setTextColor(ink); setLineSpacing(0f, 1.08f); setTextIsSelectable(true)
    }

    private fun prose(prose: Block.Prose, size: Int = 16) = text(styled(prose), size).apply {
        if (prose.marks.any { it.mark is Mark.Web }) movementMethod = SelectableLinks
    }

    private fun scrolling(content: View) = HorizontalScrollView(context).apply { addView(content) }

    private fun table(table: Block.Table) = TableLayout(context).apply {
        table.rows.forEachIndexed { y, cells ->
            addView(TableRow(context).apply {
                if (y == 0) background = box()
                cells.forEachIndexed { x, cell ->
                    addView(prose(cell, 14).apply {
                        maxWidth = dp(240); setPadding(dp(8), dp(6), dp(8), dp(6))
                        if (y == 0) setTypeface(Typeface.DEFAULT, Typeface.BOLD)
                        gravity = when (table.alignments.getOrNull(x)) {
                            Alignment.CENTER -> Gravity.CENTER_HORIZONTAL
                            Alignment.RIGHT -> Gravity.END
                            else -> Gravity.START
                        }
                    })
                }
            })
        }
    }

    private fun styled(prose: Block.Prose) = SpannableString(prose.text).apply {
        for ((mark, start, end) in prose.marks) {
            for (span in spans(mark)) setSpan(span, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    private fun spans(mark: Mark): List<Any> = when (mark) {
        Mark.Bold -> listOf(StyleSpan(Typeface.BOLD))
        Mark.Italic -> listOf(StyleSpan(Typeface.ITALIC))
        Mark.Strike -> listOf(StrikethroughSpan())
        Mark.Code -> listOf(TypefaceSpan("monospace"), BackgroundColorSpan(fill))
        Mark.Quote -> listOf(QuoteStripe(accent, dp(3), dp(9)))
        is Mark.Title -> {
            val scale = when (mark.level) { 1 -> 1.35f; 2 -> 1.2f; 3 -> 1.1f; else -> 1f }
            listOf(StyleSpan(Typeface.BOLD), RelativeSizeSpan(scale))
        }
        is Mark.Indent -> listOf(LeadingMarginSpan.Standard(dp(18) * mark.first, dp(18) * mark.rest))
        is Mark.Web -> listOf(object : ClickableSpan() {
            override fun onClick(widget: View) = open(mark.destination)
            override fun updateDrawState(paint: TextPaint) { paint.color = accent; paint.isUnderlineText = true }
        })
    }
}
