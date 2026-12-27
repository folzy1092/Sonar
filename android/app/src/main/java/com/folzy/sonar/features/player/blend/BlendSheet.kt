package com.folzy.sonar.features.player.blend

import com.folzy.sonar.playback.blend.SetPair
import com.folzy.sonar.playback.blend.PlainReason
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.findViewTreeLifecycleOwner
import com.folzy.sonar.core.blend.BlendNext
import com.folzy.sonar.core.blend.TransitionPlan
import com.folzy.sonar.playback.blend.ClipComparison
import com.folzy.sonar.playback.blend.ClipOutput
import com.folzy.sonar.playback.blend.TransitionClip
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.flow.map
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.scale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.app.RemoteGraph
import com.folzy.sonar.core.rooms.RoomContext
import com.folzy.sonar.core.account.SonarDeep
import com.folzy.sonar.core.blend.BlendAnalysisState
import com.folzy.sonar.core.blend.BlendTiming
import com.folzy.sonar.core.blend.BlendPrefs
import com.folzy.sonar.core.blend.BlendView
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.features.player.PlayerAudioSheet
import com.folzy.sonar.features.player.DrumRuler
import com.folzy.sonar.playback.PlaybackCommands
import com.folzy.sonar.playback.PlaybackService
import com.folzy.sonar.playback.PlaybackState
import com.folzy.sonar.playback.blend.ClipPermit
import com.folzy.sonar.playback.blend.ClipEdit
import com.folzy.sonar.playback.blend.ClipRecipe
import com.folzy.sonar.playback.privateListening
import com.folzy.sonar.playback.PlayerController
import com.folzy.sonar.playback.RepeatMode
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

// Лист «Сведение» у полноэкранного плеера (docs/BLEND.md §10.1) — порт `ios/Sonar/Features/Player/BlendSheet.swift` ↔
// ПК `BlendButton.svelte` / `BlendRate.svelte` / `BlendDebug.svelte`: включить, оценить прошлый переход, «Следующий
// переход», вид, длина, срез, тональность, сет и отладка для Dev. **Менять во всех местах.** Что показать в карточке —
// `BlendView.card`, строки — `BlendScreensLogic` (те же русские ключи `t()`, что на iPhone и ПК).
// Не перенесено: «Отправить журнал сведения» (журнал приложения на Android пока нигде не отправляется) и подсказка про
// потоки HLS (признака `isHLS` у плеера нет).

private const val CUT_RULER_HEIGHT_DP = 50
private const val RATE_BUTTON_DP = 40
private const val RATE_ICON_DP = 18
private const val RATE_ALPHA = 0.08f
private const val DISABLED_ALPHA = 0.4f
private const val CUT_MEDIUM = 5
private const val CUT_MAJOR = 15
private const val FLIP = -1f

@Composable
fun BlendSheet(player: PlayerController, onDismiss: () -> Unit) {
    PlayerAudioSheet(onDismiss) {
        BlendSheetContent(player)
    }
}

