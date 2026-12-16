package app.paper15.ui.components

import androidx.compose.animation.Animatable
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.semantics.Role
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.paper15.R
import app.paper15.core.Cc
import app.paper15.ui.theme.P
import app.paper15.ui.theme.Space

/** Small uppercase section label with generous space above: structure without card stacks. */
@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier, trailing: @Composable (() -> Unit)? = null) {
    Row(
        modifier.fillMaxWidth().padding(top = Space.l, bottom = Space.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text.uppercase(), style = MaterialTheme.typography.labelSmall, color = P.palette.muted, modifier = Modifier.weight(1f))
        trailing?.invoke()
    }
}

@Composable
fun Hairline(modifier: Modifier = Modifier) = HorizontalDivider(modifier, thickness = 1.dp, color = P.palette.hairline)

/** Label on the left, value on the right; the basic row of every list in the app. */
@Composable
fun KeyValue(label: String, value: String, valueColor: Color = Color.Unspecified, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = P.palette.muted, modifier = Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.bodyMedium, color = valueColor)
    }
}

/** Two metrics side by side separated by a hairline; used in stat grids. */
@Composable
fun MetricPair(a: Pair<String, String>, b: Pair<String, String>, aColor: Color = Color.Unspecified, bColor: Color = Color.Unspecified) {
    Row(Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
        Metric(a.first, a.second, aColor, Modifier.weight(1f))
        Metric(b.first, b.second, bColor, Modifier.weight(1f))
    }
    Hairline()
}

@Composable
fun Metric(label: String, value: String, color: Color = Color.Unspecified, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = P.palette.muted)
        Spacer(Modifier.height(Space.xs))
        Text(value, style = MaterialTheme.typography.titleMedium, color = color)
    }
}

/**
 * Text whose colour briefly tints green or red when [key] moves up or down, then fades
 * back. Subtle by design: 700 ms, no movement.
 */
@Composable
fun TickingText(text: String, key: Double?, style: TextStyle, modifier: Modifier = Modifier, base: Color = LocalContentColor.current) {
    val pal = P.palette
    val anim = remember { Animatable(base) }
    var last by remember { mutableStateOf(key) }
    val baseNow by rememberUpdatedState(base)
    LaunchedEffect(key) {
        val prev = last
        last = key
        if (prev != null && key != null && prev != key) {
            anim.snapTo(if (key > prev) pal.up else pal.down)
            anim.animateTo(baseNow, tween(700))
        } else {
            anim.snapTo(baseNow)
        }
    }
    LaunchedEffect(base) { anim.snapTo(base) }
    Text(text, style = style, color = anim.value, modifier = modifier)
}

fun pnlColor(cc: Cc, up: Color, down: Color, neutral: Color): Color = when {
    cc > 0 -> up
    cc < 0 -> down
    else -> neutral
}

/** Solid green/red when enabled; outlined when disabled. */
@Composable
fun SideButton(text: String, isUp: Boolean, enabled: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val pal = P.palette
    val c = if (isUp) pal.up else pal.down
    val on = if (isUp) pal.onUp else pal.onDown
    val shape = RoundedCornerShape(12.dp)
    if (enabled) {
        Button(
            onClick = onClick,
            modifier = modifier.heightIn(min = 52.dp),
            shape = shape,
            colors = ButtonDefaults.buttonColors(containerColor = c, contentColor = on),
        ) { Text(text, style = MaterialTheme.typography.labelLarge) }
    } else {
        OutlinedButton(
            onClick = {},
            enabled = false,
            modifier = modifier.heightIn(min = 52.dp),
            shape = shape,
            border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        ) { Text(text, style = MaterialTheme.typography.labelLarge, color = pal.muted) }
    }
}

