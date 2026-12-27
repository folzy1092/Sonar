package com.folzy.sonar.qa;

import android.app.Activity;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

/** Второй UID только в тестовом APK. Ничего не воспроизводит и не меняет системную громкость. */
public final class FocusCheckActivity extends Activity {
    private final Handler handler = new Handler(Looper.getMainLooper());
    private AudioFocusRequest request;
    private String mode;

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        mode = getIntent().getStringExtra("mode");
        int gain;
        int usage;
        if ("navigation".equals(mode)) {
            gain = AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK;
            usage = AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE;
        } else if ("call".equals(mode)) {
            gain = AudioManager.AUDIOFOCUS_GAIN_TRANSIENT;
            usage = AudioAttributes.USAGE_VOICE_COMMUNICATION;
        } else if ("permanent".equals(mode)) {
            gain = AudioManager.AUDIOFOCUS_GAIN;
            usage = AudioAttributes.USAGE_MEDIA;
        } else {
            finish();
            return;
        }
        request = new AudioFocusRequest.Builder(gain)
            .setAudioAttributes(new AudioAttributes.Builder().setUsage(usage)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setOnAudioFocusChangeListener(change -> Log.i("SonarFocusTest", mode + " change=" + change))
            .build();
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (!focused || request == null || isFinishing() || granted) return;
        AudioManager manager = getSystemService(AudioManager.class);
        granted = manager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        Log.i("SonarFocusTest", mode + (granted ? " granted" : " denied"));
        if (granted) handler.postDelayed(this::finish, 6000L);
        else finish();
    }

    private boolean granted;

    @Override public void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (granted) {
            getSystemService(AudioManager.class).abandonAudioFocusRequest(request);
            Log.i("SonarFocusTest", mode + " released");
        }
        super.onDestroy();
    }
}