@Composable
internal fun BlendSheetContent(player: PlayerController) {
    val (prefs, editor) = rememberBlendPrefs()
    val playback by player.state.collectAsState()
    val party by SonarApp.blendParty.title.collectAsState()
    // сет идёт, пока контекст плеера — его название (`BlendPartyStore.isActive`)
    val partyActive = BlendScreensLogic.isOn(false, party, playback.context)
    val account by SonarApp.account.state.collectAsState()
    // замок Sonar Deep: настройка цела, но не звучит — тумблер выглядит выключенным, под ним причина
    val deepUser = rememberBlendDeepUser()
    val locked = BlendDeepLock.locked(deepUser)
    val on = BlendScreensLogic.shownOn(BlendScreensLogic.isOn(prefs.enabled, party, playback.context), locked)
    val rating by player.blendRating.collectAsState()
    val isDev = remember(account) { SonarDeep.mineReal(SonarApp.account.user).tier == SonarDeep.Tier.Dev }
    // пульт ПК включён: звук и переходы на ПК, команды сведения телефон не выполняет (`PlaybackCommands.postBlend`)
    val remote by remember { RemoteGraph.controller.ui.map { it.isActive } }.collectAsState(false)

    Column(
        Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding().padding(start = Sp.s4, end = Sp.s4, bottom = Sp.s5),
        verticalArrangement = Arrangement.spacedBy(Sp.s4),
    ) {
        BlendCard {
            BlendToggle(
                title = t("Сведение"),
                subtitle = if (locked) BlendDeepLock.hint(deepUser) else t("Переход по долям, как у диджея, вместо кроссфейда"),
                checked = on,
                onChange = { value ->
                    // замок закрыт — `setEnabled` включить не даст и покажет причину; выключить настройку можно всегда
                    editor.setEnabled(value)
                    if (BlendScreensLogic.endsPartyWhenOff(value, partyActive)) player.endBlendParty()
                },
            )
        }
        if (remote) Text(t("Играет ПК: переходами управляет он"), style = TypeScale.small.style(), color = Theme.textSecondary)
        if (rating.ask != null) RateRow(rating, player, remote)
        var showPairs by remember { mutableStateOf(false) }
        val inRoom = RoomContext.isRoom(playback.context)
        LaunchedEffect(inRoom, remote) { if (inRoom || remote) showPairs = false }
        if (on && !showPairs && !inRoom) NextCard(player, isDev && prefs.debug, remote)
        if (!remote && !inRoom) SetMapButton(showPairs, !locked, { showPairs = it })
        OptionsCard(prefs, editor)
        PartyButton(player, partyActive, remote)
        if (on && isDev && prefs.debug) DebugCard(player)
    }
}

// MARK: - Оценка прошлого перехода

@Composable
private fun RateRow(view: com.folzy.sonar.core.blend.BlendRatingView, player: PlayerController, remote: Boolean) {
    val row = BlendScreensLogic.rateRow(view) ?: return
    BlendCard {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.s3), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(t("Как прошлый переход?"), style = TypeScale.body.style(FontWeight.Medium), color = Theme.text)
                Text(row.kindName, style = TypeScale.meta.style(), color = Theme.textSecondary)
            }
            RateButton(score = 1, chosen = row.chosen == 1, answered = row.chosen != null, locked = remote, player = player)
            RateButton(score = -1, chosen = row.chosen == -1, answered = row.chosen != null, locked = remote, player = player)
        }
    }
}

@Composable
private fun RateButton(score: Int, chosen: Boolean, answered: Boolean, locked: Boolean, player: PlayerController) {
    // значка «нравится» нет — тот же палец, перевёрнутый вверх
    Box(
        Modifier
            .size(RATE_BUTTON_DP.dp)
            .alpha(if ((answered && !chosen) || locked) DISABLED_ALPHA else 1f)
            .pressable(scale = 0.88f, enabled = !answered && !locked, onClick = { player.rateBlend(score) })
            .background(Theme.text.copy(alpha = RATE_ALPHA), CircleShape)
            .semantics { contentDescription = BlendScreensLogic.rateDescription(score) },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painterResource(if (chosen) R.drawable.ic_dislike_fill else R.drawable.ic_dislike),
            contentDescription = null,
            tint = if (chosen) Theme.accent else Theme.text,
            modifier = Modifier.size(RATE_ICON_DP.dp).scale(scaleX = 1f, scaleY = if (score > 0) FLIP else 1f),
        )
    }
}

// MARK: - Следующий переход

