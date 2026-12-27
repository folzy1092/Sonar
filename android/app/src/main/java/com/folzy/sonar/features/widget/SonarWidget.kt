package com.folzy.sonar.features.widget

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import androidx.annotation.DrawableRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import androidx.glance.ColorFilter
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.action.Action
import androidx.glance.action.actionParametersOf
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.appWidgetBackground
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.ContentScale
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxHeight
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import com.folzy.sonar.SonarActivity
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.i18n.I18n
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.features.shortcuts.PlayTarget
import com.folzy.sonar.ui.components.CoverLoader
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.IconSize
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.ThemeTokens
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// Виджет «Домой»: что играет (обложка, название, исполнитель) с кнопками ⏮ ⏯ ⏭ и три кнопки запуска — Любимые, Sonar Mix,
// Капсула дня (`sonar://play/…`, `features/shortcuts/PlayLink.kt`). Ничего не играет — знак Sonar вместо обложки. Касание
// мимо кнопок открывает приложение. Всегда тёмный и чёрно-белый, как знак (brand/README.md) — тема приложения виджету не
// видна. На iPhone виджет статичный (без App Groups он не видит данных): три кнопки запуска; «сейчас играет» — отличие Android.

/** Сторона обложки, которую просим у Coil: виджет показывает её в ~Ctl.l, запас на плотные экраны. */
private const val COVER_PX = 256

/** Скругление обложки и кнопок внутри виджета. */
private val INNER_RADIUS = 12.dp

class SonarWidget : GlanceAppWidget() {
    override suspend fun provideGlance(context: Context, id: GlanceId) {
        // язык ставит окно при создании; виджет мог обновиться без окна — свои словари
        I18n.ensureInstalled(context.assets)
        provideContent {
            // Сессия Glance живёт до ~45 с после последнего обновления и не пересоздаётся от `updateAll`, пока жива, поэтому
            // вид и обложка читаются здесь, внутри содержимого: сменился трек или пауза — перерисуется сама сессия.
            // Позиция и очередь вид не меняют (`distinctUntilChanged`), виджет не дёргается каждую секунду.
            val flow = remember { WidgetLaunch.frames(context) }
            val frame by flow.collectAsState(WidgetFrame(WidgetView(), WidgetLaunch.generation(context).value))
            val view = frame.view
            val coverUrl = view.coverUrl
            // Смена ключа у одного produceState перезапускает загрузку, оставляя старое значение.
            // Новый слот сразу рисует знак Sonar, пока другая обложка не готова.
            val cover by key(frame.ticket, view.accountGeneration, coverUrl) {
                produceState<Bitmap?>(initialValue = null) {
                    value = withContext(Dispatchers.IO) { coverUrl?.let { loadCover(context, it) } }
                }
            }
            WidgetBody(context, view, cover, frame.ticket)
        }
    }

    /** Обложка битмапом для RemoteViews: скачанная — из файла, остальные — через общий загрузчик (офлайн-сторож видит и их). */
    private suspend fun loadCover(context: Context, url: String): Bitmap? {
        val local = SonarApp.downloads.knownCover(url)
        val request = ImageRequest.Builder(context).data(local ?: url).size(COVER_PX).allowHardware(false).build()
        return (CoverLoader.get(context).execute(request) as? SuccessResult)?.image?.toBitmap()
    }
}

private fun openApp(context: Context): Action = actionStartActivity(Intent(context, SonarActivity::class.java))

private fun launch(context: Context, target: PlayTarget, generation: String): Action {
    val uri = target.uri.toUri().buildUpon().appendQueryParameter(WidgetLaunch.PARAMETER, generation).build()
    return actionStartActivity(Intent(Intent.ACTION_VIEW, uri).setClass(context, SonarActivity::class.java))
}

@DrawableRes
private fun glyph(target: PlayTarget): Int = when (target) {
    PlayTarget.Liked -> R.drawable.ic_heart_fill
    PlayTarget.Wave -> R.drawable.ic_wave_fill
    PlayTarget.Capsule -> R.drawable.ic_sparkles_fill
}

private val tokens get() = ThemeTokens.dark

