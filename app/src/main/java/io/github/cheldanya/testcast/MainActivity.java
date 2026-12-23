package io.github.cheldanya.testcast;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import io.github.cheldanya.testcast.runtime.ReceiverService;

/** Minimal remote-friendly Android TV control screen. */
public final class MainActivity extends Activity {
    private TextView status;
    private ReceiverService receiverService;
    private boolean bound;

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            receiverService = ((ReceiverService.LocalBinder) service).getService();
            bound = true;
            showCoreStatus(receiverService.isRuntimeStarted());
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            receiverService = null;
            bound = false;
            showCoreStatus(false);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_VERTICAL);
        root.setPadding(dp(48), dp(28), dp(48), dp(28));
        root.setBackgroundColor(Color.rgb(16, 18, 22));

        TextView title = new TextView(this);
        title.setText("TestCast");
        title.setTextColor(Color.WHITE);
        title.setTextSize(34);
        title.setFocusable(false);
        root.addView(title, matchWrap());

        TextView subtitle = new TextView(this);
        subtitle.setText("Android TV media receiver core");
        subtitle.setTextColor(Color.LTGRAY);
        subtitle.setTextSize(18);
        subtitle.setPadding(0, dp(8), 0, dp(18));
        subtitle.setFocusable(false);
        root.addView(subtitle, matchWrap());

        status = new TextView(this);
        status.setTextColor(Color.rgb(180, 220, 210));
        status.setTextSize(17);
        status.setText("Runtime stopped");
        status.setPadding(0, dp(8), 0, dp(22));
        status.setFocusable(false);
        root.addView(status, matchWrap());

        Button start = new Button(this);
        start.setText("Start playback core");
        start.setOnClickListener(v -> startRuntime());
        root.addView(start, buttonLayout());

        Button stop = new Button(this);
        stop.setText("Stop runtime");
        stop.setOnClickListener(v -> stopRuntime());
        root.addView(stop, buttonLayout());

        TextView note = new TextView(this);
        note.setText("Transport and discovery are not enabled in this build. The device is not advertised to senders until the complete protocol path is ready.");
        note.setTextColor(Color.GRAY);
        note.setTextSize(14);
        note.setPadding(0, dp(18), 0, 0);
        note.setFocusable(false);
        root.addView(note, matchWrap());

        setContentView(root);
        start.setFocusable(true);
        start.requestFocus();
    }

    @Override
    protected void onStart() {
        super.onStart();
        bindService(new Intent(this, ReceiverService.class), connection, Context.BIND_AUTO_CREATE);
    }

    @Override
    protected void onStop() {
        if (bound) {
            unbindService(connection);
            bound = false;
            receiverService = null;
        }
        super.onStop();
    }

    private void startRuntime() {
        Intent intent = new Intent(this, ReceiverService.class).setAction(ReceiverService.ACTION_START);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent);
        else startService(intent);
        showCoreStatus(true);
    }

    private void stopRuntime() {
        Intent intent = new Intent(this, ReceiverService.class).setAction(ReceiverService.ACTION_STOP);
        startService(intent);
        showCoreStatus(false);
    }

    private void showCoreStatus(boolean running) {
        if (status == null) return;
        status.setText(running
                ? "Playback core active\nCast transport: not connected\nDiscovery: intentionally off"
                : "Runtime stopped");
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    private LinearLayout.LayoutParams buttonLayout() {
        LinearLayout.LayoutParams params = matchWrap();
        params.topMargin = dp(8);
        return params;
    }
}
