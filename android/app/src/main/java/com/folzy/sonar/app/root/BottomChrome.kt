package com.folzy.sonar.app.root

import com.folzy.sonar.features.player.PlayerSurfaceRole
import com.folzy.sonar.features.player.playerSurface

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.snap
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import androidx.compose.ui.zIndex
import com.folzy.sonar.features.onboarding.onboardingTip
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import com.folzy.sonar.ui.theme.LocalMobileLook
import com.folzy.sonar.ui.theme.MobileLook
import com.folzy.sonar.ui.theme.Theme
import kotlin.math.max

// Нижняя панель — порт `BottomChrome` (ios/Sonar/App/RootView.swift), стиль «Плавающий» (по умолчанию на iPhone).
// Таб-бар и мини-плеер — одни и те же элементы в двух раскладках, поэтому переход плавный: панель вкладок сжимается
// в круг текущей вкладки, лупа уезжает вправо в свой круг, мини-плеер опускается между ними и сужается; прочие
// значки растворяются в левом круге. Пружина ~0,4 с. Размеры — `ChromeLayout`. Менять в обоих местах.

/** Пружина перехода: iOS `spring(response: 0.42, dampingFraction: 0.84)`, жёсткость = (2π / response)². */
private val MorphSpec = spring<Float>(dampingRatio = 0.84f, stiffness = 220f)

private const val ICON_SIDE = 27f
private const val SELECTED_ICON_SCALE = 1.04f
private const val HIDDEN_ICON_SCALE = 0.5f
private const val HIGHLIGHT_ALPHA = 0.09f
private const val SHADOW_ALPHA = 0.28f
private val ShadowElevation = 10.dp

/** Подсветка выбранной вкладки: запас от краёв ячейки (в развёрнутом) и круга (в свёрнутом). */
private const val HIGHLIGHT_INSET_X = 12f
private const val HIGHLIGHT_INSET_Y = 12f
private const val HIGHLIGHT_INSET_CIRCLE = 8f

/**
 * Подсказка первого запуска на значке вкладки (`OnboardingCore.tipIds`); у Главной своей нет (там «mix» — на самой Главной).
 * Профиль — это настройки: подсказка «Настройки» стоит на нём. Как `Tab.tipID` iPhone (`ChromeState.swift`).
 */
internal val Tab.tipId: String?
    get() = when (this) {
        Tab.home -> null
        Tab.library -> "library"
        Tab.search -> "search"
        Tab.profile -> "settings"
    }

/** Положить элемент по центру (cx, cy) заданного размера; координаты в dp от левого верхнего угла области панели. */
private fun Modifier.placed(cx: Float, cy: Float, width: Float, height: Float): Modifier =
    offset((cx - width / 2).dp, (cy - height / 2).dp).size(max(0f, width).dp, max(0f, height).dp)

/**
 * @param collapsed видимая форма (уже с учётом наличия мини-плеера, см. [ChromeLayout.isCollapsed])
 * @param mini `null` — мини-плеера нет, остаётся только таб-бар
 * @param nested открыт вложенный экран: значки вкладок не получают подсказок (`visible && !nested`, как `.onboardingTip(tab.tipID, active:)` iPhone)
 */
