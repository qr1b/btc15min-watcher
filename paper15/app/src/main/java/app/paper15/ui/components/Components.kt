package app.paper15.ui.components

import androidx.compose.animation.Animatable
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
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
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
    Column(Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = P.palette.muted)
            }
            Spacer(Modifier.width(Space.m))
            AppSwitch(checked, onChecked)
        }
        if (content != null) {
            Spacer(Modifier.height(12.dp))
            Box(Modifier.fillMaxWidth()) { content() }
        }
    }
    Hairline()
}

@Composable
fun AppSwitch(checked: Boolean, onChecked: (Boolean) -> Unit) {
    Switch(
        checked = checked, onCheckedChange = onChecked,
        colors = SwitchDefaults.colors(
            checkedTrackColor = MaterialTheme.colorScheme.primary,
            checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
            uncheckedTrackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            uncheckedThumbColor = P.palette.muted,
            uncheckedBorderColor = Color.Transparent,
        ),
    )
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
            .border(1.dp, color.copy(alpha = 0.45f), RoundedCornerShape(4.dp))
            .padding(horizontal = 6.dp, vertical = 1.dp),
    )
}

@Composable
fun RowScope.Cell(text: String, weight: Float, color: Color = Color.Unspecified, align: TextAlign = TextAlign.Start, style: TextStyle = MaterialTheme.typography.bodySmall) {
    Text(text, style = style, color = color, textAlign = align, modifier = Modifier.weight(weight), maxLines = 1)
}

/**
 * Minimal line chart for P&L / equity: a zero baseline (dashed), the line in green or red
 * by where it ends, and a light end marker. No gradient fill.
 */
@Composable
fun LineChart(values: List<Double>, modifier: Modifier = Modifier, baseline: Double = 0.0) {
    val pal = P.palette
    val grid = pal.hairline
    val muted = pal.muted
    if (values.size < 2) {
        Box(modifier, contentAlignment = Alignment.Center) {
            Text("Not enough trades to chart yet", style = MaterialTheme.typography.bodySmall, color = muted)
        }
        return
    }
    val color = if (values.last() >= baseline) pal.up else pal.down
    Canvas(modifier) {
        val lo = minOf(values.min(), baseline)
        val hi = maxOf(values.max(), baseline)
        val span = (hi - lo).takeIf { it > 0 } ?: 1.0
        val padY = 8.dp.toPx()
        fun y(v: Double) = (padY + (size.height - 2 * padY) * (1 - (v - lo) / span)).toFloat()
        fun x(i: Int) = size.width * i / (values.size - 1).toFloat()
        val by = y(baseline)
        drawLine(grid, Offset(0f, by), Offset(size.width, by), 1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 6f)))
        val path = Path()
        values.forEachIndexed { i, v -> if (i == 0) path.moveTo(x(i), y(v)) else path.lineTo(x(i), y(v)) }
        drawPath(path, color, style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
        drawCircle(color, 3.dp.toPx(), Offset(x(values.lastIndex), y(values.last())))
    }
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