@Composable
private fun NextCard(player: PlayerController, showDev: Boolean, remote: Boolean) {
    val playback by player.state.collectAsState()
    val blend by player.blend.collectAsState()
    val sound by player.sound.collectAsState()
    // анализ играющего и следующего мог дойти — перечитать
    val tick by SonarApp.blend.tick.collectAsState()
    val hub = SonarApp.blend
    val current = playback.current
    val next = playback.upcoming.firstOrNull()
    val a = current?.ref
    val b = next?.ref
    val plain = blend.plainReason(a, b)
    val card = remember(blend, playback.repeat, a, b, sound.rate, tick) {
        BlendView.card(
            BlendView.CardInput(
                on = true,
                repeatOne = playback.repeat == RepeatMode.One,
                a = a,
                b = b,
                stateA = a?.let(hub::state) ?: BlendAnalysisState.NONE,
                stateB = b?.let(hub::state) ?: BlendAnalysisState.NONE,
                failed = a != null && b != null && (blend.failed || plain != null),
                next = blend.next,
                anA = a?.let(hub::peek),
                anB = b?.let(hub::peek),
                rateA = sound.rate,
            ),
        )
    }
    val buttons = BlendScreensLogic.cardButtons(card, planned = blend.next != null, running = blend.active)
    BlendCard {
        BlendLabel(t("Следующий переход"))
        if (card is BlendView.Card.Plan) {
            PlanLines(BlendScreensLogic.planLines(card.card, current?.title.orEmpty(), next?.title.orEmpty()))
        } else {
            val line = when (plain.takeIf { card == BlendView.Card.NoPlan }) {
                PlainReason.Pause -> t("Сохраняем паузу в конце трека. Переход без наложения.")
                PlainReason.Output -> t("Следующий трек не удалось подготовить для сведения. Переход без наложения.")
                null -> BlendScreensLogic.stateLine(card)
            }
            line?.let { Text(it, style = TypeScale.body.style(FontWeight.Medium), color = Theme.text) }
            if (buttons.retry) FailureLines(listOfNotNull(a, b), showDev)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
            if (buttons.retry) {
                BlendPill(t("Повторить"), selected = false, modifier = Modifier.weight(1f)) { retryAnalysis(listOfNotNull(a, b)) }
            } else {
                BlendPill(t("Другой момент"), selected = false, enabled = buttons.canSwap && !remote, modifier = Modifier.weight(1f)) { player.blendAnother() }
            }
            BlendPill(t("К переходу"), selected = false, enabled = buttons.canPreview && !remote, modifier = Modifier.weight(1f)) { player.blendPreview() }
        }
        val suggestion = blend.next
        if (suggestion != null && !remote && !blend.active && suggestion.from == a && suggestion.to == b) {
            val alternate = blend.alternate
            ClipControls(suggestion, alternate, playback) {
                val current = player.blend.value
                !current.active && current.next == suggestion && current.alternate == alternate
            }
        }
    }
}

