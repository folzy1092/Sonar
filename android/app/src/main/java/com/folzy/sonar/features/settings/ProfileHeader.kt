package com.folzy.sonar.features.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.account.*
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.social.FriendMember
import com.folzy.sonar.features.account.AuthPrimaryButton
import com.folzy.sonar.features.friends.DeepBadge
import com.folzy.sonar.features.friends.FriendAvatar
import com.folzy.sonar.ui.theme.*
import java.io.ByteArrayOutputStream
import java.util.Base64
import kotlinx.coroutines.*

private val colorNames = mapOf(
    "red" to "Красный", "orange" to "Оранжевый", "yellow" to "Жёлтый", "lime" to "Салатовый", "green" to "Зелёный",
    "teal" to "Бирюзовый", "blue" to "Синий", "violet" to "Фиолетовый", "pink" to "Розовый", "white" to "Белый",
)

internal fun publicName(raw: String) = AccountValidation.normalizedLogin(raw.trim().trimStart('@'))
internal fun publicLink(raw: String): String? = publicName(raw)
    .takeIf { AccountValidation.loginProblem(it) == null }?.let { SonarDeep.SITE_URL + "/@" + it }

/** Обе метки независимы. Передаётся только проверенная серверная подписка. */
internal fun paidBadge(verified: ServerSubscription?, now: Long): String? {
    val plan = SonarDeep.subscriptionOf(null, verified?.copy(dev = false), now)
    return when {
        plan.tier != SonarDeep.Tier.Deep -> null
        plan.seat -> "Deep"
        else -> SonarDeep.plan(plan.plan)?.name ?: "Deep"
    }
}

@Composable
private fun ProfileImage(user: AccountUser, raw: String?, accent: Color) {
    val avatar by key(raw) {
        produceState<Bitmap?>(null) { value = withContext(Dispatchers.Default) { decodeProfileImage(raw, 256) } }
    }
    Box(Modifier.size(76.dp).border(2.dp, accent, CircleShape).padding(4.dp).clip(CircleShape)) {
        val image = avatar
        if (image != null) Image(image.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else FriendAvatar(FriendMember(user.username, user.displayName, user.avatarUrl.takeIf { raw == null }), 68.dp)
    }
}

@Composable
internal fun ProfileHeader(account: AccountStore, generation: Long, user: AccountUser, tint: Color?, logout: () -> Unit) {
    val context = LocalContext.current
    val fields by SonarApp.profileLook.values.collectAsState()
    var editing by remember { mutableStateOf(false) }
    val verified = remember(user) { SubscriptionSignature.verified(user) }
    val now by produceState(System.currentTimeMillis(), verified) {
        value = System.currentTimeMillis()
        verified?.until?.takeIf { it > value }?.let { delay(it - value); value = System.currentTimeMillis() }
    }
    val accent = tint ?: Theme.accent
    val base = Theme.raised.luminance()
    val pigment = accent.luminance()
    val contrast = (maxOf(base, pigment) + .05f) / (minOf(base, pigment) + .05f)
    val link = publicLink(user.username)
    fun current() = account.ownerGeneration.value == generation && account.user?.id == user.id
    SettingsCard {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(Sp.s4)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sp.s4)) {
                ProfileImage(user, fields[ProfileLookKey.AVATAR], accent)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Sp.s1)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
                        Text(user.displayName.ifBlank { user.username }, style = TypeScale.h2.style(FontWeight.Bold),
                            color = if (tint != null && contrast >= 3f) tint else Theme.text, maxLines = 2,
                            modifier = Modifier.weight(1f, fill = false), overflow = TextOverflow.Ellipsis)
                        paidBadge(verified, now)?.let { DeepBadge(it) }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
                        Text("@${user.username}", style = TypeScale.small.style(), color = Theme.textSecondary,
                            modifier = Modifier.weight(1f, fill = false), maxLines = 2, overflow = TextOverflow.Ellipsis)
                        AccountSettingsText.accountNumber(user)?.let { Text(it, style = TypeScale.small.style(), color = Theme.textSecondary) }
                        if (verified?.dev == true) Text("Dev", style = TypeScale.meta.style(FontWeight.Bold),
                            color = Theme.accent, modifier = Modifier.background(Theme.accentSoft, CircleShape).padding(6.dp))
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(Sp.s3), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f).heightIn(min = 52.dp).clip(CircleShape).background(Theme.accent)
                    .clickable(role = Role.Button) {
                        if (current()) {
                            val intent = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_TEXT, link ?: SonarDeep.SITE_URL)
                            }
                            try { context.startActivity(Intent.createChooser(intent, t("Поделиться"))) }
                            catch (_: android.content.ActivityNotFoundException) {
                                Toast.makeText(context, t("Не получилось"), Toast.LENGTH_SHORT).show()
                            }
                        }
                    }.padding(Sp.s2), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Sp.s2, Alignment.CenterHorizontally)) {
                    Icon(painterResource(R.drawable.ic_share), null, Modifier.size(22.dp), tint = Theme.accentInk)
                    Text(t("Поделиться"), style = TypeScale.body.style(FontWeight.SemiBold), color = Theme.accentInk)
                }
                IconButton(onClick = { if (current()) editing = true }, modifier = Modifier.size(52.dp).background(Theme.raised, CircleShape)) {
                    Icon(painterResource(R.drawable.ic_edit), t("Изменить профиль"), tint = Theme.text)
                }
            }
        }
    }
    if (editing) ProfileEditor(user, generation, fields, close = { editing = false }, logout = { editing = false; logout() })
}

