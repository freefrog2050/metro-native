package com.metro.reminder;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.telephony.CellInfo;
import android.telephony.CellInfoGsm;
import android.telephony.CellInfoLte;
import android.telephony.CellInfoNr;
import android.telephony.CellInfoWcdma;
import android.telephony.CellSignalStrength;
import android.telephony.PhoneStateListener;
import android.telephony.TelephonyManager;
import android.util.Log;

import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.List;

/**
 * 前台跟踪服务：
 *  - 常驻通知（保活，切后台/锁屏也不被杀）
 *  - 读取服务基站小区（Cell Identity），检测"小区切换"→ 视为过一站
 *  - 同时跑 ETA 时刻表引擎做先验；小区切换用来校正时间漂移
 *  - 进度回传给 MainActivity → WebView（驱动原有提醒/校验 UI）
 *  - 进度也写进常驻通知，后台时也能看到当前/下一站
 */
public class TrackService extends Service {

    public static final String ACTION_START = "com.metro.reminder.START";
    public static final String ACTION_STOP = "com.metro.reminder.STOP";

    private static final String CHANNEL = "trip_track";
    private static final int NOTIF_ID = 1;
    private static final long TICK_MS = 1000;          // ETA 刷新间隔
    private static final long CELL_POLL_MS = 5000;     // 小区轮询间隔（回调不可靠时的兜底）
    private static final long DWELL_MS = 6000;         // 小区需稳定停留多久才算一次切换

    public interface ProgressListener {
        void onProgress(int idx);
    }

    private final IBinder binder = new LocalBinder();
    public class LocalBinder extends Binder {
        TrackService getService() { return TrackService.this; }
    }

    private ProgressListener listener;
    private TelephonyManager tm;
    private EtaEngine eta;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private String[] stations;
    private int displayIndex = 0;
    private int lastIndex = 0;
    private boolean running = false;

    // 小区切换"稳定停留"判定
    private String pendingCell = null;
    private long pendingSince = 0;
    private String lastServingCell = null;
    private int cellPollCount = 0;

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    public void setProgressListener(ProgressListener l) {
        this.listener = l;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopTracking();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (intent != null && ACTION_START.equals(intent.getAction())) {
            String json = intent.getStringExtra("trip");
            if (json != null) initTrip(json);
        }
        return START_STICKY;
    }

    private void initTrip(String json) {
        try {
            JSONObject o = new JSONObject(json);
            JSONArray arr = o.getJSONArray("stations");
            stations = new String[arr.length()];
            for (int i = 0; i < arr.length(); i++) stations[i] = arr.getString(i);

            JSONArray durs = o.optJSONArray("durations");
            long[] seg = new long[Math.max(1, stations.length - 1)];
            if (durs != null) {
                for (int i = 0; i < seg.length && i < durs.length(); i++) seg[i] = durs.getLong(i);
            } else {
                for (int i = 0; i < seg.length; i++) seg[i] = 150000;
            }

            eta = new EtaEngine(seg);
            eta.resyncTo(0, System.currentTimeMillis());
            displayIndex = 0;
            lastIndex = stations.length - 1;
            running = true;

            startForeground(NOTIF_ID, buildNotification(currentName(), nextName()));
            setupCell();
            handler.post(tick);
        } catch (JSONException e) {
            Log.e("TrackService", "initTrip parse error", e);
        }
    }

    // ===== 基站小区 =====

