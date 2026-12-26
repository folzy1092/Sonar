package com.folzy.sonar.features.library

import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.importer.ImportPage
import com.folzy.sonar.core.importer.reportCsv
import com.folzy.sonar.ui.components.CircleButton
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private object CreateReport : ActivityResultContracts.CreateDocument("text/csv") {
    override fun createIntent(context: Context, input: String): Intent =
        super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
}

/** Системный диалог возвращает место записи. Снимок берём у сеанса, открывшего диалог. */
@Composable
internal fun rememberReportExport(session: ImportSession): () -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    fun notice(ok: Boolean) {
        Toast.makeText(context, if (ok) t("Сохранено") else t("Не удалось сохранить файл"), Toast.LENGTH_SHORT).show()
    }
    val launcher = rememberLauncherForActivityResult(CreateReport) { uri ->
        val state = session.takeReport()
        if (uri == null) return@rememberLauncherForActivityResult
        if (state == null) {
            if (session.isCurrent()) notice(false)
            return@rememberLauncherForActivityResult
        }
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = state.reportCsv().toByteArray(Charsets.UTF_8)
                    if (!session.isCurrent()) return@runCatching false
                    val output = context.contentResolver.openOutputStream(uri, "wt") ?: return@runCatching false
                    output.use { it.write(bytes) }
                    true
                }.getOrDefault(false)
            }
            if (session.isCurrent()) notice(saved)
        }
    }
    return {
        if (session.requestReport()) {
            try {
                launcher.launch("sonar-import.csv")
            } catch (_: android.content.ActivityNotFoundException) {
                session.takeReport()
                notice(false)
            }
        }
    }
}

@Composable
internal fun ImportReportActions(
    canResume: Boolean,
    canRetry: Boolean,
    retryError: String?,
    offline: Boolean,
    onResume: () -> Unit,
    onRetry: () -> Unit,
    onExport: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxWidth().padding(top = Sp.s2)) {
        if (canResume || canRetry) {
            if (offline) {
                Text(t("Выйди из офлайна, чтобы продолжить поиск."), style = TypeScale.small.style(), color = Theme.textSecondary)
            } else {
                if (retryError != null) Text(retryError, style = TypeScale.small.style(), color = Theme.danger)
                if (canResume) ReportAction(t("Продолжить"), R.drawable.ic_play, onResume)
                if (canRetry) ReportAction(t("Повторить для ненайденных"), R.drawable.ic_search, onRetry)
            }
        }
        ReportAction(t("Отчёт без личных данных (CSV)"), R.drawable.ic_download, onExport)
    }
}

@Composable
private fun ReportAction(text: String, icon: Int, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().pressable(onClick = onClick).heightIn(min = 48.dp).padding(vertical = Sp.s2),
        horizontalArrangement = Arrangement.spacedBy(Sp.s3),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(icon), contentDescription = null, tint = Theme.textSecondary, modifier = Modifier.size(20.dp))
        Text(text, style = TypeScale.small.style(FontWeight.SemiBold), color = Theme.text)
    }
}

@Composable
internal fun ImportPageControls(page: ImportPage, show: (Int) -> Unit, modifier: Modifier = Modifier) {
    if (page.total <= ImportPage.SIZE) return
    val back = page.start > 0
    val next = page.end < page.total
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        CircleButton(R.drawable.ic_arrow_left, t("Назад"), { show(page.start - ImportPage.SIZE) }, enabled = back, size = 48.dp)
        Text(
            t("{first}–{last} из {total}", mapOf(
                "first" to (page.start + 1).toString(), "last" to page.end.toString(), "total" to page.total.toString(),
            )),
            modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
            textAlign = TextAlign.Center,
            style = TypeScale.small.style(),
            color = Theme.textSecondary,
        )
        CircleButton(R.drawable.ic_arrow_right, t("Дальше"), { show(page.end) }, enabled = next, size = 48.dp)
    }
}
