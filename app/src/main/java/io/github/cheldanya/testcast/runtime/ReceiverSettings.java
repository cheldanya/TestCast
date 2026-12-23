package io.github.cheldanya.testcast.runtime;

import android.content.Context;
import android.content.SharedPreferences;

/** Small persistent configuration surface; protocol options will be added per adapter. */
public final class ReceiverSettings {
    private static final String PREFS = "testcast_settings";
    private static final String DEVICE_NAME = "device_name";
    private static final String AUTO_START = "auto_start";

    private final SharedPreferences preferences;

    public ReceiverSettings(Context context) {
        preferences = context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public String getDeviceName() {
        return preferences.getString(DEVICE_NAME, "TestCast");
    }

    public void setDeviceName(String name) {
        String safe = name == null ? "" : name.trim();
        if (!safe.isEmpty()) preferences.edit().putString(DEVICE_NAME, safe).apply();
    }

    public boolean isAutoStartEnabled() {
        return preferences.getBoolean(AUTO_START, false);
    }

    public void setAutoStartEnabled(boolean enabled) {
        preferences.edit().putBoolean(AUTO_START, enabled).apply();
    }
}