@Composable
internal fun ClipControls(
    next: BlendNext, alternate: TransitionPlan?, snapshot: PlaybackState,
    replay: SetPair? = null, allowed: () -> Boolean,
) {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalView.current.findViewTreeLifecycleOwner()?.lifecycle
    val owner = SonarApp.account.ownerGeneration.collectAsState().value
    val epoch = snapshot.timelineEpoch
    val position = snapshot.positionMs
    val playing = snapshot.isPlaying || snapshot.isLoading
    val permit = remember(owner, snapshot.context, snapshot.accountGeneration, epoch,
        snapshot.queueLayoutEpoch, snapshot.pos, snapshot.current?.ref, position, playing) {
        ClipPermit(snapshot, owner)
    }
    fun permitted() = permit.allows(PlaybackService.state.value, SonarApp.account.ownerGeneration.value,
        PlaybackCommands.forwarder?.isActive == true)
    val a = replay?.from?.analysis ?: SonarApp.blend.peek(next.from)
    val b = replay?.to?.analysis ?: SonarApp.blend.peek(next.to)
    val app = context as SonarApp
    val user = SonarApp.account.user?.id
    val server = app.apiClient.currentBase()
    val privacy by privateListening.state.collectAsState()
    val privacyStamp = privacy
    fun current() = permitted() && allowed() && app.apiClient.currentBase() == server &&
        SonarApp.account.user?.id == user && privateListening.state.value == privacyStamp
    val source = remember(next, alternate, permit, user, server, privacyStamp, a, b, replay) { Any() }
    var available by remember(next, owner, user, server, a, b) { mutableStateOf<Boolean?>(null) }
    val draft = remember(source, available) {
        if (replay == null && a != null && b != null && available == true && current() &&
            next.from == a.ref && next.to == b.ref && snapshot.queue.getOrNull(snapshot.pos + 1)?.ref == b.ref)
            ClipEdit.create(next.plan, a, b)?.let(::ClipDraft) else null
    }
    val editing = draft?.expanded == true
    val binding = draft?.binding
    val marks = draft?.marks
    val edited = binding != null && marks != null && marks != binding.edit.original
    val other = if (editing) null else alternate
    val request = remember(source, draft, editing, binding, marks) { Any() }
    var selected by remember(request) { mutableStateOf(-1) }
    val requested = selected >= 0
    var output by remember(request) { mutableStateOf<ClipComparison?>(null) }
    var alternativeFailed by remember(request) { mutableStateOf(false) }
    var loading by remember(request) { mutableStateOf(false) }
    var failed by remember(request) { mutableStateOf(false) }
    LaunchedEffect(next, owner, user, server, a, b, requested) {
        if (requested) return@LaunchedEffect
        available = a != null && b != null && a.durationMs in 1.0..600000.0 && b.durationMs in 1.0..600000.0 &&
            withContext(Dispatchers.IO) { ClipOutput.file(context, next.from) != null && ClipOutput.file(context, next.to) != null }
    }
    DisposableEffect(lifecycle, request, requested) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_PAUSE) selected = -1 }
        lifecycle?.addObserver(observer)
        onDispose { lifecycle?.removeObserver(observer) }
    }
    LaunchedEffect(requested, request) {
        if (!requested || playing || a == null || b == null) return@LaunchedEffect
        failed = false
        loading = true
        try {
            if (!current() || (editing && binding == null)) return@LaunchedEffect
            binding?.verify(::current)
            val clip = if (replay == null) TransitionClip(next.plan, a, b)
                else TransitionClip(next.plan, a, b, replay.curves)
            val data = ClipOutput.render(clip, next.from, next.to, context)
            if (!current()) return@LaunchedEffect
            val second = if (edited) {
                ClipOutput.render(checkNotNull(binding).edit.renderPlan(checkNotNull(marks)), next.from, next.to, context)
            } else other?.takeUnless { alternativeFailed }?.let {
                try {
                    ClipOutput.render(TransitionClip(it, a, b), next.from, next.to, context)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    alternativeFailed = true
                    if (selected == 1) return@LaunchedEffect
                    null
                }
            }
            binding?.verify(::current)
            val comparison = withContext(Dispatchers.Default) { ClipComparison(data, second) }
            output = comparison
            comparison.selected.set(selected)
            loading = false
            if (!current()) return@LaunchedEffect
            if (selected >= 0 && lifecycle?.currentState == Lifecycle.State.RESUMED) {
                ClipOutput.play(context, comparison) { selected >= 0 && current() }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        } finally {
            loading = false
            output = null
            selected = -1
        }
    }
    val hint = when {
        playing && replay != null -> t("Поставь музыку на паузу, чтобы повторить переход.")
        playing -> t("Поставь плеер на паузу для сравнения.")
        available == null || loading -> t("Загрузка…")
        available != true && replay != null -> t("Для повтора нужны два доступных файла до 10 минут каждый.")
        available != true -> t("Для сравнения нужны два локальных файла до 10 минут каждый.")
        failed || (!editing && alternativeFailed) -> t("Не удалось подготовить фрагменты. Проверь длину и доступность файлов.")
        else -> t("12 с до перехода и 15 с после. Без коррекции высоты тона.")
    }
    Box(Modifier.fillMaxWidth()) {
        if (loading) {
            // Резервируем высоту того же пояснения даже при длинном переводе и крупном шрифте.
            Text(t("12 с до перехода и 15 с после. Без коррекции высоты тона."),
                style = TypeScale.small.style(), modifier = Modifier.alpha(0f).clearAndSetSemantics {})
        }
        Text(hint, style = TypeScale.small.style(), color = Theme.textSecondary)
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
        val count = if (edited || (other != null && !alternativeFailed)) 2 else 1
        repeat(count) { i ->
            val title = when {
                selected == i -> t("Остановить")
                replay != null -> t("Повторить переход")
                else -> t("Слушать")
            }
            val text = if (count == 1) title else (if (i == 0) "A" else "B") + " · " + title
            BlendPill(text, selected = selected == i, enabled = !playing && available == true && (!editing || binding != null),
                modifier = Modifier.weight(1f)) {
                selected = if (selected == i) -1 else i
                if (selected >= 0) output?.selected?.set(selected)
            }
        }
    }
    if (draft != null) {
        val address = remember(draft) { ClipRecipe.key(server, user, snapshot, next.from, next.to) }
        ClipEditor(draft, app, address, !privacy.active, ::current) {
            selected = -1
            failed = false
        }
    }
}