private suspend fun profilePicture(context: Context, uri: android.net.Uri, square: Boolean): String? {
    val image = BackdropPhoto.decodeSelection(context, uri) ?: return null
    return withContext(Dispatchers.Default) {
        val target = if (square) 256 to 256 else 960 to 540
        val ratio = target.first.toFloat() / target.second
        val width = minOf(image.width, (image.height * ratio).toInt()).coerceAtLeast(1)
        val height = minOf(image.height, (width / ratio).toInt()).coerceAtLeast(1)
        val crop = Bitmap.createBitmap(image, (image.width - width) / 2, (image.height - height) / 2, width, height)
        val scaled = Bitmap.createScaledBitmap(crop, target.first, target.second, true)
        val bytes = ByteArrayOutputStream()
        for (quality in listOf(86, 72, 58)) {
            bytes.reset()
            if (scaled.compress(Bitmap.CompressFormat.JPEG, quality, bytes) && bytes.size() <= (if (square) 400 else 700) * 1024) {
                return@withContext "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(bytes.toByteArray())
            }
        }
        null
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ProfileEditor(user: AccountUser, generation: Long, fields: Map<String, String>, close: () -> Unit, logout: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val account = SonarApp.account
    val offline by OfflineFlag.state.collectAsState()
    val original = remember { user }
    var name by remember { mutableStateOf(user.displayName) }
    var username by remember { mutableStateOf(user.username) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val edits = remember { mutableStateMapOf<String, String>() }
    val avatar = edits[ProfileLookKey.AVATAR] ?: fields[ProfileLookKey.AVATAR]
    val background = edits[ProfileLookKey.BACKGROUND] ?: fields[ProfileLookKey.BACKGROUND]
    val color = edits[ProfileLookKey.COLOR] ?: fields[ProfileLookKey.COLOR]
    val changedName = name.trim().takeIf { it != original.displayName }
    val changedUsername = publicName(username).takeIf { it != publicName(original.username) }
    val changesAccount = changedName != null || changedUsername != null
    val problem = AccountValidation.loginProblem(publicName(username))
    val valid = problem == null && name.isNotBlank() && !(offline && changesAccount)
    fun pick(key: String, uri: android.net.Uri?) {
        if (uri == null || busy) return
        error = null
        busy = true
        scope.launch {
            try {
                val data = profilePicture(context, uri, key == ProfileLookKey.AVATAR)
                if (data != null) edits[key] = data else error = t("Не удалось открыть изображение")
            } finally { busy = false }
        }
    }
    val avatarPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { pick(ProfileLookKey.AVATAR, it) }
    val backdropPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { pick(ProfileLookKey.BACKGROUND, it) }
    fun save() {
        if (busy || !valid) return
        error = null
        busy = true
        scope.launch {
            try {
                if (changesAccount) {
                    val updated = account.editProfile(generation, user.id, changedUsername, changedName)
                    if (changedName != null) edits[ProfileLookKey.NAME] = updated.displayName
                    if (changedUsername != null) edits[ProfileLookKey.USERNAME] = updated.username
                }
                account.withCurrentOwner(generation) {
                    if (account.user?.id == user.id && edits.isNotEmpty()) SonarApp.profileLook.update(edits.toMap())
                }
                close()
            } catch (failure: Exception) {
                error = AccountSettingsText.errorText(failure)
            } finally { busy = false }
        }
    }
    val sheet = rememberModalBottomSheetState(confirmValueChange = { it != SheetValue.Hidden || !busy })
    ModalBottomSheet(onDismissRequest = { if (!busy) close() }, sheetState = sheet, containerColor = Theme.background) {
        Column(Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState()).padding(Sp.s4),
            verticalArrangement = Arrangement.spacedBy(Sp.s3)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.s3), verticalAlignment = Alignment.CenterVertically) {
                ProfileImage(user, avatar, ProfileLook.argb(color)?.let { Color(it.toInt()) } ?: Theme.accent)
                Column(Modifier.weight(1f)) {
                    ActionRow(t("Аватар"), { avatarPicker.launch("image/*") }, enabled = !busy)
                    if (!avatar.isNullOrEmpty() || (avatar == null && !user.avatarUrl.isNullOrBlank())) {
                        ActionRow(t("Убрать аватар"), { edits[ProfileLookKey.AVATAR] = "" }, enabled = !busy)
                    }
                }
            }
            OutlinedTextField(name, {
                if (it.codePointCount(0, it.length) <= 40 || it.length < name.length) name = it
            }, label = { Text(t("Отображаемое имя")) }, singleLine = true, enabled = !busy, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(username, { username = it.take(33) }, label = { Text(t("Имя пользователя")) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii), singleLine = true,
                isError = problem != null, supportingText = { Text(t(problem ?: "Латиница, цифры, «_» и «.», 3–24 знака")) },
                enabled = !busy, modifier = Modifier.fillMaxWidth())
            publicLink(user.username)?.let { url ->
                LinkRow(R.drawable.ic_link, t("Копировать ссылку на профиль"), url, {
                    val clipboard = context.getSystemService(ClipboardManager::class.java)
                    clipboard?.setPrimaryClip(ClipData.newPlainText("Sonar", url))
                    Toast.makeText(context, t("Ссылка скопирована"), Toast.LENGTH_SHORT).show()
                })
            }
            Text(t("Цвет профиля"), style = TypeScale.body.style(), color = Theme.text)
            Row(Modifier.horizontalScroll(rememberScrollState())) {
                for ((id, value) in ProfileLook.colors) {
                    val label = t(colorNames[id] ?: id)
                    Box(Modifier.size(48.dp).semantics { contentDescription = label }
                        .selectable(id == color, enabled = !busy, role = Role.RadioButton) {
                        edits[ProfileLookKey.COLOR] = id
                    }, contentAlignment = Alignment.Center) {
                        Box(Modifier.size(32.dp).background(Color(value.toInt()), CircleShape))
                        if (id == color) Icon(painterResource(R.drawable.ic_check), null,
                            tint = if (Color(value.toInt()).luminance() > .179f) Color.Black else Color.White)
                    }
                }
            }
            ActionRow(t("Без цвета"), { edits[ProfileLookKey.COLOR] = "" }, enabled = !busy)
            ActionRow(t("Фон"), { backdropPicker.launch("image/*") }, enabled = !busy)
            if (!background.isNullOrEmpty()) {
                val preview by key(background) {
                    produceState<Bitmap?>(null) { value = withContext(Dispatchers.Default) { decodeProfileImage(background, 480) } }
                }
                preview?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxWidth().aspectRatio(16f / 9f), contentScale = ContentScale.Crop) }
                ActionRow(t("Удалить"), { edits[ProfileLookKey.BACKGROUND] = "" }, enabled = !busy)
            }
            if (offline && changesAccount) StatusLine(t(ApiError.OFFLINE_HINT), Theme.textSecondary)
            error?.let { StatusLine(it, Theme.danger) }
            AuthPrimaryButton(t("Сохранить"), ::save, enabled = valid && !busy && (changesAccount || edits.isNotEmpty()), busy = busy)
            ActionRow(t("Отмена"), close, enabled = !busy)
            RowDivider()
            ActionRow(t("Выйти из аккаунта"), logout, color = Theme.danger, enabled = !busy)
        }
    }
}
