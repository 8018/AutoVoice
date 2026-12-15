package com.autovoice.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.icu.text.BreakIterator
import android.text.Spanned
import android.text.SpannedString
import android.view.accessibility.AccessibilityManager
import android.widget.TextView
import io.noties.markwon.Markwon

private val atomic = Regex("""(?m)^(?:来源|发布于|第.{1,4}天).*$|[¥￥]?\d+(?:[:.]\d+)*(?:°C|℃|元|%)?""")

internal fun Context.motionAllowed() = android.animation.ValueAnimator.areAnimatorsEnabled() &&
    getSystemService(AccessibilityManager::class.java)?.isTouchExplorationEnabled != true

/** One scheduled frame per attached text view. The domain always retains the full source. */
@Suppress("AppCompatCustomView")
internal class RevealTextView(context: Context) : TextView(context), Runnable {
    private var target: Spanned = SpannedString("")
    private var renderer: Markwon? = null
    private val clock = TypewriterController()
    private var ends = intArrayOf()
    private var visible = 0
    private var pending = false
    private var waiting = false
    private var changedAt = 0L
    private val cursor = Paint().apply { strokeWidth = 2 * resources.displayMetrics.density }
    private var drained: () -> Unit = {}

    fun offer(markwon: Markwon, body: Spanned, animate: Boolean, loading: Boolean, done: () -> Unit) {
        removeCallbacks(this)
        renderer = markwon
        target = body
        drained = done
        waiting = loading && animate
        if (!animate) {
            pending = false
            markwon.setParsedMarkdown(this, body)
            invalidate()
            return
        }
        val plain = body.toString()
        val breaks = BreakIterator.getCharacterInstance()
        breaks.setText(plain)
        val groups = atomic.findAll(plain).associate { it.range.first to it.range.last + 1 }.toMutableMap()
        // Keep headings and bold news titles together.
        body.getSpans(0, body.length, Any::class.java).forEach {
            val start = body.getSpanStart(it)
            val end = body.getSpanEnd(it)
            if (start >= 0 && end > start && (start == 0 || plain[start-1] == '\n') &&
                (end == plain.length || plain[end] == '\n') &&
                (it is io.noties.markwon.core.spans.HeadingSpan || it is io.noties.markwon.core.spans.StrongEmphasisSpan))
                groups[start] = end
        }
        val offsets = ArrayList<Int>()
        var i = 0
        while (i < plain.length) {
            i = groups[i] ?: breaks.following(i)
            offsets.add(i)
        }
        ends = offsets.toIntArray()
        visible = -1
        run()
    }

    override fun run() {
        val now = android.os.SystemClock.uptimeMillis()
        val count = clock.advance(now, ends.size) { n ->
            when (target[ends[n-1]-1]) {
                '，','、',',' -> 60
                '。','？','！','!','?' -> 120
                '\n' -> 180
                else -> 0
            }
        }.coerceAtMost(ends.size)
        val limit = if (count == 0) 0 else ends[count-1]
        pending = limit < target.length
        if (visible != limit) {
            visible = limit
            changedAt = now
            renderer?.setParsedMarkdown(this, if (pending) SpannedString(target.subSequence(0,limit)) else target)
        }
        if (isAttachedToWindow) {
            if (pending) postOnAnimation(this)
            else if (!waiting) post { if (!pending && !waiting && isAttachedToWindow) drained() }
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val lines = layout ?: return
        if ((!pending && !waiting) || text.isEmpty()) return
        if (!pending) {
            postInvalidateDelayed(400)
            if ((android.os.SystemClock.uptimeMillis() - changedAt) / 400 % 2 == 1L) return
        }
        val n = lines.getLineForOffset(text.length)
        val x = lines.getPrimaryHorizontal(text.length) + totalPaddingLeft
        cursor.color = linkTextColors?.defaultColor ?: currentTextColor
        canvas.drawLine(x, (totalPaddingTop + lines.getLineTop(n)).toFloat(),
            x, (totalPaddingTop + lines.getLineBottom(n)).toFloat(), cursor)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (pending) postOnAnimation(this)
        else if (!waiting && renderer != null) post { if (!pending && !waiting) drained() }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(this)
        super.onDetachedFromWindow()
    }
}