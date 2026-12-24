package io.github.cheldanya.testcast;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.content.res.ColorStateList;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.IBinder;
import android.net.Uri;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Toast;
import android.text.InputType;
import android.widget.TextView;
import java.io.File;

import androidx.core.content.FileProvider;

import io.github.cheldanya.testcast.runtime.DiagnosticFileLogger;
import io.github.cheldanya.testcast.cast.CastJsonBundle;

import androidx.media3.common.Player;
import androidx.media3.ui.AspectRatioFrameLayout;
import androidx.media3.ui.PlayerView;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.switchmaterial.SwitchMaterial;

import io.github.cheldanya.testcast.playback.Media3PlaybackEngine;
import io.github.cheldanya.testcast.dial.YouTubeDialActivity;
import io.github.cheldanya.testcast.runtime.ReceiverService;
import io.github.cheldanya.testcast.runtime.ReceiverSettings;

/** Material 3 Android TV dashboard for the independent Cast and Tube Dial receivers. */
public final class MainActivity extends Activity {
    private static final int BG = Color.rgb(10, 15, 22);
    private static final int SURFACE = Color.rgb(20, 29, 40);
    private static final int SURFACE_HIGH = Color.rgb(28, 39, 52);
    private static final int TEXT = Color.rgb(241, 245, 249);
    private static final int SECONDARY = Color.rgb(166, 181, 198);
    // Slightly brighter muted gold; keep contrast against the graphite surfaces.
    private static final int ACCENT = Color.rgb(196, 148, 48);
    private static final int ACCENT_HIGHLIGHT = Color.rgb(236, 193, 91);
    private static final int ACCENT_STROKE = Color.rgb(126, 87, 28);
    // Restrained amber-gold: a close tonal pair avoids the harsh yellow/orange split.
    private static final int GOLD_TOP = Color.rgb(177, 124, 43);
    private static final int GOLD_BOTTOM = Color.rgb(137, 87, 25);
    private static final int GOLD_FOCUS_TOP = Color.rgb(194, 145, 57);
    private static final int GOLD_FOCUS_BOTTOM = Color.rgb(153, 99, 29);
    private static final int FOCUS_GLOW = Color.rgb(255, 218, 132);

    private TextView runtimeStatus;
    private TextView castStatus;
    private TextView dialStatus;
    private SwitchMaterial castSwitch;
    private SwitchMaterial dialSwitch;
    private SwitchMaterial proxySwitch;
    private SwitchMaterial fullLogSwitch;
    private TextView proxyInfo;
    private TextView logInfo;
    private TextView castJsonStatus;
    private static final int REQUEST_CAST_JSON = 4209;
    private PlayerView playerView;
    private TextView videoPlaceholder;
    private MaterialCardView videoCard;