    private void setupCell() {
        tm = (TelephonyManager) getSystemService(Context.TELEPHONY_SERVICE);
        if (tm == null) return;
        // LISTEN_CELL_INFO 仅 Android 10+ 存在；旧系统靠 tick 里的 getAllCellInfo 轮询兜底
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                tm.listen(cellListener, PhoneStateListener.LISTEN_CELL_INFO);
            } catch (Exception e) {
                Log.e("TrackService", "listen cell", e);
            }
        }
    }

    private final PhoneStateListener cellListener = new PhoneStateListener() {
        @Override
        public void onCellInfoChanged(List<CellInfo> cellInfo) {
            onCells(cellInfo);
        }
    };

    /** 从小区列表里挑出"当前服务小区"（已注册 + 信号最强） */
    private void onCells(List<CellInfo> list) {
        if (list == null || list.isEmpty()) return;
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) return;

        String best = null;
        int bestDbm = -999;
        for (CellInfo ci : list) {
            if (!ci.isRegistered()) continue;
            CellSignalStrength ss = ci.getCellSignalStrength();
            int dbm = ss.getDbm();
            if (dbm > bestDbm) { bestDbm = dbm; best = cellKey(ci); }
        }
        if (best == null) return;

        long now = System.currentTimeMillis();
        if (best.equals(lastServingCell)) { pendingCell = null; return; }

        // 需稳定停留 DWELL_MS 才确认一次切换，避免邻区抖动误判
        if (pendingCell == null || !pendingCell.equals(best)) {
            pendingCell = best;
            pendingSince = now;
            return;
        }
        if (now - pendingSince >= DWELL_MS) {
            lastServingCell = best;
            pendingCell = null;
            onHandover();
        }
    }

    private String cellKey(CellInfo ci) {
        try {
            if (ci instanceof CellInfoLte) {
                android.telephony.CellIdentityLte id = ((CellInfoLte) ci).getCellIdentity();
                return "L-" + id.getMccString() + "-" + id.getMncString() + "-" + id.getTac() + "-" + id.getCi();
            } else if (ci instanceof CellInfoWcdma) {
                android.telephony.CellIdentityWcdma id = ((CellInfoWcdma) ci).getCellIdentity();
                return "W-" + id.getLac() + "-" + id.getCid();
            } else if (ci instanceof CellInfoGsm) {
                android.telephony.CellIdentityGsm id = ((CellInfoGsm) ci).getCellIdentity();
                return "G-" + id.getLac() + "-" + id.getCid();
            } else if (ci instanceof CellInfoNr) {
                android.telephony.CellIdentity id = ((CellInfoNr) ci).getCellIdentity();
                if (id instanceof android.telephony.CellIdentityNr) {
                    return "N-" + ((android.telephony.CellIdentityNr) id).getNci();
                }
                return "N-" + id.hashCode();
            }
        } catch (Exception ignored) {}
        return "X-" + ci.getCellConnectionStatus();
    }

    private void onHandover() {
        if (!running) return;
        int ni = Math.min(displayIndex + 1, lastIndex);
        if (ni != displayIndex) {
            displayIndex = ni;
            eta.resyncTo(displayIndex, System.currentTimeMillis());
            push();
        }
    }

    // ===== ETA 主循环 =====

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            int ei = eta.currentIndex();
            if (ei != displayIndex && ei <= lastIndex) {
                displayIndex = ei;
                push();
            }
            // 兜底轮询小区（部分机型 onCellInfoChanged 不触发）；仅 Android 10+ 调用 API29 方法
            cellPollCount++;
            if (Build.VERSION.SDK_INT >= 29 && tm != null && cellPollCount * TICK_MS >= CELL_POLL_MS) {
                cellPollCount = 0;
                try {
                    if (ContextCompat.checkSelfPermission(TrackService.this, Manifest.permission.ACCESS_FINE_LOCATION)
                            == PackageManager.PERMISSION_GRANTED) {
                        onCells(tm.getAllCellInfo());
                    }
                } catch (Exception ignored) {}
            }
            handler.postDelayed(this, TICK_MS);
        }
    };

    // ===== 由 JS 桥调用 =====

    public void resync(int idx) {
        if (idx < 0) idx = 0;
        if (idx > lastIndex) idx = lastIndex;
        displayIndex = idx;
        eta.resyncTo(idx, System.currentTimeMillis());
        push();
    }

    public void advanceManual() {
        onHandover();
    }

    public void stopTracking() {
        running = false;
        handler.removeCallbacks(tick);
        if (tm != null) {
            try { tm.listen(cellListener, PhoneStateListener.LISTEN_NONE); } catch (Exception ignored) {}
        }
        stopForeground(true);
    }

    // ===== 回传 / 通知 =====

    private void push() {
        updateNotification(currentName(), nextName());
        if (listener != null) listener.onProgress(displayIndex);
    }

    private String currentName() {
        return displayIndex < stations.length ? stations[displayIndex] : "";
    }

    private String nextName() {
        return (displayIndex + 1) < stations.length ? stations[displayIndex + 1] : "终点";
    }

    private Notification buildNotification(String cur, String next) {
        createChannel();
        Intent i = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE);
        return new NotificationCompat.Builder(this, CHANNEL)
                .setContentTitle("地铁到站提醒运行中")
                .setContentText("当前：" + cur + "   下一站：" + next)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentIntent(pi)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .build();
    }

    private void updateNotification(String cur, String next) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTIF_ID, buildNotification(cur, next));
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null && nm.getNotificationChannel(CHANNEL) == null) {
                NotificationChannel c = new NotificationChannel(
                        CHANNEL, "行程跟踪", NotificationManager.IMPORTANCE_LOW);
                nm.createNotificationChannel(c);
            }
        }
    }

    @Override
    public void onDestroy() {
        stopTracking();
        super.onDestroy();
    }
}