/** Neutral action button in the accent colour. */
@Composable
fun AccentButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    if (enabled) {
        Button(onClick = onClick, modifier = modifier.heightIn(min = 48.dp), shape = RoundedCornerShape(12.dp)) {
            Text(text, style = MaterialTheme.typography.labelLarge)
        }
    } else {
        OutlinedButton(onClick = {}, enabled = false, modifier = modifier.heightIn(min = 48.dp), shape = RoundedCornerShape(12.dp)) {
            Text(text, style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Composable
fun QuietButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.primary) {
    OutlinedButton(
        onClick = onClick, modifier = modifier.heightIn(min = 44.dp), shape = RoundedCornerShape(12.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) { Text(text, style = MaterialTheme.typography.labelLarge, color = color) }
}

/** Compact pill-style segmented control. */
@Composable
fun <T> Segmented(options: List<T>, selected: T, label: (T) -> String, onSelect: (T) -> Unit, modifier: Modifier = Modifier) {
    val outline = MaterialTheme.colorScheme.outline
    Row(
        modifier.clip(RoundedCornerShape(10.dp)).border(1.dp, outline, RoundedCornerShape(10.dp)).padding(2.dp),
    ) {
        options.forEach { o ->
            val sel = o == selected
            Box(
                Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (sel) MaterialTheme.colorScheme.surfaceContainerHighest else Color.Transparent)
                    .clickable { onSelect(o) }
                    .padding(vertical = 8.dp, horizontal = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    label(o), style = MaterialTheme.typography.labelMedium,
                    color = if (sel) MaterialTheme.colorScheme.onSurface else P.palette.muted,
                )
            }
        }
    }
}

/**
 * Numeric input that keeps its own text while editing and reports parsed values.
 * [prefix]/[suffix] are drawn inside the box (e.g. "$", "%").
 */
@Composable
fun NumberField(
    value: Double,
    onValue: (Double) -> Unit,
    modifier: Modifier = Modifier,
    prefix: String = "",
    suffix: String = "",
    decimals: Int = 0,
    enabled: Boolean = true,
    min: Double = 0.0,
    max: Double = Double.MAX_VALUE,
) {
    fun fmt(v: Double) = if (decimals == 0) v.toLong().toString() else "%.${decimals}f".format(v).trimEnd('0').trimEnd('.')
    var text by remember { mutableStateOf(fmt(value)) }
    // Follow external changes (e.g. "apply optimizer row") unless the text already means the same.
    LaunchedEffect(value) { if (text.toDoubleOrNull() != value) text = fmt(value) }
    val outline = MaterialTheme.colorScheme.outline
    val fg = if (enabled) MaterialTheme.colorScheme.onSurface else P.palette.muted
    Row(
        modifier
            .clip(RoundedCornerShape(10.dp))
            .border(1.dp, outline, RoundedCornerShape(10.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (prefix.isNotEmpty()) Text(prefix, style = MaterialTheme.typography.bodyLarge, color = P.palette.muted)
        BasicTextField(
            value = text,
            onValueChange = { s ->
                val clean = s.filter { it.isDigit() || (decimals > 0 && it == '.') }
                text = clean
                clean.toDoubleOrNull()?.let { if (it in min..max) onValue(it) }
            },
            enabled = enabled,
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = fg, textAlign = TextAlign.End),
            keyboardOptions = KeyboardOptions(keyboardType = if (decimals > 0) KeyboardType.Decimal else KeyboardType.Number),
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            modifier = Modifier.weight(1f),
        )
        if (suffix.isNotEmpty()) Text(suffix, style = MaterialTheme.typography.bodyLarge, color = P.palette.muted, modifier = Modifier.padding(start = 2.dp))
    }
}

/** A rule row: title + subtitle + switch, with the rule's inputs underneath when enabled. */
@Composable
fun RuleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onChecked: (Boolean) -> Unit,
    content: (@Composable () -> Unit)? = null,
) {
    Column(Modifier.fillMaxWidth().animateContentSize().padding(bottom = if (content != null) 12.dp else 0.dp)) {
        SwitchRow(title, checked, onChecked, subtitle = subtitle)
        if (content != null) {
            Box(Modifier.fillMaxWidth()) { content() }
        }
    }
    Hairline()
}

/**
 * One line with a switch on the right; the whole row is the touch target, so the switch
 * itself can stay small.
 */
@Composable
fun SwitchRow(title: String, checked: Boolean, onChecked: (Boolean) -> Unit, subtitle: String? = null, strong: Boolean = true) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .toggleable(value = checked, role = Role.Switch, onValueChange = onChecked)
            .padding(vertical = if (subtitle != null) 12.dp else 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = if (strong) MaterialTheme.typography.titleSmall else MaterialTheme.typography.bodyMedium)
            if (subtitle != null) {
                Spacer(Modifier.height(2.dp))
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = P.palette.muted)
            }
        }
        Spacer(Modifier.width(Space.m))
        SwitchMark(checked)
    }
}

