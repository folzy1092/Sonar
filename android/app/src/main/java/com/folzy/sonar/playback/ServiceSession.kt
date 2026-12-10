package com.folzy.sonar.playback

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.folzy.sonar.SonarActivity
import com.folzy.sonar.R
import com.folzy.sonar.core.i18n.t
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

// ♥ в уведомлении и права контроллеров `MediaSession` сервиса: кнопка «В Любимые» и команда, которой её нажимают.

internal const val LIKE_ACTION = "sonar.like"
internal val LIKE_COMMAND = SessionCommand(LIKE_ACTION, Bundle.EMPTY)

internal fun likeButton(liked: Boolean, enabled: Boolean): CommandButton {
    val label = if (liked) t("Убрать из Любимых") else t("В Любимые")
    return CommandButton.Builder(if (liked) CommandButton.ICON_HEART_FILLED else CommandButton.ICON_HEART_UNFILLED)
        .setCustomIconResId(if (liked) R.drawable.ic_heart_fill else R.drawable.ic_heart)
        .setDisplayName(label)
        .setSessionCommand(LIKE_COMMAND)
        .setEnabled(enabled)
        .build()
}

/** Тап по уведомлению открывает приложение. */
internal fun openAppIntent(context: Context): PendingIntent {
    val intent = Intent(context, SonarActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
    return PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
}

internal class SessionEvents(private val service: PlaybackService) : MediaSession.Callback {
    override fun onConnectAsync(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
    ): ListenableFuture<MediaSession.ConnectionResult> {
        // ♥ — только уведомлению и самому приложению; чужим контроллерам (другие приложения) — обычные команды
        val trusted = session.isMediaNotificationController(controller) || controller.packageName == service.packageName
        // `..._AND_LIBRARY_`: без них машина (Android Auto) не сможет листать дерево `MediaLibrarySession`
        val browses = mayBrowseLibrary(trusted, controller.isTrusted, controller.packageName)
        val defaults = if (browses) {
            MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS
        } else {
            MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS
        }
        val commands = if (trusted) defaults.buildUpon().add(LIKE_COMMAND).build() else defaults
        val result = MediaSession.ConnectionResult.AcceptedResultBuilder(session, controller)
            .setAvailableSessionCommands(commands)
            .build()
        return Futures.immediateFuture(result)
    }

    override fun onCustomCommand(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
        customCommand: SessionCommand,
        args: Bundle,
    ): ListenableFuture<SessionResult> {
        if (customCommand.customAction != LIKE_ACTION) {
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_ERROR_NOT_SUPPORTED))
        }
        service.currentTrack?.let(PlaybackService.toggleLike)
        service.refreshLikeButton()
        return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
    }
}