@Composable
fun BottomChrome(
    selected: Tab,
    collapsed: Boolean,
    mini: MiniPlayerState?,
    onTab: (Tab) -> Unit,
    onMiniOpen: () -> Unit,
    onMiniToggleLike: () -> Unit,
    onMiniTogglePlay: () -> Unit,
    modifier: Modifier = Modifier,
    nested: Boolean = false,
    onMiniGesture: ((String) -> Boolean)? = null,
    onMiniNeighbor: ((String) -> MiniPlayerState?)? = null,
) {
    val look = LocalMobileLook.current
    val style = look.text(MobileLook.TAB)
    val morph = if (look.flag(MobileLook.MOTION)) MorphSpec else snap<Float>()
    val adapted = look.flag(MobileLook.ADAPT)
    val tabs = Tab.entries
    val searchCircle = collapsed && selected != Tab.search
    val collapse by animateFloatAsState(if (collapsed) 1f else 0f, morph, label = "chrome-collapse")
    val searchGrow by animateFloatAsState(if (searchCircle) 1f else 0f, morph, label = "chrome-search")
    val selectedPos by animateFloatAsState(tabs.indexOf(selected).toFloat(), morph, label = "chrome-selected")

    BoxWithConstraints(modifier.fillMaxWidth().height(ChromeLayout.TOTAL_HEIGHT.dp)) {
        val w = maxWidth.value
        val g = ChromeLayout.EDGE
        val circle = ChromeLayout.CIRCLE
        val r = circle / 2
        val barH = ChromeLayout.BAR_HEIGHT
        val barW = MobileLook.width(style, w, g, tabs.size)
        val origin = (w - barW) / 2
        val cell = barW / tabs.size
        val leftX = g + r
        val rightX = w - g - r
        val rowY = ChromeLayout.TOTAL_HEIGHT - r
        fun cellX(position: Float) = origin + cell * (position + 0.5f)

        // панель вкладок ⇄ круг текущей вкладки (барная высота равна кругу — вертикаль не меняется)
        BarSurface(Modifier.placed(lerp(w / 2, leftX, collapse), rowY, lerp(barW, circle, collapse), barH),
            tabShape(style, barH, collapse), adapted)

        // подсветка выбранной вкладки — едет за выбором
        Box(
            Modifier
                .placed(
                    cx = lerp(cellX(selectedPos), leftX, collapse),
                    cy = rowY,
                    width = lerp(cell - HIGHLIGHT_INSET_X, circle - HIGHLIGHT_INSET_CIRCLE, collapse),
                    height = lerp(barH - HIGHLIGHT_INSET_Y, circle - HIGHLIGHT_INSET_CIRCLE, collapse),
                )
                .graphicsLayer { alpha = 1f - collapse }
                .background(Theme.text.copy(alpha = HIGHLIGHT_ALPHA), RoundedCornerShape(50)),
        )

        // круг поиска: вырастает из лупы панели
        BarSurface(
            Modifier
                .placed(lerp(cellX(tabs.indexOf(Tab.search).toFloat()), rightX, searchGrow), rowY, circle, circle)
                .graphicsLayer {
                    alpha = searchGrow
                    scaleX = lerp(HIDDEN_ICON_SCALE, 1f, searchGrow)
                    scaleY = scaleX
                }, adapted = adapted,
        )

        tabs.forEachIndexed { index, tab ->
            val isSelected = tab == selected
            val toRight = collapsed && tab == Tab.search && !isSelected
            TabButton(
                tab = tab,
                showTitle = !collapsed && (style == "standard" || style == "rounded"),
                selected = isSelected,
                visible = !collapsed || isSelected || toRight,
                tipActive = !nested,
                centerX = when {
                    !collapsed -> cellX(index.toFloat())
                    toRight -> rightX
                    else -> leftX
                },
                width = if (collapsed) circle else cell,
                centerY = rowY,
                height = barH,
                onClick = { onTab(tab) },
            )
        }

        if (mini != null) {
            val miniLeft by animateFloatAsState(if (collapsed) g + circle + ChromeLayout.GAP else g, morph, label = "mini-left")
            val miniRight by animateFloatAsState(
                when {
                    !collapsed -> w - g
                    searchCircle -> w - g - circle - ChromeLayout.GAP
                    else -> w - g
                },
                morph,
                label = "mini-right",
            )
            MiniPlayer(
                state = mini,
                compact = collapsed,
                onOpen = onMiniOpen,
                onToggleLike = onMiniToggleLike,
                onTogglePlay = onMiniTogglePlay,
                onGesture = onMiniGesture,
                neighbor = onMiniNeighbor,
                modifier = Modifier
                    .placed(
                        cx = (miniLeft + miniRight) / 2,
                        cy = lerp(ChromeLayout.MINI_HEIGHT / 2, rowY, collapse),
                        width = miniRight - miniLeft,
                        height = lerp(ChromeLayout.MINI_HEIGHT, circle, collapse),
                    )
                    // подсказка первого запуска «Плеер» (как `.onboardingTip("player")` на iPhone)
                    .onboardingTip("player")
                    .zIndex(3f),
            )
        }
    }
}

