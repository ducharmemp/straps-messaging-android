package straps.message.android

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.View

internal class MeterView(context: Context, private val track: Int, private val fill: Int) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val density = resources.displayMetrics.density
    private var percent = 0

    fun show(value: Int, description: String) {
        contentDescription = description
        if (percent == value) return
        percent = value
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) = setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), (8 * density).toInt())

    override fun onDraw(canvas: Canvas) {
        val radius = height / 2f
        paint.color = track
        canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), radius, radius, paint)
        if (percent == 0) return
        paint.color = fill
        canvas.drawRoundRect(0f, 0f, maxOf(width * percent / 100f, height.toFloat()), height.toFloat(), radius, radius, paint)
    }
}

internal class CoresView(context: Context, private val track: Int, private val fill: Int) : View(context) {
    private val paint = Paint()
    private val density = resources.displayMetrics.density
    private val bar = 28 * density
    private val space = 4 * density
    private var cores = emptyList<Int>()
    private val columns get() = minOf(cores.size, COLUMNS)
    private val rows get() = (cores.size + COLUMNS - 1) / COLUMNS

    fun show(values: List<Int>, description: String) {
        contentDescription = description
        if (cores == values) return
        val resized = cores.size != values.size
        cores = values
        if (resized) requestLayout()
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) =
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), (rows * bar + (rows - 1).coerceAtLeast(0) * space).toInt())

    override fun onDraw(canvas: Canvas) {
        if (cores.isEmpty()) return
        val step = width.toFloat() / columns
        val gap = minOf(2 * density, step / 4)
        cores.forEachIndexed { index, value ->
            val left = index % COLUMNS * step
            val top = index / COLUMNS * (bar + space)
            paint.color = track
            canvas.drawRect(left, top, left + step - gap, top + bar, paint)
            paint.color = fill
            canvas.drawRect(left, top + bar * (100 - value) / 100, left + step - gap, top + bar, paint)
        }
    }

    companion object { const val COLUMNS = 32 }
}

internal class GraphView(context: Context, private val track: Int, private val colors: List<Int>) : View(context) {
    private val density = resources.displayMetrics.density
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2 * density; strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND }
    private val grid = Paint().apply { color = track; strokeWidth = density }
    private val path = Path()
    private var series = emptyList<List<Long>>()
    private var limit = 1L

    fun show(values: List<List<Long>>, highest: Long, description: String) {
        contentDescription = description
        if (series == values && limit == highest) return
        series = values
        limit = highest
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) = setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), (56 * density).toInt())

    override fun onDraw(canvas: Canvas) {
        val edge = 2 * density
        val bottom = height - edge
        canvas.drawLine(0f, edge, width.toFloat(), edge, grid)
        canvas.drawLine(0f, bottom, width.toFloat(), bottom, grid)
        val step = (width - 2 * edge) / (LiveMachine.SAMPLES - 1)
        series.forEachIndexed { index, values ->
            line.color = colors[index]
            path.reset()
            values.forEachIndexed { position, value ->
                val x = width - edge - (values.lastIndex - position) * step
                val y = bottom - (bottom - edge) * (value.toFloat() / limit).coerceIn(0f, 1f)
                if (position == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            if (values.size == 1) path.rLineTo(0.1f, 0f)
            canvas.drawPath(path, line)
        }
    }
}