@Composable
private fun WidgetBody(context: Context, view: WidgetView, cover: Bitmap?, generation: String) {
    Column(
        modifier = GlanceModifier
            .fillMaxSize()
            .appWidgetBackground()
            .background(ColorProvider(tokens.bg))
            .cornerRadius(Theme.cardRadius)
            .padding(Sp.s3)
            .clickable(openApp(context)),
    ) {
        NowPlaying(view, cover, generation, modifier = GlanceModifier.fillMaxWidth().defaultWeight())
        Spacer(GlanceModifier.height(Sp.s2))
        LaunchButtons(context, generation)
    }
}

/** Верхняя строка: обложка (или знак) · название и исполнитель · ⏮ ⏯ ⏭. */
@Composable
private fun NowPlaying(view: WidgetView, cover: Bitmap?, generation: String, modifier: GlanceModifier) {
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
        val coverModifier = GlanceModifier.size(Ctl.l).cornerRadius(INNER_RADIUS)
        if (cover != null) {
            Image(ImageProvider(cover), contentDescription = null, modifier = coverModifier, contentScale = ContentScale.Crop)
        } else {
            Box(coverModifier.background(ColorProvider(tokens.s2)), contentAlignment = Alignment.Center) {
                Image(
                    ImageProvider(R.drawable.ic_logo_fill),
                    contentDescription = null,
                    modifier = GlanceModifier.size(IconSize.l),
                    colorFilter = ColorFilter.tint(ColorProvider(tokens.text)),
                )
            }
        }
        Spacer(GlanceModifier.width(Sp.s3))
        Column(modifier = GlanceModifier.defaultWeight()) {
            Text(
                text = view.title ?: "Sonar",
                maxLines = 1,
                style = TextStyle(color = ColorProvider(tokens.text), fontSize = TypeScale.body.size.sp, fontWeight = FontWeight.Medium),
            )
            if (view.artist.isNotBlank()) {
                Text(
                    text = view.artist,
                    maxLines = 1,
                    style = TextStyle(color = ColorProvider(tokens.t2), fontSize = TypeScale.small.size.sp),
                )
            }
        }
        if (view.hasControls) Controls(view, generation)
    }
}

@Composable
private fun Controls(view: WidgetView, generation: String) {
    val ticket = actionParametersOf(widgetActionKey to view.actionKey, widgetGenerationKey to generation)
    Row(verticalAlignment = Alignment.CenterVertically) {
        ControlButton(R.drawable.ic_prev_fill, t("Назад"), actionRunCallback<PreviousAction>(ticket))
        ControlButton(
            if (view.isPlaying) R.drawable.ic_pause_fill else R.drawable.ic_play_fill,
            if (view.isPlaying) t("Пауза") else t("Продолжить"),
            actionRunCallback<ToggleAction>(ticket),
        )
        ControlButton(R.drawable.ic_next_fill, t("Следующий трек"), actionRunCallback<NextAction>(ticket))
    }
}

@Composable
private fun ControlButton(@DrawableRes icon: Int, description: String, action: Action) {
    Box(GlanceModifier.size(Ctl.m).clickable(action), contentAlignment = Alignment.Center) {
        Image(
            ImageProvider(icon),
            contentDescription = description,
            modifier = GlanceModifier.size(IconSize.l),
            colorFilter = ColorFilter.tint(ColorProvider(tokens.text)),
        )
    }
}

/** Нижняя строка: три кнопки запуска, как три кнопки среднего виджета iPhone. */
@Composable
private fun LaunchButtons(context: Context, generation: String) {
    Row(modifier = GlanceModifier.fillMaxWidth().height(Ctl.l)) {
        WidgetView.launchButtons.forEachIndexed { index, target ->
            if (index > 0) Spacer(GlanceModifier.width(Sp.s2))
            Row(
                modifier = GlanceModifier
                    .defaultWeight()
                    .fillMaxHeight()
                    .background(ColorProvider(if (target == PlayTarget.Wave) tokens.s3 else tokens.s2))
                    .cornerRadius(INNER_RADIUS)
                    .clickable(launch(context, target, generation)),
                verticalAlignment = Alignment.CenterVertically,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Image(
                    ImageProvider(glyph(target)),
                    contentDescription = null,
                    modifier = GlanceModifier.size(IconSize.m),
                    colorFilter = ColorFilter.tint(ColorProvider(tokens.text)),
                )
                Spacer(GlanceModifier.width(Sp.s1))
                Text(
                    text = t(target.titleKey),
                    maxLines = 1,
                    style = TextStyle(color = ColorProvider(tokens.text), fontSize = TypeScale.meta.size.sp, fontWeight = FontWeight.Medium),
                )
            }
        }
    }
}