/** Standalone switch with its own 48dp touch target. Inside a row, prefer [SwitchRow]. */
@Composable
fun AppSwitch(checked: Boolean, onChecked: (Boolean) -> Unit) {
    Box(
        Modifier.size(48.dp).toggleable(value = checked, role = Role.Switch, onValueChange = onChecked),
        contentAlignment = Alignment.CenterEnd,
    ) { SwitchMark(checked) }
}

/**
 * The drawn switch: a 36x20 track with a sliding knob. Smaller and flatter than the
 * Material default so rule lists stay dense. Not clickable by itself.
 */
@Composable
fun SwitchMark(checked: Boolean) {
    val pal = P.palette
    val on = MaterialTheme.colorScheme.primary
    val track by animateColorAsState(if (checked) on else MaterialTheme.colorScheme.surfaceContainerHighest, label = "track")
    val knob by animateColorAsState(if (checked) MaterialTheme.colorScheme.onPrimary else pal.muted, label = "knob")
    val pos by animateFloatAsState(if (checked) 1f else 0f, tween(160), label = "pos")
    Canvas(Modifier.size(width = 36.dp, height = 20.dp)) {
        val r = size.height / 2
        drawRoundRect(track, cornerRadius = androidx.compose.ui.geometry.CornerRadius(r, r))
        val kr = r - 3.dp.toPx()
        val x = r + (size.width - 2 * r) * pos
        drawCircle(knob, kr, Offset(x, r))
    }
}

@Composable
fun NavRow(title: String, subtitle: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = P.palette.muted)
        }
        Icon(painterResource(R.drawable.ic_chevron), null, tint = P.palette.muted, modifier = Modifier.size(20.dp))
    }
    Hairline()
}