@Composable
private fun PlanLines(lines: BlendScreensLogic.PlanLines) {
    Text(lines.head, style = TypeScale.body.style(FontWeight.SemiBold), color = Theme.text)
    Text(lines.route, style = TypeScale.small.style(), color = Theme.textSecondary)
    for (line in lines.detail) Text(line, style = TypeScale.small.style(mono = true), color = Theme.textSecondary)
}

/** Почему нет анализа — человеческими словами; Dev видит и саму ошибку. */
@Composable
private fun FailureLines(refs: List<String>, showDev: Boolean) {
    val hub = SonarApp.blend
    val failures = BlendScreensLogic.failures(refs.map(hub::failure))
    Column(verticalArrangement = Arrangement.spacedBy(Sp.s1)) {
        for (failure in failures) {
            Text(failure.text, style = TypeScale.small.style(), color = Theme.textSecondary)
            if (showDev) Text(failure.raw, style = TypeScale.meta.style(mono = true), color = Theme.textSecondary)
        }
    }
}

/** Забыть сбои и посчитать играющий и следующий заново (сеть вернулась, сервис ожил). */
private fun retryAnalysis(refs: List<String>) {
    SonarApp.blend.forgetFailures()
    for (ref in refs) SonarApp.blend.request(ref)
}

// MARK: - Вид, длина, срез, тональность

@Composable
private fun OptionsCard(prefs: BlendPrefsSnapshot, editor: BlendPrefsEditor) {
    val current = prefs.settings
    // «Можно срезать» под пальцем — пока тянешь, настройка не пишется (запишется при отпускании)
    var cutDrag by remember { mutableStateOf<Double?>(null) }
    BlendCard {
        BlendLabel(t("Сведение::Вид"))
        BlendChoices(BlendPrefs.types, BlendScreensLogic::kindName, { it == current.type }) { editor.setType(it.raw) }
        Text(BlendScreensLogic.kindAbout(current.type), style = TypeScale.small.style(), color = Theme.textSecondary)
        BlendLabel(t("Длина"))
        BlendChoices(BlendPrefs.lengths, BlendScreensLogic::lengthName, { it == current.lengthSec }) { editor.setLength(it.toInt()) }
        BlendLabel(t("Момент перехода"))
        val timing = current.timing
        val mode = when (timing) {
            BlendTiming.Auto -> "auto"
            BlendTiming.CutLimit -> "cutLimit"
            is BlendTiming.StartBefore -> "startBefore"
        }
        val modes = listOf("auto" to "Авто", "startBefore" to "Начать за…", "cutLimit" to "Пропустить до…")
        BlendChoices(modes, { t(it.second) }, { it.first == mode }) {
            cutDrag = null
            editor.setTiming(it.first)
        }
        if (timing is BlendTiming.StartBefore) {
            CutRuler(timing.seconds, cutDrag ?: timing.seconds, { cutDrag = it }, { editor.setStart(it.toInt()) }, manual = true)
        } else if (timing == BlendTiming.CutLimit) {
            CutRuler(current.cutSec, cutDrag ?: current.cutSec, { cutDrag = it }, { editor.setCut(it.toInt()) })
        }
        HorizontalDivider(color = Theme.line)
        BlendToggle(
            title = t("Подгонять тональность"),
            subtitle = t("Сдвигает тон следующего трека на время перехода, если тональности не дружат"),
            checked = current.keyShift,
            onChange = editor::setKeyShift,
        )
    }
}

