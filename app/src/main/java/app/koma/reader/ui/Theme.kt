@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package app.koma.reader.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.koma.reader.*
import app.koma.reader.R
import app.koma.reader.core.*
import app.koma.reader.storage.*
import coil3.compose.AsyncImage
import kotlinx.coroutines.*

import android.os.Build
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.semantics.*

val C: ColorScheme @Composable get() = MaterialTheme.colorScheme
val vm: KomaModel @Composable get() = Model.current
val Model = staticCompositionLocalOf<KomaModel> { error("Missing model") }
val actions = staticCompositionLocalOf<Actions> { error("Missing navigation") }
class Actions(val open: (Manga) -> Unit, val read: (Reading) -> Unit, val back: () -> Unit, val settings: () -> Unit)

@OptIn(ExperimentalTextApi::class)
private fun family(id: Int) = FontFamily(listOf(400, 500, 600, 700, 800).map {
    Font(id, FontWeight(it), variationSettings = FontVariation.Settings(FontVariation.weight(it)))
})
val display = family(R.font.unbounded)
val body = family(R.font.onest)

private fun type(size: Int, height: Int, bold: Boolean = false, heading: Boolean = false) =
    TextStyle(fontFamily = if (heading) display else body, fontSize = size.sp, lineHeight = height.sp,
        fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal, fontFeatureSettings = "tnum",
        letterSpacing = if (heading) (-0.4).sp else 0.sp)

private val typography = Typography(
    displayLarge = type(32,40,true,true), displayMedium = type(28,36,true,true), displaySmall = type(24,30,true,true),
    headlineLarge = type(26,32,true,true), headlineMedium = type(24,30,true,true), headlineSmall = type(19,25,true,true),
    titleLarge = type(16,22,true,true), titleMedium = type(14,19,true), titleSmall = type(13,17,true),
    bodyLarge = type(15,21), bodyMedium = type(13,19), bodySmall = type(12,16),
    labelLarge = type(13,17,true), labelMedium = type(12,16,true), labelSmall = type(11,14,true)
)

@Composable
fun KomaTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val context = LocalContext.current
    val colors = when {
        Build.VERSION.SDK_INT >= 31 && dark -> dynamicDarkColorScheme(context)
        Build.VERSION.SDK_INT >= 31 -> dynamicLightColorScheme(context)
        dark -> darkColorScheme(
            surface = Color(0xff090a0e), background = Color(0xff090a0e), surfaceContainerLow = Color(0xff101116),
            surfaceContainer = Color(0xff16171e), surfaceContainerHigh = Color(0xff1e2029), surfaceContainerHighest = Color(0xff262932),
            primary = Color(0xffaabfff), onPrimary = Color(0xff10204a), primaryContainer = Color(0xff252f55),
            onPrimaryContainer = Color(0xffdce4ff), secondaryContainer = Color(0xff252b40), onSecondaryContainer = Color(0xffe0e7ff),
            onSurface = Color(0xffe9ebf4), onSurfaceVariant = Color(0xffb0b5c5))
        else -> lightColorScheme(
            surface = Color(0xfff7f8fe), background = Color(0xfff7f8fe), surfaceContainerLow = Color(0xfff0f1f7),
            surfaceContainer = Color(0xffe8eaf1), surfaceContainerHigh = Color(0xffdfe1eb), surfaceContainerHighest = Color(0xffd6d9e4),
            primary = Color(0xff3846a1), onPrimary = Color.White, primaryContainer = Color(0xffd0ddff),
            onPrimaryContainer = Color(0xff111e4a), secondaryContainer = Color(0xffd6def7),
            onSurface = Color(0xff090e1a), onSurfaceVariant = Color(0xff42495e))
    }
    MaterialExpressiveTheme(colorScheme = colors, typography = typography, content = content)
}

@Composable
fun Symbol(id: Int, text: String? = null, size: Int = 18, color: Color = LocalContentColor.current) =
    Icon(painterResource(id), text, Modifier.size(size.dp), tint = color)

