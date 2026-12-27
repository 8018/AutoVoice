package com.autovoice.app.ui

import android.text.method.LinkMovementMethod
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.LineHeightSpan
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.autovoice.business.TravelGuideSnapshot
import io.noties.markwon.Markwon
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val ink = Color(0xFF142F32)
private val pine = Color(0xFF006961)
private val paper = Color(0xFFF1F5F3)

@Composable
internal fun GuideReader(guide: TravelGuideSnapshot, onDismiss: () -> Unit) = key(guide.turnId) {
    val longTextReveal = LocalDisplayOptions.current.longTextReveal
    // Sample a continuous stream without restarting the delay on every token.
    val latest by rememberUpdatedState(guide)
    var sampled by remember { mutableStateOf(guide.markdown) }
    LaunchedEffect(guide.generating, longTextReveal) {
        while (latest.generating) {
            delay(if (longTextReveal) 48 else 160)
            sampled = latest.markdown
        }
    }
    var skip by remember { mutableStateOf(false) }
    val animate = !skip && longTextReveal && LocalContext.current.motionAllowed() && guide.error == null
    val source = if (guide.generating && !skip) sampled else guide.markdown
    val text = remember(source, guide.generating, longTextReveal) {
        if (guide.generating && longTextReveal) safeTail(source) else source
    }
    var frontier by remember { mutableIntStateOf(0) }
    val document = remember(text) { parseGuide(text) }
    LaunchedEffect(document, animate, frontier) {
        if (animate && frontier < document.chapters.lastIndex &&
            document.chapters[frontier].markdown.isBlank()) frontier++
    }
    val context = LocalContext.current
    val renderer = remember(context) { Markwon.create(context) }
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val tabs = rememberLazyListState()
    val selected by remember {
        derivedStateOf {
            if (list.canScrollBackward && !list.canScrollForward) list.layoutInfo.totalItemsCount - 1
            else list.firstVisibleItemIndex
        }
    }
    Box(
        Modifier.fillMaxSize().background(Color(0x80081318)).systemBarsPadding().padding(horizontal = 8.dp, vertical = 10.dp),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Surface(
            modifier = Modifier.widthIn(max = 700.dp).fillMaxWidth().fillMaxHeight(0.94f),
            shape = RoundedCornerShape(24.dp), color = paper, contentColor = ink,
        ) {
            Column {
                Row(Modifier.fillMaxWidth().background(ink).padding(start = 18.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(if (guide.generating) "正在编排行程…" else "行程攻略", Modifier.weight(1f),
                        color = Color(0xFF9BE7D6), fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                    if (list.canScrollForward) TextButton(onClick = {
                        skip = true
                        scope.launch { list.animateScrollToItem(document.chapters.lastIndex.coerceAtLeast(0)) }
                    }) { Text("回到最新", color = Color.White) }
                    if (animate && text.isNotBlank()) TextButton(onClick = { skip = true }) {
                        Text("立即显示", color = Color.White)
                    }
                    TextButton(onClick = onDismiss) { Text("关闭", color = Color.White) }
                }
                if (guide.generating) LinearProgressIndicator(Modifier.fillMaxWidth(), color = pine)
                val hasDays = document.chapters.any { it.day.isNotBlank() }
                if (hasDays && document.chapters.size > 1) {
                    val current = selected.coerceIn(0, document.chapters.lastIndex)
                    LaunchedEffect(current) {
                        if (tabs.layoutInfo.visibleItemsInfo.none { it.index == current && it.offset >= 0 &&
                            it.offset + it.size <= tabs.layoutInfo.viewportEndOffset }) {
                            tabs.animateScrollToItem(current)
                        }
                    }
                    LazyRow(Modifier.fillMaxWidth(), state = tabs, contentPadding = PaddingValues(horizontal = 14.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        itemsIndexed(document.chapters) { index, chapter ->
                            val active = index == current
                            FilterChip(selected = active, onClick = {
                                skip = true
                                scope.launch { list.animateScrollToItem(index) }
                            }, label = { Text(chapter.day.ifEmpty { "概览" }) },
                                shape = RoundedCornerShape(18.dp),
                                border = null,
                                colors = FilterChipDefaults.filterChipColors(
                                    containerColor = Color(0xFFDFEAE7), labelColor = ink,
                                    selectedContainerColor = pine, selectedLabelColor = Color.White,
                                ))
                        }
                    }
                }
                LazyColumn(Modifier.fillMaxSize(), state = list,
                    contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = if (hasDays) 6.dp else 12.dp, bottom = 26.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    itemsIndexed(if (animate) document.chapters.take(frontier + 1) else document.chapters) { index, chapter ->
                        Column {
                            if (index == 0 && document.title.isNotBlank()) GuideTitle(document.title)
                            Surface(shape = RoundedCornerShape(18.dp), color = Color.White, contentColor = ink) {
                                Column(Modifier.fillMaxWidth().padding(16.dp)) {
                                    if (chapter.day.isNotBlank()) {
                                        Text(chapter.day, color = pine, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                                        if (chapter.heading.isNotBlank()) {
                                            Text(chapter.heading, fontSize = 20.sp, lineHeight = 28.sp,
                                                fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 4.dp))
                                        }
                                        Spacer(Modifier.height(10.dp))
                                        HorizontalDivider(color = Color(0xFFE0ECE8))
                                        Spacer(Modifier.height(10.dp))
                                    }
                                    if (chapter.markdown.isNotBlank()) MarkdownBody(
                                        renderer, chapter.markdown, ink, pine, 16f, true,
                                        animate && index == frontier, guide.generating && index == document.chapters.lastIndex
                                    ) {
                                        if (frontier == index) {
                                            if (index < document.chapters.lastIndex) frontier++
                                            else if (!latest.generating) skip = true
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (document.chapters.isEmpty()) item {
                        if (document.title.isNotBlank()) GuideTitle(document.title)
                        if (guide.error == null) Text(
                            if (guide.generating) "正在整理景点、路线和交通建议…" else "未收到攻略正文，请重新试试。",
                            modifier = Modifier.padding(12.dp), color = pine)
                    }
                    guide.error?.let { message ->
                        item { Text(message, Modifier.padding(12.dp), color = Color(0xFFA63322)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun GuideTitle(title: String) {
    Text(title, Modifier.padding(start = 4.dp, end = 4.dp, bottom = 14.dp), fontSize = 25.sp, lineHeight = 33.sp,
        fontWeight = FontWeight.Bold, color = ink)
}

@Composable
internal fun ReplyBody(text: String, turn: String?, complete: Boolean, claim: java.util.concurrent.atomic.AtomicBoolean?, color: Color = MaterialTheme.colorScheme.onSurface) = key(turn) {
    val longTextReveal = LocalDisplayOptions.current.longTextReveal
    val context = LocalContext.current
    var skip by remember { mutableStateOf(false) }
    val firstAppearance = remember(claim) { turn != null && claim?.compareAndSet(false, true) == true }
    val animate = turn != null && firstAppearance && longTextReveal && !skip &&
        context.motionAllowed() && (!complete || longAnswer(text))
    if (animate) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            TextButton(
                onClick = { skip = true },
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
            ) { Text("立即显示") }
            val renderer = remember(context) { Markwon.create(context) }
            MarkdownBody(renderer, if (complete) text else safeTail(text), color,
                MaterialTheme.colorScheme.primary, 19f, false, true, !complete) { skip = true }
        }
    } else ReplyMarkdown(if (turn == null || complete) text else safeTail(text), color)
}

@Composable
internal fun ReplyMarkdown(markdown: String, color: Color = MaterialTheme.colorScheme.onSurface) {
    val context = LocalContext.current
    val renderer = remember(context) { Markwon.create(context) }
    MarkdownBody(renderer, markdown, color, MaterialTheme.colorScheme.primary, 19f, false)
}

@Composable
private fun MarkdownBody(
    renderer: Markwon, markdown: String, color: Color, linkColor: Color, size: Float, guide: Boolean,
    animate: Boolean = false, loading: Boolean = false, done: () -> Unit = {},
) {
    val onDone by rememberUpdatedState(done)
    AndroidView(
        modifier = Modifier.fillMaxWidth(),
        factory = { context ->
            RevealTextView(context).apply {
                textSize = size
                setLineSpacing(0f, 1.24f)
                includeFontPadding = false
                if (guide) {
                    setTextIsSelectable(true)
                    movementMethod = LinkMovementMethod.getInstance()
                }
            }
        },
        update = { view ->
            view.setTextColor(color.toArgb())
            view.setLinkTextColor(linkColor.toArgb())
            val version = Triple(markdown, animate, loading)
            if (view.tag != version) {
                val formatted = SpannableStringBuilder(renderer.toMarkdown(markdown))
                // Ordinary replies can contain arbitrary web links. Keep labels, disable actions.
                if (!guide) formatted.getSpans(0, formatted.length, android.text.style.ClickableSpan::class.java)
                    .forEach { formatted.removeSpan(it) }
                // Only compact blank paragraph separators. Keep headings, links and list spans intact.
                val gap = (8 * view.resources.displayMetrics.density).toInt()
                for (i in 1 until formatted.length) {
                    if (formatted[i] == '\n' && formatted[i - 1] == '\n') {
                        formatted.setSpan(LineHeightSpan { _, _, _, _, _, metrics ->
                            metrics.ascent = -gap
                            metrics.top = -gap
                            metrics.descent = 0
                            metrics.bottom = 0
                        }, i, i + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                }
                view.offer(renderer, formatted, animate, loading) { onDone() }
                view.tag = version
            }
        },
    )
}
