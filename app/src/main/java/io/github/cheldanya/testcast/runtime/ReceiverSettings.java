package io.github.cheldanya.testcast.runtime;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.UUID;

/** Persistent receiver identity and independent protocol switches. */
public final class ReceiverSettings {
    private static final String PREFS = "testcast_settings";
    private static final String DEVICE_NAME = "device_name";
    private static final String DEVICE_ID = "device_id";
    private static final String AUTO_START = "auto_start";
    private static final String CAST_ENABLED = "cast_enabled";
    private static final String DIAL_ENABLED = "youtube_dial_enabled";
    private static final String SOCKS_PROXY_ENABLED = "socks_proxy_enabled";
    private static final String DIAGNOSTIC_LOG_ENABLED = "diagnostic_log_enabled";
    private static final String SOCKS_PROXY_HOST = "socks_proxy_host";
    private static final String SOCKS_PROXY_PORT = "socks_proxy_port";

    private final SharedPreferences preferences;
    private final String packageName;

    public ReceiverSettings(Context context) {
        Context appContext = context.getApplicationContext();
        packageName = appContext.getPackageName();
        preferences = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public String getDeviceName() {
        return preferences.getString(DEVICE_NAME,
                packageName.endsWith(".preview") ? "TestCast Preview" : "TestCast");
    }

    public void setDeviceName(String name) {
        String safe = name == null ? "" : name.trim();
        if (!safe.isEmpty()) preferences.edit().putString(DEVICE_NAME, safe).apply();
    }

    /** Stable per-install ID used by Cast DNS-SD and YouTube DIAL. */
    public String getDeviceId() {
        String current = preferences.getString(DEVICE_ID, null);
        if (current != null && !current.trim().isEmpty()) return current;
        String created = UUID.randomUUID().toString();
        preferences.edit().putString(DEVICE_ID, created).apply();
        return created;
    }

    public boolean isAutoStartEnabled() {
        return preferences.getBoolean(AUTO_START, false);
    }

    public void setAutoStartEnabled(boolean enabled) {
        preferences.edit().putBoolean(AUTO_START, enabled).apply();
    }

    public boolean isCastEnabled() {
        return preferences.getBoolean(CAST_ENABLED, true);
    }

    public void setCastEnabled(boolean enabled) {
        preferences.edit().putBoolean(CAST_ENABLED, enabled).apply();
    }

    public boolean isDialEnabled() {
        return preferences.getBoolean(DIAL_ENABLED, true);
    }

    public void setDialEnabled(boolean enabled) {
        preferences.edit().putBoolean(DIAL_ENABLED, enabled).apply();
    }

    public boolean isDiagnosticLogEnabled() {
        return preferences.getBoolean(DIAGNOSTIC_LOG_ENABLED, false);
    }

    public void setDiagnosticLogEnabled(boolean enabled) {
        preferences.edit().putBoolean(DIAGNOSTIC_LOG_ENABLED, enabled).apply();
    }

    public boolean isSocksProxyEnabled() {
        return preferences.getBoolean(SOCKS_PROXY_ENABLED, false);
    }

    public void setSocksProxyEnabled(boolean enabled) {
        preferences.edit().putBoolean(SOCKS_PROXY_ENABLED, enabled).apply();
    }

    public String getSocksProxyHost() {
        return preferences.getString(SOCKS_PROXY_HOST, "127.0.0.1");
    }

    public int getSocksProxyPort() {
        return preferences.getInt(SOCKS_PROXY_PORT, 1080);
    }

    public void setSocksProxyAddress(String host, int port) {
        String safeHost = host == null ? "" : host.trim();
        if (safeHost.isEmpty() || safeHost.contains("/") || safeHost.contains(" ")) {
            throw new IllegalArgumentException("Invalid SOCKS5 host");
        }
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("SOCKS5 port must be 1..65535");
        }
        preferences.edit()
                .putString(SOCKS_PROXY_HOST, safeHost)
                .putInt(SOCKS_PROXY_PORT, port)
                .apply();
    }
}