@Composable
fun Square(
    id: Int,
    text: String,
    label: Boolean = false,
    primary: Boolean = false,
    tonal: Boolean = label,
    action: () -> Unit
) {
    val src = remember { MutableInteractionSource() }
    val pressed by src.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) .91f else 1f, spring(stiffness = 600f), label = "sqScale")
    val bg = when {
        primary -> C.primary
        tonal -> C.secondaryContainer
        else -> C.surfaceContainerHighest
    }
    val fg = when {
        primary -> C.onPrimary
        tonal -> C.onSecondaryContainer
        else -> C.onSurface
    }
    Row(Modifier.scale(scale).height(40.dp).widthIn(min = 40.dp).clip(RoundedCornerShape(14.dp))
        .background(bg).clickable(src, LocalIndication.current, role = Role.Button, onClick = action)
        .padding(horizontal = if (label) 12.dp else 8.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center) {
        Symbol(id, if (label) null else text, color = fg)
        if (label) Text(text, Modifier.padding(start = 6.dp), style = MaterialTheme.typography.labelLarge, color = fg)
    }
}

@Composable
fun ExpressiveChip(
    label: String,
    selected: Boolean,
    icon: Int? = null,
    onClick: () -> Unit
) {
    val touch = remember { MutableInteractionSource() }
    val pressed by touch.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.94f else 1f, spring(stiffness = 620f), label = "chipScale")
    val corner by animateDpAsState(if (selected) 16.dp else 11.dp, spring(stiffness = 500f), label = "chipCorner")
    val bg by animateColorAsState(
        targetValue = if (selected) C.primaryContainer else C.surfaceContainerHigh,
        label = "chipBg"
    )
    val fg by animateColorAsState(
        targetValue = if (selected) C.onPrimaryContainer else C.onSurfaceVariant,
        label = "chipFg"
    )
    Row(
        modifier = Modifier
            .scale(scale)
            .height(36.dp)
            .clip(RoundedCornerShape(corner))
            .background(bg)
            .semantics { this.selected = selected }
            .clickable(touch, LocalIndication.current, role = Role.Button, onClick = onClick)
            .padding(horizontal = if (selected || icon != null) 12.dp else 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        if (selected) {
            Symbol(R.drawable.ic_check, null, size = 15, color = fg)
        } else if (icon != null) {
            Symbol(icon, null, size = 15, color = fg)
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium.copy(
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
            ),
            color = fg,
            maxLines = 1
        )
    }
}

@Composable
fun Heading(title: String, meta: String = "", actions: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(bottom = 12.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.headlineMedium)
            if (meta.isNotEmpty()) Meta(meta)
        }
        actions()
    }
}

@Composable
fun Section(title: String, end: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 9.dp).heightIn(min = 25.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
        end()
    }
}

