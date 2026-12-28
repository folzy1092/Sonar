package com.folzy.sonar.qa;

import android.app.Activity;
import android.app.ActivityManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SharedMemory;
import android.system.ErrnoException;
import android.util.Log;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Random;

/** V03/V08. Отдельный UID андроид-теста на малом AVD. Не посылает сигналы плееру. */
public final class MemoryCheckActivity extends Activity {
    private static final int MIB = 1 << 20;
    private static final int STEP = 8;
    private final ArrayList<ByteBuffer> blocks = new ArrayList<>();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ActivityManager.MemoryInfo info = new ActivityManager.MemoryInfo();
    private final byte[] page = new byte[4096];
    private ActivityManager manager;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (Build.VERSION.SDK_INT < 27 || !"ranchu".equals(Build.HARDWARE)
                || !"SonarStudioLowV08".equals(getIntent().getStringExtra("fixture"))) {
            finish();
            return;
        }
        manager = getSystemService(ActivityManager.class);
        new Random(8).nextBytes(page);
        handler.postDelayed(this::finish, 20000);
        handler.postDelayed(this::step, 1000);
    }

    private void step() {
        if (isFinishing()) return;
        manager.getMemoryInfo(info);
        int used = blocks.size() * STEP;
        Log.i("SonarMemoryTest", "testMiB=" + used + " freeMiB=" + info.availMem / MIB
                + " thresholdMiB=" + info.threshold / MIB + " low=" + info.lowMemory);
        // Ниже порога прекращаем выделение. Независимо от результата ограничиваем долю ОЗУ и время.
        if (info.lowMemory || info.availMem <= info.threshold + STEP * MIB
                || used + STEP > Math.min(256L, info.totalMem / (4L * MIB))) {
            handler.postDelayed(this::finish, 5000);
            return;
        }
        try (SharedMemory memory = SharedMemory.create("studio", STEP * MIB)) {
            ByteBuffer block = memory.mapReadWrite();
            blocks.add(block);
            while (block.hasRemaining()) block.put(page);
            handler.postDelayed(this::step, 250);
        } catch (ErrnoException e) {
            finish();
        }
    }

    @Override protected void onStop() {
        handler.removeCallbacksAndMessages(null);
        for (ByteBuffer block : blocks) SharedMemory.unmap(block);
        blocks.clear();
        super.onStop();
        finish();
    }
}