@Composable
fun Tag(text: String, color: Color) {
    Text(
        text.uppercase(),
        style = MaterialTheme.typography.labelSmall,
        color = color,
        modifier = Modifier
            .clip(RoundedCornerShape(4.dp))
            .background(color.copy(alpha = 0.14f))
            .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

@Composable
fun RowScope.Cell(text: String, weight: Float, color: Color = Color.Unspecified, align: TextAlign = TextAlign.Start, style: TextStyle = MaterialTheme.typography.bodySmall) {
    Text(text, style = style, color = color, textAlign = align, modifier = Modifier.weight(weight), maxLines = 1)
}

/**
 * Minimal line chart: dashed baseline, a single line, an end marker, and optional
 * high/low value labels. No gradient fill. Colour defaults to green/red by where the
 * line ends relative to [baseline] (for P&L); pass [color] for non-directional series.
 */
@Composable
fun LineChart(
    values: List<Double>,
    modifier: Modifier = Modifier,
    baseline: Double = 0.0,
    color: Color? = null,
    range: ClosedFloatingPointRange<Double>? = null,
    label: ((Double) -> String)? = null,
    empty: String = "Not enough trades to chart yet",
) {
    val pal = P.palette
    val grid = pal.hairline
    val muted = pal.muted
    if (values.size < 2) {
        Box(modifier, contentAlignment = Alignment.Center) {
            Text(empty, style = MaterialTheme.typography.bodySmall, color = muted)
        }
        return
    }
    val lineColor = color ?: if (values.last() >= baseline) pal.up else pal.down
    val lo = range?.start ?: minOf(values.min(), baseline)
    val hi = range?.endInclusive ?: maxOf(values.max(), baseline)
    Box(modifier) {
        // Value labels get their own left gutter so they never sit on the line.
        Canvas(Modifier.matchParentSize().padding(start = if (label != null) 44.dp else 0.dp)) {
            val span = (hi - lo).takeIf { it > 0 } ?: 1.0
            val padY = 12.dp.toPx()
            fun y(v: Double) = (padY + (size.height - 2 * padY) * (1 - (v - lo) / span)).toFloat()
            fun x(i: Int) = size.width * i / (values.size - 1).toFloat()
            val by = y(baseline)
            drawLine(grid, Offset(0f, by), Offset(size.width, by), 1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 6f)))
            val path = Path()
            values.forEachIndexed { i, v -> if (i == 0) path.moveTo(x(i), y(v)) else path.lineTo(x(i), y(v)) }
            drawPath(path, lineColor, style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
            drawCircle(lineColor.copy(alpha = 0.25f), 7.dp.toPx(), Offset(x(values.lastIndex), y(values.last())))
            drawCircle(lineColor, 3.dp.toPx(), Offset(x(values.lastIndex), y(values.last())))
        }
        if (label != null) {
            val st = MaterialTheme.typography.labelSmall
            Text(label(hi), style = st, color = muted, modifier = Modifier.align(Alignment.TopStart).padding(top = 4.dp))
            Text(label(lo), style = st, color = muted, modifier = Modifier.align(Alignment.BottomStart).padding(bottom = 4.dp))
        }
    }
}

/** Two-tone bar splitting 100% between Up and Down. */
@Composable
fun ProbabilityBar(upPct: Double?, modifier: Modifier = Modifier) {
    val pal = P.palette
    val up = (upPct ?: 50.0).coerceIn(0.5, 99.5).toFloat()
    Row(modifier.height(6.dp)) {
        Box(Modifier.weight(up).fillMaxHeight6().clip(RoundedCornerShape(3.dp)).background(if (upPct == null) pal.hairline else pal.up))
        Spacer(Modifier.width(3.dp))
        Box(Modifier.weight(100f - up).fillMaxHeight6().clip(RoundedCornerShape(3.dp)).background(if (upPct == null) pal.hairline else pal.down))
    }
}

private fun Modifier.fillMaxHeight6() = this.then(Modifier.height(6.dp))

/**
 * Where BTC sits against the price to beat: a track centred on the strike with a marker
 * for the current price, scaled so the marker stays on the track.
 */
@Composable
fun DistanceTrack(distance: Double?, cushion: Double?, modifier: Modifier = Modifier, centerLabel: String = "Price to beat", showScale: Boolean = true) {
    val pal = P.palette
    val scale = maxOf(100.0, kotlin.math.abs(distance ?: 0.0) * 1.25, (cushion ?: 0.0) * 1.5)
    val mark = if (distance == null) null else if (distance >= 0) pal.up else pal.down
    val accent = MaterialTheme.colorScheme.primary
    Column(modifier) {
        Canvas(Modifier.fillMaxWidth().height(20.dp)) {
            val cy = size.height / 2
            fun x(d: Double) = (size.width / 2 + (d / scale) * size.width / 2).toFloat()
            drawLine(pal.hairline, Offset(0f, cy), Offset(size.width, cy), 2.dp.toPx(), cap = StrokeCap.Round)
            if (cushion != null && cushion > 0) {
                // The cushion band: entries need BTC outside it.
                drawLine(accent.copy(alpha = 0.35f), Offset(x(-cushion), cy), Offset(x(cushion), cy), 4.dp.toPx(), cap = StrokeCap.Round)
            }
            drawLine(pal.muted, Offset(x(0.0), cy - 7.dp.toPx()), Offset(x(0.0), cy + 7.dp.toPx()), 1.5.dp.toPx())
            if (distance != null && mark != null) {
                drawLine(mark.copy(alpha = 0.5f), Offset(x(0.0), cy), Offset(x(distance), cy), 2.dp.toPx())
                drawCircle(mark, 5.dp.toPx(), Offset(x(distance), cy))
            }
        }
        Row(Modifier.fillMaxWidth()) {
            val st = MaterialTheme.typography.labelSmall
            if (showScale) Text("-$${scale.toLong()}", style = st, color = pal.muted)
            Spacer(Modifier.weight(1f))
            Text(centerLabel, style = st, color = pal.muted)
            Spacer(Modifier.weight(1f))
            if (showScale) Text("+$${scale.toLong()}", style = st, color = pal.muted)
        }
    }
}

/** Row of small preset chips. */
@Composable
fun <T> Chips(options: List<T>, label: (T) -> String, selected: T?, onPick: (T) -> Unit, modifier: Modifier = Modifier) {
    val outline = MaterialTheme.colorScheme.outline
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(Space.s)) {
        options.forEach { o ->
            val sel = o == selected
            Text(
                label(o),
                style = MaterialTheme.typography.labelMedium,
                color = if (sel) MaterialTheme.colorScheme.onSurface else P.palette.muted,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(8.dp))
                    .border(1.dp, if (sel) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f) else outline, RoundedCornerShape(8.dp))
                    .clickable { onPick(o) }
                    .padding(vertical = 8.dp),
            )
        }
    }
}