@Composable
private fun CutRuler(stored: Double, shown: Double, onPreview: (Double?) -> Unit, onChange: (Double) -> Unit, manual: Boolean = false) {
    val label = BlendScreensLogic.cutLabel(shown)
    val caption = t(if (manual) "Начать за {n} с до конца" else "Можно пропустить до {n} с", mapOf("n" to shown.toInt().toString()))
    Column(verticalArrangement = Arrangement.spacedBy(Sp.s1)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            BlendLabel(caption, Modifier.weight(1f))
            Text(
                label.text,
                style = TypeScale.small.style(FontWeight.SemiBold, mono = true),
                color = if (label.recommended) Theme.accent else Theme.text,
            )
        }
        // шаг 1 с, деление каждые 5, подпись каждые 15; двойной тап — рекомендуемые 16 с
        DrumRuler(
            value = stored,
            range = (if (manual) 1.0 else 0.0)..BlendPrefs.CUT_MAX_SEC,
            step = 1.0,
            description = caption,
            medium = CUT_MEDIUM,
            major = CUT_MAJOR,
            label = { it.toInt().toString() },
            reset = BlendPrefs.CUT_RECOMMENDED_SEC,
            height = CUT_RULER_HEIGHT_DP.dp,
            onPreview = onPreview,
            onChange = onChange,
        )
    }
}

// MARK: - Сет

@Composable
private fun PartyButton(player: PlayerController, active: Boolean, remote: Boolean) {
    val playback = player.state.collectAsState().value
    if (RoomContext.isRoom(playback.context) || playback.isRecap) return
    val button = BlendScreensLogic.partyButton(active, playback.queue.size, playback.context)
    val enabled = button.enabled && !remote
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .alpha(if (enabled) 1f else DISABLED_ALPHA)
            .pressable(scale = 0.96f, enabled = enabled, onClick = {
                if (button.active) player.endBlendParty() else player.startBlendParty(playback, button.startName)
            })
            .background(if (button.active) Theme.text else Theme.text.copy(alpha = RATE_ALPHA), CircleShape),
        horizontalArrangement = Arrangement.spacedBy(Sp.s2, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val tint = if (button.active) Theme.accentInk else Theme.text
        Icon(painterResource(R.drawable.ic_crossfade), contentDescription = null, tint = tint, modifier = Modifier.size(18.dp))
        Text(button.title, style = TypeScale.body.style(FontWeight.SemiBold), color = tint)
    }
}

// MARK: - Отладка (Dev)

@Composable
private fun DebugCard(player: PlayerController) {
    val playback by player.state.collectAsState()
    val blend by player.blend.collectAsState()
    val hub = SonarApp.blend
    val tick by hub.tick.collectAsState()
    val stats = remember(tick) { hub.stats() }
    BlendCard {
        BlendLabel(t("Отладочная панель"))
        playback.current?.let { track -> DebugRow(t("Отладка::сейчас"), remember(track, tick) { trackLine(track, hub) }) }
        playback.upcoming.firstOrNull()?.let { track -> DebugRow(t("Отладка::следующий"), remember(track, tick) { trackLine(track, hub) }) }
        DebugRow(t("Отладка::переход"), BlendScreensLogic.phaseLine(blend.phase, blend.phaseErrMs))
        DebugRow(t("Отладка::память"), BlendScreensLogic.statsLine(stats.ready, stats.waiting, stats.running, stats.failed, stats.computed))
        blend.next?.let { DebugRow(t("Отладка::план"), BlendScreensLogic.planLine(it)) }
    }
}

/** Строка трека в отладке; перечитывается, когда хаб сообщил об изменении (`tick` — ключ `remember` у вызывающего). */
private fun trackLine(track: Track, hub: com.folzy.sonar.playback.blend.BlendAnalysisHub): String =
    BlendScreensLogic.trackLine(track, hub.peek(track.ref), hub.state(track.ref), hub.failure(track.ref))

@Composable
private fun DebugRow(title: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(title, style = TypeScale.meta.style(FontWeight.SemiBold), color = Theme.textSecondary)
        Text(value, style = TypeScale.meta.style(mono = true), color = Theme.text)
    }
}
