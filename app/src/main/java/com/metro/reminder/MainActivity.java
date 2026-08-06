package com.metro.reminder;

import android.Manifest;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Scanner;

public class MainActivity extends AppCompatActivity implements TrackService.ProgressListener, TrackService.StatusListener {

    private WebView webView;
    private TrackService service;
    private boolean bound = false;

    private final ServiceConnection conn = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            service = ((TrackService.LocalBinder) binder).getService();
            service.setProgressListener(MainActivity.this);
            service.setStatusListener(MainActivity.this);
            bound = true;
        }
        @Override public void onServiceDisconnected(ComponentName name) {
            bound = false; service = null;
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        webView = findViewById(R.id.webview);
        webView.getSettings().setJavaScriptEnabled(true);
        webView.getSettings().setDomStorageEnabled(true);
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                // 页面加载完成后注入原生桥接脚本（仅在有 MetroNative 桥时生效）
                injectNativeGlue(view);
            }
        });
        webView.addJavascriptInterface(new MetroBridge(this), "MetroNative");
        webView.loadUrl("file:///android_asset/index.html");

        requestNeededPermissions();
    }

    private void injectNativeGlue(WebView view) {
        try {
            InputStream is = getAssets().open("native_glue.js");
            Scanner sc = new Scanner(is).useDelimiter("\\A");
            String glue = sc.hasNext() ? sc.next() : "";
            if (!glue.isEmpty()) view.evaluateJavascript(glue, null);
        } catch (Exception ignored) {
            // 注入失败不影响 PWA 逻辑
        }
    }

    private void requestNeededPermissions() {
        ArrayList<String> need = new ArrayList<>();
        String[] perms = {
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.READ_PHONE_STATE
        };
        for (String p : perms) {
            if (ContextCompat.checkSelfPermission(this, p) != PackageManager.PERMISSION_GRANTED) need.add(p);
        }
        if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (Build.VERSION.SDK_INT >= 29 &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                        != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.ACCESS_BACKGROUND_LOCATION);
        }
        if (!need.isEmpty()) {
            ActivityCompat.requestPermissions(this, need.toArray(new String[0]), 100);
        }
    }

    // ===== 由 MetroBridge（JS 调用）触发 =====

    void startTrip(String json) {
        Intent i = new Intent(this, TrackService.class);
        i.setAction(TrackService.ACTION_START);
        i.putExtra("trip", json);
        ContextCompat.startForegroundService(this, i);
        bindService(i, conn, Context.BIND_AUTO_CREATE);
    }

    void stopTrip() {
        if (bound) {
            try { unbindService(conn); } catch (Exception ignored) {}
            bound = false;
        }
        Intent i = new Intent(this, TrackService.class);
        i.setAction(TrackService.ACTION_STOP);
        startService(i);
    }

    void resync(int idx) {
        if (bound && service != null) service.resync(idx);
    }

    void advanceManual() {
        if (bound && service != null) service.advanceManual();
    }

    void forceDepart() {
        if (bound && service != null) service.forceDepart();
    }

    void fireAlert(String stationName, int isFinal, String type) {
        if (bound && service != null) service.fireAlert(stationName, isFinal, type);
    }

    // ===== 由 TrackService 回传 =====

    @Override
    public void onProgress(int idx) {
        final String js = "window.__nativeProgress && window.__nativeProgress(" + idx + ")";
        runOnUiThread(() -> webView.evaluateJavascript(js, null));
    }

    @Override
    public void onStatus(String json) {
        final String js = "window.__nativeStatus && window.__nativeStatus(" + json + ")";
        runOnUiThread(() -> webView.evaluateJavascript(js, null));
    }

    @Override
    protected void onDestroy() {
        if (bound) {
            try { unbindService(conn); } catch (Exception ignored) {}
            bound = false;
        }
        super.onDestroy();
    }

    void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }
}
