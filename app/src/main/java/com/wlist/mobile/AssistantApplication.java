package com.wlist.mobile;

import android.app.Application;
import android.content.ComponentCallbacks2;
import java.io.File;

/** Keeps a process-wide files directory for model path helpers without changing the app UI. */
public final class AssistantApplication extends Application {
    public static File filesRoot;
    @Override public void onCreate() {
        super.onCreate();
        filesRoot = getFilesDir();
    }

    @Override public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        // The neural speech models are only a speed-up; under real memory pressure they go.
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) AssistantNeuralSpeech.releaseSharedEngine();
    }
}