    private ReceiverService receiverService;
    private boolean bound;
    private boolean updatingSwitches;
    private AlertDialog overlayDialog;

    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private final Runnable statusRefresh = new Runnable() {
        @Override public void run() {
            refreshStatus();
            if (bound) uiHandler.postDelayed(this, 1000L);
        }
    };

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            receiverService = ((ReceiverService.LocalBinder) service).getService();
            bound = true;
            attachPlayer();
            updateVideoPlaceholder();
            syncSwitches();
            refreshStatus();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            detachPlayer();
            receiverService = null;
            bound = false;
            refreshStatus();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        ReceiverSettings settings = new ReceiverSettings(this);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(BG);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(10), dp(20), dp(10));
        scroll.addView(root, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        root.addView(buildHeader(), matchWrap());

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.HORIZONTAL);
        content.setGravity(Gravity.TOP);
        LinearLayout.LayoutParams contentParams = matchWrap();
        contentParams.topMargin = dp(8);
        root.addView(content, contentParams);

        videoCard = card();
        videoCard.setCardBackgroundColor(Color.BLACK);
        videoCard.setRadius(dp(14));
        videoCard.setFocusable(false);
        videoCard.setVisibility(View.GONE);
        playerView = new PlayerView(this);
        playerView.setUseController(true);
        playerView.setResizeMode(AspectRatioFrameLayout.RESIZE_MODE_FIT);
        playerView.setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING);
        playerView.setFocusable(false);
        playerView.setBackgroundColor(Color.BLACK);
        videoPlaceholder = new TextView(this);
        videoPlaceholder.setText("Ожидание трансляции\nВыберите TestCast в приложении отправителе");
        videoPlaceholder.setTextColor(TEXT);
        videoPlaceholder.setTextSize(16);
        videoPlaceholder.setGravity(Gravity.CENTER);
        videoPlaceholder.setLineSpacing(dp(4), 1.0f);
        videoPlaceholder.setPadding(dp(18), dp(12), dp(18), dp(12));
        GradientDrawable placeholderBackground = new GradientDrawable();
        placeholderBackground.setColor(Color.argb(220, 20, 29, 40));
        placeholderBackground.setCornerRadius(dp(12));
        videoPlaceholder.setBackground(placeholderBackground);
        videoPlaceholder.setFocusable(false);
        playerView.addView(videoPlaceholder, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER));
        videoCard.addView(playerView, new MaterialCardView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        LinearLayout.LayoutParams videoParams = new LinearLayout.LayoutParams(0, dp(208), 1.45f);
        videoParams.rightMargin = dp(8);
        content.addView(videoCard, videoParams);

        LinearLayout protocols = new LinearLayout(this);
        protocols.setOrientation(LinearLayout.HORIZONTAL);
        protocols.setGravity(Gravity.TOP);
        content.addView(protocols, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1.25f));

        castSwitch = new SwitchMaterial(this);
        dialSwitch = new SwitchMaterial(this);

        LinearLayout.LayoutParams castParams = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f);
        castParams.rightMargin = dp(4);
        protocols.addView(buildProtocolCard(
                "Cast", "TLS :8009 · DNS-SD",
                "Приём медиапотоков с телефона", castSwitch, true), castParams);

        LinearLayout.LayoutParams dialParams = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f);
        dialParams.leftMargin = dp(4);
        protocols.addView(buildProtocolCard(
                "Tube Dial", "HTTP :8008 · SSDP :1900",
                "Обнаружение и запуск YouTube", dialSwitch, false), dialParams);

        // Utility panels share one row to keep the TV dashboard compact.
        LinearLayout utilityRow = new LinearLayout(this);
        utilityRow.setOrientation(LinearLayout.HORIZONTAL);
        utilityRow.setGravity(Gravity.TOP);
        LinearLayout.LayoutParams utilityRowParams = matchWrap();
        utilityRowParams.topMargin = dp(8);
        root.addView(utilityRow, utilityRowParams);

        MaterialCardView proxyCard = card();
        proxyCard.setCardBackgroundColor(SURFACE);
        LinearLayout proxyBody = vertical(dp(10), dp(8), dp(10), dp(8));
        proxyCard.addView(proxyBody);
        proxyBody.addView(text("Прокси для потоков", 15, TEXT, true), matchWrap());
        proxyInfo = text(proxyAddressLabel(settings), 12, SECONDARY, false);
        LinearLayout.LayoutParams proxyInfoParams = matchWrap();
        proxyInfoParams.topMargin = dp(5);
        proxyBody.addView(proxyInfo, proxyInfoParams);

        proxySwitch = new SwitchMaterial(this);
        proxySwitch.setText("Использовать SOCKS5");
        proxySwitch.setTextColor(TEXT);
        proxySwitch.setTextSize(14);
        styleSwitchFocus(proxySwitch);
        proxySwitch.setShowText(false);
        proxySwitch.setUseMaterialThemeColors(true);
        proxySwitch.setMinHeight(dp(44));
        proxySwitch.setFocusable(true);
        proxySwitch.setChecked(settings.isSocksProxyEnabled());
        LinearLayout.LayoutParams proxySwitchParams = matchWrap();
        proxySwitchParams.topMargin = dp(5);
        proxyBody.addView(proxySwitch, proxySwitchParams);

        MaterialButton proxyConfigure = new MaterialButton(this);
        proxyConfigure.setText("Настроить адрес SOCKS5");
        stylePrimaryButton(proxyConfigure);
        LinearLayout.LayoutParams proxyButtonParams = matchWrap();
        proxyButtonParams.topMargin = dp(6);
        proxyButtonParams.leftMargin = dp(3);
        proxyButtonParams.rightMargin = dp(3);
        proxyBody.addView(proxyConfigure, proxyButtonParams);

        MaterialCardView statusCard = card();
        statusCard.setCardBackgroundColor(SURFACE);
        LinearLayout statusBody = vertical(dp(10), dp(8), dp(10), dp(8));
        statusCard.addView(statusBody);
        TextView statusTitle = text("Состояние приёмников", 15, TEXT, true);
        statusBody.addView(statusTitle, matchWrap());

        castStatus = text("Cast · ожидание", 13, SECONDARY, false);
        LinearLayout.LayoutParams row1 = matchWrap();
        row1.topMargin = dp(8);
        statusBody.addView(castStatus, row1);

        dialStatus = text("Tube Dial · ожидание", 13, SECONDARY, false);
        LinearLayout.LayoutParams row2 = matchWrap();
        row2.topMargin = dp(5);
        statusBody.addView(dialStatus, row2);

        runtimeStatus = text("Подключение к службе…", 12, SECONDARY, false);
        LinearLayout.LayoutParams runtimeParams = matchWrap();
        runtimeParams.topMargin = dp(8);
        statusBody.addView(runtimeStatus, runtimeParams);

        LinearLayout.LayoutParams proxyCardParams = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f);
        proxyCardParams.rightMargin = dp(7);
        utilityRow.addView(proxyCard, proxyCardParams);

        LinearLayout.LayoutParams statusParams = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f);
        statusParams.leftMargin = dp(7);
        utilityRow.addView(statusCard, statusParams);

        MaterialCardView loggingCard = card();
        loggingCard.setCardBackgroundColor(SURFACE);
        LinearLayout loggingBody = vertical(dp(10), dp(8), dp(10), dp(8));
        loggingCard.addView(loggingBody);
        loggingBody.addView(text("Диагностика и журнал", 15, TEXT, true), matchWrap());
        loggingBody.addView(text("Подробный журнал TestCast: TLS, Cast, DIAL, WebView и ошибки плеера. "
                + "Файл остаётся на устройстве после отключения записи.",
                12, SECONDARY, false), matchWrap());
        fullLogSwitch = new SwitchMaterial(this);
        fullLogSwitch.setText("Полное логирование в файл");
        fullLogSwitch.setTextColor(TEXT);
        fullLogSwitch.setTextSize(14);
        fullLogSwitch.setShowText(false);
        fullLogSwitch.setUseMaterialThemeColors(true);
        fullLogSwitch.setMinHeight(dp(44));
        fullLogSwitch.setFocusable(true);
        fullLogSwitch.setChecked(settings.isFullLoggingEnabled());
        styleSwitchFocus(fullLogSwitch);
        loggingBody.addView(fullLogSwitch, matchWrap());
        logInfo = text(DiagnosticFileLogger.getInstance(this).getLogPathLabel(),
                11, SECONDARY, false);
        LinearLayout.LayoutParams logInfoParams = matchWrap();
        logInfoParams.topMargin = dp(3);
        loggingBody.addView(logInfo, logInfoParams);
        MaterialButton shareLog = new MaterialButton(this);
        shareLog.setText("ПОДЕЛИТЬСЯ ЛОГОМ");
        stylePrimaryButton(shareLog);
        LinearLayout.LayoutParams shareParams = matchWrap();
        shareParams.topMargin = dp(7);
        shareParams.leftMargin = dp(3);
        shareParams.rightMargin = dp(3);
        loggingBody.addView(shareLog, shareParams);
        shareLog.setOnClickListener(v -> shareDiagnosticLog());
        LinearLayout.LayoutParams loggingCardParams = matchWrap();
        loggingCardParams.topMargin = dp(10);
        root.addView(loggingCard, loggingCardParams);

        MaterialButton restart = new MaterialButton(this);
        restart.setText("Перезапустить включённые службы");
        stylePrimaryButton(restart);
        restart.setOnClickListener(v -> {
            if (receiverService == null) {
                Toast.makeText(this, "Служба ещё не подключена", Toast.LENGTH_SHORT).show();
                return;
            }
            restart.setEnabled(false);
            Toast.makeText(this, "Перезапуск приёмников…", Toast.LENGTH_SHORT).show();
            uiHandler.post(() -> {
                try {
                    receiverService.restartEnabledReceivers();
                    refreshStatus();
                    Toast.makeText(this, "Приёмники перезапущены", Toast.LENGTH_SHORT).show();
                } catch (RuntimeException error) {
                    android.util.Log.e("TestCast/UI", "Receiver restart failed", error);
                    Toast.makeText(this, "Ошибка перезапуска: " + error.getClass().getSimpleName(),
                            Toast.LENGTH_LONG).show();
                } finally {
                    restart.setEnabled(true);
                }
            });
        });
        LinearLayout.LayoutParams restartParams = matchWrap();
        restartParams.topMargin = dp(8);
        root.addView(restart, restartParams);

        castJsonStatus = text(CastJsonBundle.status(this), 12, SECONDARY, false);
        LinearLayout.LayoutParams castJsonStatusParams = matchWrap();
        castJsonStatusParams.topMargin = dp(10);
        root.addView(castJsonStatus, castJsonStatusParams);

        MaterialButton importCastJson = new MaterialButton(this);
        importCastJson.setText("ИМПОРТИРОВАТЬ CAST JSON");
        stylePrimaryButton(importCastJson);
        LinearLayout.LayoutParams importCastJsonParams = matchWrap();
        importCastJsonParams.topMargin = dp(8);
        importCastJsonParams.leftMargin = dp(3);
        importCastJsonParams.rightMargin = dp(3);
        root.addView(importCastJson, importCastJsonParams);
        importCastJson.setOnClickListener(v -> openCastJsonPicker());

        castSwitch.setChecked(settings.isCastEnabled());
        dialSwitch.setChecked(settings.isDialEnabled());
        setContentView(scroll);
        castSwitch.setOnCheckedChangeListener((button, checked) -> {
            if (updatingSwitches) return;
            if (receiverService != null) {
                receiverService.setCastEnabled(checked);
                refreshStatus();
            } else {
                sendToggle(ReceiverService.ACTION_SET_CAST, checked);
            }
        });

        dialSwitch.setOnCheckedChangeListener((button, checked) -> {
            if (updatingSwitches) return;
            if (receiverService != null) {
                receiverService.setDialEnabled(checked);
                refreshStatus();
            } else {
                sendToggle(ReceiverService.ACTION_SET_DIAL, checked);
            }
        });

        proxySwitch.setOnCheckedChangeListener((button, checked) -> {
            if (updatingSwitches) return;
            ReceiverSettings current = new ReceiverSettings(this);
            current.setSocksProxyEnabled(checked);
            YouTubeDialActivity.refreshProxyAndReload();
            proxyInfo.setText(proxyAddressLabel(current));
            Toast.makeText(this, checked
                    ? "SOCKS5 включён для HTTP-видеопотоков и YouTube WebView"
                    : "SOCKS5 выключен", Toast.LENGTH_SHORT).show();
        });
        proxyConfigure.setOnClickListener(v -> showProxySettingsDialog());
        fullLogSwitch.setOnCheckedChangeListener((button, checked) -> {
            if (updatingSwitches) return;
            if (receiverService != null) receiverService.setFullLoggingEnabled(checked);
            else sendToggle(ReceiverService.ACTION_SET_LOGGING, checked);
            logInfo.setText(DiagnosticFileLogger.getInstance(this).getLogPathLabel());
            Toast.makeText(this, checked ? "Полный журнал сохраняется в файл"
                    : "Запись остановлена, журнал сохранён", Toast.LENGTH_SHORT).show();
        });

        castSwitch.setFocusable(true);
        castSwitch.requestFocus();
    }

    private View buildHeader() {
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout titles = vertical(0, 0, 0, 0);
        TextView title = text("TestCast", 28, TEXT, true);
        titles.addView(title, matchWrap());
        TextView subtitle = text("ANDROID TV  ·  MEDIA RECEIVER", 11, SECONDARY, true);
        LinearLayout.LayoutParams subtitleParams = matchWrap();
        subtitleParams.topMargin = dp(3);
        titles.addView(subtitle, subtitleParams);
        header.addView(titles, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        MaterialCardView badge = card();
        badge.setCardBackgroundColor(SURFACE_HIGH);
        badge.setStrokeWidth(0);
        String versionLabel = "ALPHA";
        try {
            android.content.pm.PackageInfo packageInfo =
                    getPackageManager().getPackageInfo(getPackageName(), 0);
            long versionCode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                    ? packageInfo.getLongVersionCode() : packageInfo.versionCode;
            versionLabel = "ALPHA " + packageInfo.versionName + " · " + versionCode;
        } catch (android.content.pm.PackageManager.NameNotFoundException ignored) {
            android.util.Log.w("TestCast/UI", "Could not read app version for header", ignored);
        }
        TextView badgeText = text(versionLabel, 12, ACCENT, true);
        badgeText.setGravity(Gravity.CENTER);
        badgeText.setPadding(dp(12), dp(7), dp(12), dp(7));
        badge.addView(badgeText);
        header.addView(badge, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return header;
    }

    private MaterialCardView buildProtocolCard(String title, String ports, String description,
                                               SwitchMaterial toggle, boolean initiallyFocused) {
        MaterialCardView item = card();
        item.setCardBackgroundColor(SURFACE);
        LinearLayout body = vertical(dp(10), dp(9), dp(10), dp(8));

        TextView titleView = text(title, 16, TEXT, true);
        body.addView(titleView, matchWrap());

        TextView portView = text(ports, 11, ACCENT, true);
        LinearLayout.LayoutParams portParams = matchWrap();
        portParams.topMargin = dp(5);
        body.addView(portView, portParams);

        TextView desc = text(description, 12, SECONDARY, false);
        LinearLayout.LayoutParams descParams = matchWrap();
        descParams.topMargin = dp(4);
        body.addView(desc, descParams);

        toggle.setText("Включено");
        toggle.setTextColor(TEXT);
        toggle.setTextSize(14);
        styleSwitchFocus(toggle);
        toggle.setShowText(false);
        toggle.setUseMaterialThemeColors(true);
        toggle.setMinHeight(dp(42));
        toggle.setFocusable(true);
        toggle.setContentDescription(title + ": включить или выключить");
        LinearLayout.LayoutParams switchParams = matchWrap();
        switchParams.topMargin = dp(4);
        body.addView(toggle, switchParams);

        item.addView(body);
        item.setFocusable(false);
        return item;
    }

    private MaterialCardView card() {
        MaterialCardView card = new MaterialCardView(this);
        card.setRadius(dp(12));
        card.setCardElevation(dp(1));
        card.setStrokeWidth(dp(1));
        card.setStrokeColor(ColorStateList.valueOf(Color.rgb(43, 58, 75)));
        return card;
    }

    private void styleDialogButton(Button button, boolean primary) {
        int normalBackground = primary ? ACCENT : SURFACE_HIGH;
        button.setAllCaps(primary);
        if (primary) button.setTypeface(button.getTypeface(), android.graphics.Typeface.BOLD);
        button.setFocusable(true);
        button.setFocusableInTouchMode(true);
        button.setMinHeight(dp(40));
        button.setPadding(dp(14), dp(7), dp(14), dp(7));
        button.setTextColor(Color.WHITE);
        button.setBackground(primary ? goldButtonBackground(false)
                : new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                        new int[]{SURFACE_HIGH, SURFACE}));
        button.setOnFocusChangeListener((view, focused) -> {
            if (primary) {
                view.setBackground(goldButtonBackground(focused));
                button.setTextColor(Color.WHITE);
            } else {
                view.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                        focused ? new int[]{Color.rgb(63, 83, 105), SURFACE_HIGH}
                                : new int[]{SURFACE_HIGH, SURFACE}));
                button.setTextColor(Color.WHITE);
            }
            view.setElevation(dp(focused ? 8 : 2));
        });
    }

    private void stylePrimaryButton(MaterialButton button) {
        button.setAllCaps(true);
        button.setTypeface(button.getTypeface(), android.graphics.Typeface.BOLD);
        button.setTextColor(Color.WHITE);
        button.setBackground(goldButtonBackground(false));
        button.setStrokeColor(ColorStateList.valueOf(ACCENT_STROKE));
        button.setStrokeWidth(dp(1));
        button.setCornerRadius(dp(9));
        button.setInsetTop(0);
        button.setInsetBottom(0);
        button.setMinHeight(dp(40));
        button.setPadding(dp(15), dp(8), dp(15), dp(8));
        button.setMinWidth(0);
        button.setGravity(Gravity.CENTER);
        button.setFocusable(true);
        button.setFocusableInTouchMode(true);
        button.setOnFocusChangeListener((view, focused) -> {
            button.setBackground(goldButtonBackground(focused));
            button.setTextColor(Color.WHITE);
            button.setStrokeColor(ColorStateList.valueOf(
                    focused ? FOCUS_GLOW : ACCENT_STROKE));
            button.setStrokeWidth(dp(focused ? 4 : 1));
            view.setScaleX(focused ? 1.045f : 1.0f);
            view.setScaleY(focused ? 1.045f : 1.0f);
            view.setElevation(dp(focused ? 10 : 2));
        });
    }

    private GradientDrawable goldButtonBackground(boolean focused) {
        GradientDrawable background = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                focused
                        ? new int[]{GOLD_FOCUS_TOP, GOLD_FOCUS_BOTTOM}
                        : new int[]{GOLD_TOP, GOLD_BOTTOM});
        background.setCornerRadius(dp(9));
        background.setStroke(dp(focused ? 2 : 1),
                focused ? FOCUS_GLOW : ACCENT_STROKE);
        return background;
    }

    private void styleSwitchFocus(SwitchMaterial toggle) {
        toggle.setPadding(dp(8), toggle.getPaddingTop(), dp(8), toggle.getPaddingBottom());
        toggle.setOnFocusChangeListener((view, focused) -> {
            if (!focused) { view.setBackground(null); return; }
            GradientDrawable outline = new GradientDrawable();
            outline.setColor(Color.argb(26, 235, 190, 75));
            outline.setCornerRadius(dp(10));
            outline.setStroke(dp(2), ACCENT_HIGHLIGHT);
            view.setBackground(outline);
        });
    }

    private void openCastJsonPicker() {
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        picker.addCategory(Intent.CATEGORY_OPENABLE);
        // Some Android TV document providers do not advertise JSON as a MIME type.
        // Some TV document providers do not advertise JSON with a dedicated MIME type.
        picker.setType("*/*");
        picker.putExtra(Intent.EXTRA_MIME_TYPES,
                new String[]{"application/json", "text/json", "application/octet-stream"});
        picker.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivityForResult(picker, REQUEST_CAST_JSON);
            return;
        } catch (RuntimeException documentError) {
            android.util.Log.w("TestCast/UI",
                    "ACTION_OPEN_DOCUMENT unavailable for Cast JSON; trying GET_CONTENT",
                    documentError);
        }

        Intent fallback = new Intent(Intent.ACTION_GET_CONTENT);
        fallback.addCategory(Intent.CATEGORY_OPENABLE);
        fallback.setType("*/*");
        fallback.putExtra(Intent.EXTRA_MIME_TYPES,
                new String[]{"application/json", "text/json", "application/octet-stream"});
        fallback.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivityForResult(fallback, REQUEST_CAST_JSON);
        } catch (RuntimeException fallbackError) {
            android.util.Log.e("TestCast/UI", "No file picker available for Cast JSON",
                    fallbackError);
            Toast.makeText(this, "На устройстве нет доступного выбора файлов",
                    Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) return;

        if (requestCode == REQUEST_CAST_JSON) {
            Uri selectedJson = data.getData();
            Toast.makeText(this, "Проверяю сертификаты и подписи Cast JSON…",
                    Toast.LENGTH_SHORT).show();
            new Thread(() -> {
                try {
                    CastJsonBundle.ImportResult result =
                            CastJsonBundle.importFromUri(this, selectedJson);
                    runOnUiThread(() -> {
                        if (isFinishing() || isDestroyed()) return;
                        castJsonStatus.setText("DeviceAuth: " + result.summary());
                        Toast.makeText(this, "Cast JSON проверен и сохранён локально",
                                Toast.LENGTH_LONG).show();
                        if (receiverService != null) receiverService.restartEnabledReceivers();
                    });
                } catch (Exception error) {
                    android.util.Log.e("TestCast/CastJson", "Cast JSON import/validation failed", error);
                    runOnUiThread(() -> {
                        if (isFinishing() || isDestroyed()) return;
                        Toast.makeText(this, "Импорт Cast JSON отклонён: "
                                + (error.getMessage() == null ? error.getClass().getSimpleName()
                                : error.getMessage()), Toast.LENGTH_LONG).show();
                    });
                }
            }, "cast-json-import").start();
            return;
        }
    }

    private void shareDiagnosticLog() {
        File log = DiagnosticFileLogger.getInstance(this).getLogFile();
        if (!log.isFile() || log.length() == 0L) {
            Toast.makeText(this, "Файл журнала пока пуст", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            Uri uri = FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", log);
            Intent share = new Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_STREAM, uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(share, "Отправить журнал TestCast"));
        } catch (RuntimeException error) {
            android.util.Log.e("TestCast/UI", "Could not share diagnostics file", error);
            Toast.makeText(this, "Не удалось открыть отправку журнала", Toast.LENGTH_LONG).show();
        }
    }

    private LinearLayout vertical(int left, int top, int right, int bottom) {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(left, top, right, bottom);
        return layout;
    }

    private void styleEditText(EditText editText) {
        editText.setTextColor(Color.WHITE);
        editText.setHintTextColor(SECONDARY);
        editText.setHighlightColor(ACCENT_HIGHLIGHT);
        editText.setBackgroundTintList(ColorStateList.valueOf(ACCENT_HIGHLIGHT));
    }

    private TextView text(String value, int sizeSp, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextColor(color);
        view.setTextSize(sizeSp);
        if (bold) view.setTypeface(view.getTypeface(), android.graphics.Typeface.BOLD);
        view.setFocusable(false);
        return view;
    }

    @Override
    protected void onStart() {
        super.onStart();
        Intent start = new Intent(this, ReceiverService.class)
                .setAction(ReceiverService.ACTION_START);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(start);
        else startService(start);
        bindService(new Intent(this, ReceiverService.class),
                connection, Context.BIND_AUTO_CREATE);
        uiHandler.removeCallbacks(statusRefresh);
        uiHandler.post(statusRefresh);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (castJsonStatus != null) castJsonStatus.setText(CastJsonBundle.status(this));
        requestOverlayPermissionIfNeeded();
    }

    @Override
    protected void onStop() {
        uiHandler.removeCallbacks(statusRefresh);
        detachPlayer();
        if (bound) {
            unbindService(connection);
            bound = false;
            receiverService = null;
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        detachPlayer();
        super.onDestroy();
    }

    private void requestOverlayPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M
                || Settings.canDrawOverlays(this)) return;
        if (overlayDialog != null && overlayDialog.isShowing()) return;

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Необходимо разрешение")
                .setMessage("Для автоматического вывода видео поверх других приложений "
                        + "TestCast требуется системное разрешение. Нажмите кнопку и включите "
                        + "разрешение для TestCast в открывшихся настройках. Без него приёмник "
                        + "не сможет корректно выводить трансляцию поверх других приложений.")
                .setPositiveButton("ОТКРЫТЬ НАСТРОЙКИ", (window, which) -> {
                    Intent settings = new Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:" + getPackageName()));
                    try {
                        startActivity(settings);
                    } catch (RuntimeException error) {
                        android.util.Log.e("TestCast/UI",
                                "Cannot open overlay permission settings", error);
                        Toast.makeText(this, "Не удалось открыть настройки разрешений",
                                Toast.LENGTH_LONG).show();
                    }
                })
                .create();
        dialog.setCancelable(false);
        dialog.setCanceledOnTouchOutside(false);
        dialog.setOnShowListener(ignored -> {
            Button positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            android.view.Window window = dialog.getWindow();
            if (window != null) {
                window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                        | android.view.WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                        | android.view.WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED);
                window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | android.view.WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);
                View decor = window.getDecorView();
                decor.setFocusable(true);
                decor.setFocusableInTouchMode(true);
                decor.requestFocus();
            }
            if (positive != null) {
                styleDialogButton(positive, true);
                positive.setFocusable(true);
                positive.setFocusableInTouchMode(true);
                positive.setNextFocusDownId(positive.getId());
                positive.requestFocus();
                dialog.setOnKeyListener((shown, keyCode, event) -> {
                    if (event.getAction() == android.view.KeyEvent.ACTION_DOWN
                            && (keyCode == android.view.KeyEvent.KEYCODE_DPAD_CENTER
                            || keyCode == android.view.KeyEvent.KEYCODE_ENTER
                            || keyCode == android.view.KeyEvent.KEYCODE_NUMPAD_ENTER)) {
                        positive.performClick();
                        return true;
                    }
                    return false;
                });
            }
        });
        overlayDialog = dialog;
        dialog.show();
    }

    private void sendToggle(String action, boolean enabled) {
        Intent intent = new Intent(this, ReceiverService.class)
                .setAction(action)
                .putExtra(ReceiverService.EXTRA_ENABLED, enabled);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent);
        else startService(intent);
    }

    private void attachPlayer() {
        if (receiverService == null || playerView == null) return;
        if (receiverService.getPlaybackEngine() instanceof Media3PlaybackEngine) {
            playerView.setPlayer(((Media3PlaybackEngine)
                    receiverService.getPlaybackEngine()).getPlayer());
        }
        updateVideoPlaceholder();
    }

    private void detachPlayer() {
        if (playerView != null) playerView.setPlayer(null);
        updateVideoPlaceholder();
    }

    private void updateVideoPlaceholder() {
        if (videoPlaceholder == null || playerView == null || videoCard == null) return;
        Player player = playerView.getPlayer();
        if (player == null || player.getPlaybackState() == Player.STATE_IDLE
                || player.getPlaybackState() == Player.STATE_ENDED) {
            // The preview area is useful only while a stream is opening or playing.
            // Keeping an empty black player panel on the dashboard wastes TV space.
            videoCard.setVisibility(View.GONE);
            return;
        }

        videoCard.setVisibility(View.VISIBLE);
        if (player.getPlaybackState() == Player.STATE_BUFFERING) {
            videoPlaceholder.setText("Подключение к трансляции…");
            videoPlaceholder.setVisibility(View.VISIBLE);
        } else if (player.getPlaybackState() == Player.STATE_READY && !player.isPlaying()) {
            videoPlaceholder.setText("Трансляция на паузе");
            videoPlaceholder.setVisibility(View.VISIBLE);
        } else {
            videoPlaceholder.setVisibility(View.GONE);
        }
    }

    private void syncSwitches() {
        if (receiverService == null) return;
        updatingSwitches = true;
        castSwitch.setChecked(receiverService.isCastEnabled());
        dialSwitch.setChecked(receiverService.isDialEnabled());
        if (proxySwitch != null) {
            proxySwitch.setChecked(new ReceiverSettings(this).isSocksProxyEnabled());
        }
        if (fullLogSwitch != null) {
            fullLogSwitch.setChecked(new ReceiverSettings(this).isFullLoggingEnabled());
        }
        updatingSwitches = false;
    }

    private String proxyAddressLabel(ReceiverSettings settings) {
        return "SOCKS5 " + settings.getSocksProxyHost() + ":"
                + settings.getSocksProxyPort()
                + " · применяется к YouTube и URL-потокам Cast";
    }

    private void showProxySettingsDialog() {
        ReceiverSettings settings = new ReceiverSettings(this);
        LinearLayout fields = vertical(dp(12), dp(8), dp(12), dp(4));
        EditText host = new EditText(this);
        host.setSingleLine(true);
        styleEditText(host);
        host.setHint("127.0.0.1");
        host.setText(settings.getSocksProxyHost());
        host.setInputType(InputType.TYPE_CLASS_TEXT);
        EditText port = new EditText(this);
        port.setSingleLine(true);
        styleEditText(port);
        port.setHint("1080");
        port.setText(String.valueOf(settings.getSocksProxyPort()));
        port.setInputType(InputType.TYPE_CLASS_NUMBER);
        fields.addView(text("Хост SOCKS5", 13, SECONDARY, true), matchWrap());
        fields.addView(host, matchWrap());
        fields.addView(text("Порт", 13, SECONDARY, true), matchWrap());
        fields.addView(port, matchWrap());
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Локальный SOCKS5")
                .setMessage("Обычно используется 127.0.0.1 и порт 1080. "
                        + "Укажи фактический адрес локального SOCKS5-сервера.")
                .setView(fields)
                .setNegativeButton("Отмена", null)
                .setPositiveButton("Сохранить", (window, which) -> {
                    try {
                        int portNumber = Integer.parseInt(port.getText().toString().trim());
                        settings.setSocksProxyAddress(host.getText().toString(), portNumber);
                        proxyInfo.setText(proxyAddressLabel(settings));
                        YouTubeDialActivity.refreshProxyAndReload();
                    } catch (RuntimeException error) {
                        Toast.makeText(this, "Некорректный адрес или порт SOCKS5",
                                Toast.LENGTH_LONG).show();
                    }
                })
                .create();
        dialog.setOnShowListener(ignored -> {
            Button positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            Button negative = dialog.getButton(AlertDialog.BUTTON_NEGATIVE);
            if (positive != null) styleDialogButton(positive, true);
            if (negative != null) styleDialogButton(negative, false);
            host.setFocusable(true);
            host.setFocusableInTouchMode(true);
            host.requestFocus();
        });
        dialog.show();
    }

    private void refreshStatus() {
        updateVideoPlaceholder();
        if (runtimeStatus == null) return;
        if (receiverService == null) {
            runtimeStatus.setText("Подключение к службе…");
            castStatus.setText("Cast · состояние неизвестно");
            dialStatus.setText("Tube Dial · состояние неизвестно");
            return;
        }
        boolean castOn = receiverService.isCastEnabled();
        boolean dialOn = receiverService.isDialEnabled();
        boolean castRunning = receiverService.isCastRunning();
        boolean dialRunning = receiverService.isDialRunning();

        castStatus.setText("Cast · " + (castOn
                ? castRunning ? "активен" : "ошибка запуска"
                : "выключен"));
        dialStatus.setText("Tube Dial · " + (dialOn
                ? dialRunning ? "активен" : "ошибка запуска"
                : "выключен"));
        runtimeStatus.setText(receiverService.getRuntimeStatus());
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }
}