/** Small dot that breathes while [active]. */
@Composable
fun PulseDot(active: Boolean, color: Color, modifier: Modifier = Modifier) {
    val t = rememberInfiniteTransition(label = "pulse")
    val a by t.animateFloat(
        initialValue = 0.35f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween<Float>(1100), RepeatMode.Reverse),
        label = "a",
    )
    Box(modifier.size(8.dp).clip(androidx.compose.foundation.shape.CircleShape).background(color.copy(alpha = if (active) a else 0.35f)))
}

@Composable
fun ScreenTitle(title: String, trailing: @Composable (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(top = Space.m, bottom = Space.s), verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = MaterialTheme.typography.headlineMedium, modifier = Modifier.weight(1f))
        trailing?.invoke()
    }
}

@Composable
fun Note(text: String, modifier: Modifier = Modifier) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = P.palette.muted, modifier = modifier.padding(vertical = Space.s))
}

val Arr = Arrangement.spacedBy(Space.s)

/**
 * A folded section: a title row with a chevron; [content] shows when opened. Used for
 * explanations that matter once and then get in the way.
 */
@Composable
fun Disclosure(title: String, modifier: Modifier = Modifier, initiallyOpen: Boolean = false, content: @Composable () -> Unit) {
    var open by androidx.compose.runtime.saveable.rememberSaveable(title) { mutableStateOf(initiallyOpen) }
    val rot by animateFloatAsState(if (open) 180f else 0f, label = "chev")
    Column(modifier.fillMaxWidth().animateContentSize()) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { open = !open }.padding(vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            Icon(painterResource(R.drawable.ic_expand), if (open) "Hide" else "Show", tint = P.palette.muted, modifier = Modifier.size(20.dp).rotate(rot))
        }
        if (open) {
            content()
            Spacer(Modifier.height(Space.s))
        }
    }
}

/** A quiet block for a short summary: raised background, no border, no shadow. */
@Composable
fun Panel(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Column(
        modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(P.palette.raised).padding(Space.m),
    ) { content() }
}

/** Plain text input in the same outlined style as [NumberField]. [mono] for keys and ids. */
@Composable
fun TextInput(
    value: String,
    onValue: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    minLines: Int = 1,
    mono: Boolean = false,
) {
    val outline = MaterialTheme.colorScheme.outline
    val style = MaterialTheme.typography.bodyMedium.copy(
        color = MaterialTheme.colorScheme.onSurface,
        fontFamily = if (mono) androidx.compose.ui.text.font.FontFamily.Monospace else null,
        fontSize = if (mono) androidx.compose.ui.unit.TextUnit(12f, androidx.compose.ui.unit.TextUnitType.Sp) else MaterialTheme.typography.bodyMedium.fontSize,
    )
    Box(
        modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).border(1.dp, outline, RoundedCornerShape(10.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        if (value.isEmpty()) Text(placeholder, style = style, color = P.palette.muted)
        BasicTextField(
            value = value, onValueChange = onValue, textStyle = style, minLines = minLines, singleLine = minLines == 1,
            maxLines = if (minLines == 1) 1 else 8,
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary), modifier = Modifier.fillMaxWidth(),
        )
    }
}
