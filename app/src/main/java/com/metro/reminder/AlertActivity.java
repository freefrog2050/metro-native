package com.metro.reminder;

import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.WindowManager;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

/**
 * 到站/换乘全屏提醒窗：锁屏或后台也能弹出（setShowWhenLocked），
 * 配合 TrackService 的震动 + 铃声 + 语音，确保后台也“看得见、听得着”。
 */
public class AlertActivity extends AppCompatActivity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
                | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED);
        setContentView(R.layout.alert_fullscreen);

        String title = getIntent().getStringExtra("title");
        String station = getIntent().getStringExtra("station");
        boolean isFinal = getIntent().getBooleanExtra("isFinal", false);

        TextView tTitle = findViewById(R.id.alertTitle);
        TextView tStation = findViewById(R.id.alertStation);
        TextView tSub = findViewById(R.id.alertSub);
        if (tTitle != null) tTitle.setText(title == null ? "提醒" : title);
        if (tStation != null) tStation.setText((station == null ? "" : station) + " 站");
        if (tSub != null) tSub.setText(isFinal ? "请准备下车" : "请注意换乘 / 到站");

        // 点击任意处或 4.5 秒后自动关闭
        findViewById(android.R.id.content).setOnClickListener(v -> finish());
        new Handler(Looper.getMainLooper()).postDelayed(this::finish, 4500);
    }
}