@Composable
fun Link(text: String, icon: Int? = null, action: () -> Unit) {
    Row(Modifier.clip(RoundedCornerShape(10.dp)).clickable(role = Role.Button, onClick = action)
        .padding(horizontal = 7.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        if (icon != null) {
            Symbol(icon, color = C.primary, size = 16)
            Spacer(Modifier.width(4.dp))
        }
        Text(text, color = C.primary, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
fun Meta(text: String, lines: Int = 2) = Text(text, style = MaterialTheme.typography.bodySmall,
    color = C.onSurfaceVariant, maxLines = lines, overflow = TextOverflow.Ellipsis)

@Composable
fun Name(text: String, lines: Int = 1) = Text(text, style = MaterialTheme.typography.titleMedium,
    maxLines = lines, overflow = TextOverflow.Ellipsis)

@Composable
fun Notice(text: String, retry: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(vertical = 5.dp).clip(RoundedCornerShape(13.dp))
        .background(C.errorContainer).padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
        Symbol(R.drawable.ic_error, color = C.onErrorContainer)
        Text(text, Modifier.weight(1f).padding(horizontal = 7.dp), style = MaterialTheme.typography.bodySmall,
            color = C.onErrorContainer, maxLines = 4, overflow = TextOverflow.Ellipsis)
        if (retry != null) Square(R.drawable.ic_refresh, "Повторить", action = retry)
    }
}

@Composable
fun Empty(text: String) {
    Box(Modifier.fillMaxWidth().padding(vertical = 36.dp, horizontal = 12.dp), contentAlignment = Alignment.Center) {
        Text(text, style = MaterialTheme.typography.bodyMedium, color = C.onSurfaceVariant)
    }
}

@Composable
fun Cover(m: Manga, modifier: Modifier) {
    Box(modifier.background(C.surfaceContainerHigh), contentAlignment = Alignment.Center) {
        Symbol(R.drawable.ic_menu_book, color = C.onSurfaceVariant)
        AsyncImage(model = coverModel(m), contentDescription = null, contentScale = ContentScale.Crop,
            modifier = Modifier.matchParentSize())
    }
}

@Composable
fun Segment(index: Int, size: Int, manga: Manga? = null, action: (() -> Unit)? = null,
            content: @Composable RowScope.() -> Unit) {
    val a = if (index == 0) 22.dp else 8.dp
    val b = if (index == size - 1) 22.dp else 8.dp
    Row(Modifier.fillMaxWidth().padding(bottom = 3.dp).clip(RoundedCornerShape(a, a, b, b))
        .background(C.surfaceContainer).then(if (action != null) Modifier.clickable(onClick = action) else Modifier)
        .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (manga != null) Cover(manga, Modifier.size(44.dp,60.dp).clip(RoundedCornerShape(12.dp)))
        content()
    }
}

@Composable
fun Connected(labels: List<String>, selected: Set<Int>, icons: List<Int> = emptyList(), choose: (Int) -> Unit) {
    if (labels.isEmpty()) return
    if (labels.size == 1) {
        val active = 0 in selected
        val touch = remember { MutableInteractionSource() }
        val pressed by touch.collectIsPressedAsState()
        val scale by animateFloatAsState(if (pressed) .97f else 1f, spring(stiffness = 600f))
        val radius by animateDpAsState(if (active) 20.dp else 16.dp, spring())
        val bg by animateColorAsState(if (active) C.primaryContainer else C.surfaceContainerHigh)
        val fg = if (active) C.onPrimaryContainer else C.onSurfaceVariant
        Row(
            Modifier.fillMaxWidth().scale(scale).height(40.dp)
                .clip(RoundedCornerShape(radius)).background(bg)
                .semantics { this.selected = active }
                .clickable(touch, LocalIndication.current, role = Role.Button) { choose(0) }
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            icons.getOrNull(0)?.let {
                Symbol(it, size = 16, color = fg)
                Spacer(Modifier.width(6.dp))
            }
            Text(
                labels[0],
                style = MaterialTheme.typography.labelMedium,
                color = fg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        return
    }
    key(labels.size) {
        ButtonGroup(overflowIndicator = { ButtonGroupDefaults.OverflowIndicator(it) },
            modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            labels.forEachIndexed { i, label ->
                customItem(buttonGroupContent = {
                    val active = i in selected
                    val touch = remember { MutableInteractionSource() }
                    val outer = if (active) 20.dp else 16.dp
                    val start by animateDpAsState(if (i == 0 || active) outer else 5.dp, spring())
                    val end by animateDpAsState(if (i == labels.lastIndex || active) outer else 5.dp, spring())
                    val bg by animateColorAsState(if (active) C.primaryContainer else C.surfaceContainerHigh)
                    val fg = if (active) C.onPrimaryContainer else C.onSurfaceVariant
                    Row(Modifier.weight(1f).animateWidth(touch).height(40.dp)
                        .clip(RoundedCornerShape(start, end, end, start)).background(bg)
                        .semantics { this.selected = active }
                        .clickable(touch, LocalIndication.current, role = Role.Button) { choose(i) }
                        .padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                        icons.getOrNull(i)?.let {
                            Symbol(it, size = 16, color = fg)
                            Spacer(Modifier.width(5.dp))
                        }
                        Text(label, style = MaterialTheme.typography.labelMedium, color = fg, maxLines = 1,
                            overflow = TextOverflow.Ellipsis)
                    }
                }, menuContent = { menu ->
                    DropdownMenuItem({ Text(label) }, { menu.dismiss(); choose(i) })
                })
            }
        }
    }
}

data class DockFabAction(
    val icon: Int,
    val label: String,
    val onClick: () -> Unit
)

@Composable
fun Dock(
    selected: Int,
    badge: Int,
    fab: DockFabAction? = null,
    change: (Int) -> Unit
) {
    val labels = listOf("Обзор", "Полка", "Новое", "Офлайн")
    val icons = listOf(
        R.drawable.ic_explore,
        R.drawable.ic_local_library,
        R.drawable.ic_notifications,
        R.drawable.ic_download
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Surface(
            modifier = Modifier.weight(1f),
            shape = RoundedCornerShape(24.dp),
            color = C.surfaceContainerHigh,
            shadowElevation = 8.dp
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(5.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                labels.forEachIndexed { i, title ->
                    val active = i == selected
                    val bg by animateColorAsState(
                        targetValue = if (active) C.primaryContainer else Color.Transparent,
                        label = "dockSlotBg"
                    )
                    val fg by animateColorAsState(
                        targetValue = if (active) C.onPrimaryContainer else C.onSurfaceVariant,
                        label = "dockSlotFg"
                    )
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .height(50.dp)
                            .clip(RoundedCornerShape(19.dp))
                            .background(bg)
                            .semantics { this.selected = active }
                            .clickable(role = Role.Tab) { change(i) },
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically)
                    ) {
                        BadgedBox(
                            badge = {
                                if (i == 2 && badge > 0) {
                                    Badge(
                                        containerColor = C.primary,
                                        contentColor = C.onPrimary
                                    ) {
                                        Text(if (badge > 99) "99+" else badge.toString())
                                    }
                                }
                            }
                        ) {
                            Symbol(icons[i], null, 20, fg)
                        }
                        Text(
                            text = title,
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontSize = 10.sp,
                                lineHeight = 12.sp,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium
                            ),
                            color = fg,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = fab != null,
            enter = fadeIn(tween(180)) + scaleIn(tween(180), initialScale = 0.85f),
            exit = fadeOut(tween(140)) + scaleOut(tween(140), targetScale = 0.85f)
        ) {
            val action = fab ?: return@AnimatedVisibility
            val touch = remember { MutableInteractionSource() }
            val pressed by touch.collectIsPressedAsState()
            val scale by animateFloatAsState(
                targetValue = if (pressed) 0.92f else 1f,
                animationSpec = spring(stiffness = 620f),
                label = "dockFabScale"
            )
            val corner by animateDpAsState(
                targetValue = if (pressed) 15.dp else 20.dp,
                animationSpec = spring(stiffness = 520f),
                label = "dockFabCorner"
            )
            Surface(
                modifier = Modifier
                    .size(60.dp)
                    .scale(scale),
                shape = RoundedCornerShape(corner),
                color = C.primary,
                contentColor = C.onPrimary,
                shadowElevation = 8.dp
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .clickable(touch, LocalIndication.current, role = Role.Button, onClick = action.onClick),
                    contentAlignment = Alignment.Center
                ) {
                    AnimatedContent(
                        targetState = action.icon to action.label,
                        transitionSpec = {
                            (fadeIn(tween(160)) + scaleIn(tween(160), initialScale = 0.86f))
                                .togetherWith(fadeOut(tween(120)))
                        },
                        label = "dockFabIcon"
                    ) { (iconRes, desc) ->
                        Symbol(iconRes, desc, size = 23, color = C.onPrimary)
                    }
                }
            }
        }
    }
}

fun Double.short() = toString().removeSuffix(".0")
fun Chapter.caption() = "Гл. ${number.short()}"
fun meta(vararg parts: String?) = parts.filterNotNull().filter(String::isNotBlank).joinToString(" · ")
fun elapsed(time: Long): String {
    if (time == 0L) return ""
    return when (val minutes = (System.currentTimeMillis() - time) / 60000) {
        in Long.MIN_VALUE..0 -> "только что"
        in 1..59 -> "$minutes мин назад"
        in 60..1439 -> "${minutes / 60} ч назад"
        else -> "${minutes / 1440} дн назад"
    }
}

