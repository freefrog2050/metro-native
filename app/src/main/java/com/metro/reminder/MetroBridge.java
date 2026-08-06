package com.metro.reminder;

import android.webkit.JavascriptInterface;

/**
 * JS 桥：WebView 里的页面通过 window.MetroNative 调用原生方法。
 * 所有方法都在主线程调用，转发给 MainActivity。
 */
public class MetroBridge {

    private final MainActivity activity;

    public MetroBridge(MainActivity activity) {
        this.activity = activity;
    }

    @JavascriptInterface
    public void startTrip(String json) {
        activity.startTrip(json);
    }

    @JavascriptInterface
    public void stopTrip() {
        activity.stopTrip();
    }

    @JavascriptInterface
    public void resync(int idx) {
        activity.resync(idx);
    }

    @JavascriptInterface
    public void advanceManual() {
        activity.advanceManual();
    }
}
