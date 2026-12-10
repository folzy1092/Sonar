package com.folzy.sonar.features.onboarding

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.node.GlobalPositionAwareModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.ObserverModifierNode
import androidx.compose.ui.node.observeReads
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.unit.toSize

// Рамки элементов, у которых есть подсказка (`OnboardingCore.tipIds`), в координатах окна: id → рамка. На iPhone это
// `TipFrames` и `.onboardingTip(...)` (`OnboardingTips.swift`). Элемент кладёт рамку через `Modifier.onboardingTip(id)`, слой
// подсказок (`OnboardingTips`) читает [TipFrames.frames]. Как и на iPhone, рамки пишутся только пока идут подсказки
// ([TipFrames.record], его включает корень на шаге «подсказки»): иначе каждая раскладка вкладки и мини-плеера дёргала бы реестр
// впустую. Включили — элементы, уже стоящие на экране, кладут свои рамки сразу.

/** Реестр рамок. Читать и писать — с главного потока (композиция и раскладка). */
object TipFrames {
    private val entries = mutableStateMapOf<String, Rect>()

    /** Кто положил рамку под этим id: убирает её только он (при переходе два экрана могут на миг нести один id). */
    private val owners = HashMap<String, Any>()

    /** Рамки видимых элементов; чтение внутри композиции подписывает её на изменения. */
    val frames: Map<String, Rect> get() = entries

    private var recording by mutableStateOf(false)

    /** Идут подсказки: рамки пишутся. Выключили — реестр пустеет (элементы сами снимают свои рамки). */
    fun record(on: Boolean) {
        recording = on
    }

    /** Читают узлы через `observeReads`: перемена будит их, и они кладут или снимают рамки. */
    internal val isRecording: Boolean get() = recording

    fun set(id: String, owner: Any, frame: Rect) {
        owners[id] = owner
        if (entries[id] != frame) entries[id] = frame
    }

    fun remove(id: String, owner: Any) {
        if (owners[id] !== owner) return
        owners.remove(id)
        entries.remove(id)
    }

    /** Сброс — для тестов. */
    internal fun clear() {
        owners.clear()
        entries.clear()
        recording = false
    }
}

/**
 * Отметить элемент, на который есть подсказка (`OnboardingCore.tipIds`). [active] `false` — элемента на экране сейчас нет
 * (сжат в круг, под другой вкладкой), хотя в иерархии он остался: тогда подсказка на него пропускается. Элемент, обрезанный
 * родителем (список прокручен), тоже не отдаёт рамку. Пока подсказки не идут ([TipFrames.record]), рамка не пишется.
 */
fun Modifier.onboardingTip(id: String?, active: Boolean = true): Modifier = this then TipFrameElement(id, active)

private data class TipFrameElement(val id: String?, val active: Boolean) : ModifierNodeElement<TipFrameNode>() {
    override fun create() = TipFrameNode(id, active)

    override fun update(node: TipFrameNode) = node.refresh(id, active)

    override fun InspectorInfo.inspectableProperties() {
        name = "onboardingTip"
        properties["id"] = id
        properties["active"] = active
    }
}

private class TipFrameNode(private var id: String?, private var active: Boolean) : Modifier.Node(), GlobalPositionAwareModifierNode, ObserverModifierNode {
    private var coordinates: LayoutCoordinates? = null

    /** Под каким id рамка сейчас лежит в реестре. */
    private var published: String? = null

    override fun onGloballyPositioned(coordinates: LayoutCoordinates) {
        this.coordinates = coordinates
        publish()
    }

    fun refresh(newId: String?, newActive: Boolean) {
        id = newId
        active = newActive
        publish()
    }

    override fun onDetach() {
        retract()
        coordinates = null
    }

    /** Включили или выключили запись рамок. */
    override fun onObservedReadsChanged() = publish()

    private fun publish() {
        val key = id
        var recording = false
        observeReads { recording = TipFrames.isRecording }
        val laidOut = coordinates?.takeIf { it.isAttached }
        if (key == null || !recording || !active || laidOut == null) return retract()
        val full = Rect(laidOut.positionInWindow(), laidOut.size.toSize())
        if (!TipLayout.isUnclipped(full, laidOut.boundsInWindow())) return retract()
        if (published != null && published != key) retract()
        TipFrames.set(key, this, full)
        published = key
    }

    private fun retract() {
        published?.let { TipFrames.remove(it, this) }
        published = null
    }
}