/** Both collapsed circles and expanded tab bar use the same material as the mini player. */
@Composable
private fun BarSurface(modifier: Modifier, shape: Shape = RoundedCornerShape(50), adapted: Boolean) {
    Box(
        modifier
            .shadow(ShadowElevation, shape, ambientColor = Color.Black.copy(SHADOW_ALPHA), spotColor = Color.Black.copy(SHADOW_ALPHA))
            .playerSurface(PlayerSurfaceRole.Mini, shape, themeFill = !adapted)
            .border(1.dp, Theme.line, shape),
    )
}

/** Значок вкладки: выбранная — заливка цветом текста, остальные — контур приглушённо. */
@Composable
private fun TabButton(
    tab: Tab,
    selected: Boolean,
    visible: Boolean,
    tipActive: Boolean,
    showTitle: Boolean,
    centerX: Float,
    width: Float,
    centerY: Float,
    height: Float,
    onClick: () -> Unit,
) {
    val morph = if (LocalMobileLook.current.flag(MobileLook.MOTION)) MorphSpec else snap<Float>()
    val x by animateFloatAsState(centerX, morph, label = "tab-x")
    val wide by animateFloatAsState(width, morph, label = "tab-width")
    val shown by animateFloatAsState(if (visible) 1f else 0f, morph, label = "tab-visible")
    val title = tab.title
    Box(
        Modifier
            .placed(x, centerY, wide, height)
            // подсказка первого запуска: значок виден (не спрятан в круг свёрнутой панели) и открыт не вложенный экран
            .onboardingTip(tab.tipId, active = visible && tipActive)
            .zIndex(if (selected) 2f else 1f)
            .graphicsLayer {
                alpha = shown
                scaleX = lerp(HIDDEN_ICON_SCALE, 1f, shown) * (if (selected) SELECTED_ICON_SCALE else 1f)
                scaleY = scaleX
            }
            .then(
                if (visible) Modifier
                    .semantics { contentDescription = title; this.selected = selected }
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        role = Role.Tab,
                        onClick = onClick,
                    )
                else Modifier.clearAndSetSemantics { hideFromAccessibility() },
            ),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(
            painter = painterResource(if (selected) tab.iconFill else tab.icon),
            contentDescription = null,
            tint = if (selected) Theme.text else Theme.textSecondary,
            modifier = Modifier.size(if (showTitle) 21.dp else ICON_SIDE.dp),
        )
        if (showTitle) Text(title, fontSize = 10.sp, lineHeight = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            color = if (selected) Theme.text else Theme.textSecondary, modifier = Modifier.clearAndSetSemantics { })
        }
    }
}

private fun tabShape(style: String, height: Float, collapse: Float): Shape {
    val r = height / 2
    val top = lerp(if (style == "standard") 0f else r, r, collapse).dp
    val bottom = lerp(if (style == "standard" || style == "rounded") 0f else r, r, collapse).dp
    return RoundedCornerShape(topStart = top, topEnd = top, bottomStart = bottom, bottomEnd = bottom)
}

/** Тот же материал, ширина, углы и набор вкладок без второго интерактивного меню. */
@Composable
internal fun TabStylePreview() {
    val look = LocalMobileLook.current
    val style = look.text(MobileLook.TAB)
    val titles = style == "standard" || style == "rounded"
    BoxWithConstraints(Modifier.fillMaxWidth().padding(16.dp).height(92.dp)
        .background(Theme.surface0, RoundedCornerShape(18.dp)).clearAndSetSemantics { hideFromAccessibility() },
        contentAlignment = Alignment.BottomCenter) {
        val width = MobileLook.width(style, maxWidth.value * 2, ChromeLayout.EDGE, Tab.entries.size) / 2
        val height = ChromeLayout.BAR_HEIGHT / 2
        Box(Modifier.padding(bottom = if (titles) 0.dp else 8.dp).width(width.dp).height(height.dp)) {
            BarSurface(Modifier.fillMaxSize(), tabShape(style, height, 0f), look.flag(MobileLook.ADAPT))
            Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                for (tab in Tab.entries) {
                    val active = tab == Tab.home
                    Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(painterResource(if (active) tab.iconFill else tab.icon), null,
                            tint = if (active) Theme.text else Theme.textSecondary, modifier = Modifier.size(14.dp))
                        if (titles) Box(Modifier.padding(top = 2.dp).size(18.dp, 3.dp)
                            .background(Theme.textSecondary, RoundedCornerShape(50)))
                    }
                }
            }
        }
    }
}
