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
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.location.GnssStatus;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.media.AudioAttributes;
import android.media.Ringtone;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.speech.tts.TextToSpeech;
import android.telephony.CellInfo;
import android.telephony.CellInfoGsm;
import android.telephony.CellInfoLte;
import android.telephony.CellInfoNr;
import android.telephony.CellInfoWcdma;
import android.telephony.CellSignalStrength;
import android.telephony.PhoneStateListener;
import android.telephony.TelephonyManager;
import android.text.TextUtils;
import android.util.Log;

import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.List;

/**
 * 前台跟踪服务（真后台保活）：
 *  - 三阶段状态机：WAITING（等待发车）→ RUNNING（行程中·有信号定位）/ ESTIMATING（估算中·无信号）→ ARRIVED（到达）
 *  - 三源融合定位：GPS(LocationManager+GnssStatus) + 惯性(线性加速度，检测列车持续振动) + 基站小区
 *      · 点“开始行程”后进入 WAITING，只有检测到“车真的动了”（持续振动/ GPS 位移/ 基站切换）才发车
 *        ——排除手持抖动、单次点击造成的误触发；考虑进站停靠停车时间，不会一开就跑
 *      · 无信号（深层地下、华为拦回调）时绝不假装定位，明确标记为“估算中(无信号)”，按时刻表推算
 *        并提供“确认已发车”“前一站手动确认”兜底，避免“假行程”乱跳站
 *      · 基站检测：onCellInfoChanged 回调 + 每 5 秒 getAllCellInfo 轮询兜底（华为机型必须）
 *  - 到站 / 换乘 / 即将到达：弹前台全屏窗（后台也弹）+ 震动 + 铃声(ALARM) + 语音播报
 *  - 实时把状态(阶段/是否真定位/GPS卫星/基站/移动/后台定位权限)回传给 UI
 */
public class TrackService extends Service {

    public static final String ACTION_START = "com.metro.reminder.START";
    public static final String ACTION_STOP = "com.metro.reminder.STOP";

    private static final String CH_TRACK = "trip_track";     // 常驻通知（低优）
    private static final String CH_ALERT = "trip_alert";     // 提醒通知（高优，可穿透勿扰）
    private static final int NOTIF_ID = 1;
    private static final int ALERT_ID = 2;

    private static final long TICK_MS = 1000;
    private static final long CELL_POLL_MS = 5000;           // 小区轮询兜底（华为机型必需）
    private static final long DWELL_MS = 6000;               // 小区需稳定停留时长才算一次切换
    private static final float AVG_SEG_M = 1300f;            // 平均站距(米)，用于 GPS 位移换算站序
    private static final long MIN_HANDOVER_GAP_MS = 40000;  // 基站相邻过站最小间隔(防站台多小区/行驶多小区连过站)
    private static final long STOP_HOLD_MS = 3000;          // 持续无强振动多久判定列车"停稳"(到站)
    private static final long MIN_TRAVEL_MS = 30000;        // 两站间最短可信行驶时间(防区间中途误判到站)
    private static final int PHASE_WAITING = 0;
    private static final int PHASE_RUNNING = 1;
    private static final int PHASE_ESTIMATING = 2;
    private static final int PHASE_ARRIVED = 3;

    public interface ProgressListener {
        void onProgress(int idx);
    }

    /** 状态回传给 UI（JSON 字符串） */
    public interface StatusListener {
        void onStatus(String json);
    }

    private final IBinder binder = new LocalBinder();
    public class LocalBinder extends Binder {
        TrackService getService() { return TrackService.this; }
    }

    private ProgressListener listener;
    private StatusListener statusListener;
    private final Handler handler = new Handler(Looper.getMainLooper());

    // 行程数据
    private String[] stations;
    private int displayIndex = 0;
    private int lastIndex = 0;
    private boolean running = false;
    private int phase = PHASE_WAITING;
    private long waitStart = 0;

    private EtaEngine eta;
    private long lastHandoverTs = 0;   // 上次基站过站时刻，用于最小间隔保护

    // 基站
    private TelephonyManager tm;
    private String lastServingCell = null;
    private String pendingCell = null;
    private long pendingSince = 0;
    private boolean cellAvailable = false;

    // GPS
    private LocationManager lm;
    private int gpsSats = 0;
    private boolean hasGps = false;
    private boolean hasGpsFix = false;
    private float lastSpeed = 0;
    private Location lastLoc = null;
    private float gpsDist = 0;            // 自发车起累计位移(米)
    private long lastGpsTs = 0;

    // 惯性
    private SensorManager sm;
    private boolean inertiaMoving = false;
    private long inertiaPulseTs = 0;       // 最近一次加速脉冲
    private int inertiaSpikes = 0;         // 去抖后的脉冲计数（列车持续振动累计）
    private long inertiaRunStart = 0;      // 连续振动起始时刻
    // 惯性驱动站点（无信号估算模式）：实测列车"走/停"以对齐站点索引
    private long lastStrongVibTs = 0;      // 最近一次强振动（列车运动）时刻
    private boolean trainStopped = false;  // 最近一次判定：列车已停稳(到站)
    private boolean trainEverMoved = false;
    private long lastStationTs = 0;        // 最近一次站点对齐时刻(防区间中途误判)

    // 媒体
    private Vibrator vibrator;
    private TextToSpeech tts;

    private boolean moving = false;

    @Override
    public IBinder onBind(Intent intent) { return binder; }

    public void setProgressListener(ProgressListener l) { this.listener = l; }
    public void setStatusListener(StatusListener l) { this.statusListener = l; }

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

            eta = new EtaEngine(seg, 35000);   // 每站停靠约 35s，进站停车期间显示该站不超前
            displayIndex = 0;
            lastIndex = stations.length - 1;
            phase = PHASE_WAITING;
            waitStart = System.currentTimeMillis();
            running = true;

            createChannels();
            initMedia();
            startForeground(NOTIF_ID, buildTrackNotification());

            setupCell();
            setupGps();
            setupInertia();

            pushStatus();
            handler.post(tick);
        } catch (JSONException e) {
            Log.e("TrackService", "initTrip parse error", e);
        }
    }

    // ===================== 等待发车 / 推进 主循环 =====================

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            updateMoving();

            if (phase == PHASE_WAITING) {
                // 只有检测到“车真的动了”才发车；无信号时不自动按时刻表起算，避免“假行程”
                if (checkDepart()) depart();
            } else if (phase == PHASE_RUNNING || phase == PHASE_ESTIMATING) {
                if (phase == PHASE_ESTIMATING) driveByInertia();   // 无信号：惯性实测"停/走"实时对齐站点
                int fused = fusedIndex();
                if (fused != displayIndex && fused <= lastIndex) {
                    displayIndex = fused;
                    push();   // 触发 JS 端的前一站/换乘/到达提醒判定
                }
                // RUNNING 与 ESTIMATING 之间按信号有无自动切换显示
                if (phase == PHASE_RUNNING && !located()) phase = PHASE_ESTIMATING;
                else if (phase == PHASE_ESTIMATING && located()) phase = PHASE_RUNNING;
            }

            pushStatus();
            handler.postDelayed(this, TICK_MS);
        }
    };

    /** 是否检测到“车动了”——多源融合判定（排除手持抖动/站台换小区/单次点击） */
    private boolean checkDepart() {
        long now = System.currentTimeMillis();
        boolean gpsMove = hasGpsFix && (now - lastGpsTs < 5000) && (lastSpeed > 2.2f || gpsDist > 45f);
        // 惯性：需连续多次脉冲（≥4 次、持续 ≥2.5s），列车起步是持续振动，单击/抖动手机会被排除
        boolean inertiaMove = inertiaMoving && inertiaSpikes >= 4
                && (inertiaRunStart > 0 && now - inertiaRunStart > 2500);
        // 基站小区切换只能作为“车在动”的佐证，不能单独成立——
        // 站台等待时手机也会在多个小区间切换，单独用它会误发车/误过站
        boolean cellMove = pendingCell != null && (now - pendingSince >= DWELL_MS)
                && !TextUtils.equals(pendingCell, lastServingCell) && (inertiaMoving || gpsMove);
        return gpsMove || inertiaMove || cellMove;
    }

    private void depart() {
        if (phase == PHASE_RUNNING || phase == PHASE_ESTIMATING) return;
        phase = located() ? PHASE_RUNNING : PHASE_ESTIMATING;
        eta.resyncTo(0, System.currentTimeMillis());
        gpsDist = 0;
        lastLoc = null;
        pendingCell = null;
        pendingSince = 0;
        lastHandoverTs = 0;
        trainStopped = false;
        trainEverMoved = true;
        lastStationTs = System.currentTimeMillis();
        Log.i("TrackService", "depart -> " + (phase == PHASE_RUNNING ? "RUNNING" : "ESTIMATING"));
    }

    /** 手动确认已发车（UI 按钮回退方案，防止检测器失效永远卡在等待） */
    public void forceDepart() {
        if (phase == PHASE_WAITING) depart();
    }

    /** ETA 先验 + GPS 位移交叉验证，融合站序 */
    private int fusedIndex() {
        int etaIdx = eta.currentIndex();
        if (hasGpsFix && gpsDist > 150f) {
            // GPS 真有信号：ETA 先验 + GPS 位移交叉验证
            int gpsIdx = Math.round(gpsDist / AVG_SEG_M);
            return Math.min(Math.round(etaIdx * 0.6f + gpsIdx * 0.4f), lastIndex);
        }
        if (cellAvailable && lastServingCell != null) {
            // 有基站信号：ETA 先验为主，基站 handover 已另行 resync 锚定到真实站序
            return Math.min(etaIdx, lastIndex);
        }
        // 纯估算(无信号)：显示完全由惯性实测驱动，禁止随死时刻表自行超前
        return Math.min(displayIndex, lastIndex);
    }

    private boolean located() {
        return hasGpsFix || (cellAvailable && lastServingCell != null);
    }

    private void updateMoving() {
        long now = System.currentTimeMillis();
        boolean gpsMove = hasGpsFix && (now - lastGpsTs < 5000) && (lastSpeed > 1.5f);
        boolean inertiaMove = inertiaMoving && (now - inertiaPulseTs < 4000);
        this.moving = gpsMove || inertiaMove
                || (pendingCell != null && (now - pendingSince >= DWELL_MS)
                && !TextUtils.equals(pendingCell, lastServingCell));
    }

    // ===================== 基站小区 =====================

    private void setupCell() {
        tm = (TelephonyManager) getSystemService(Context.TELEPHONY_SERVICE);
        if (tm == null) return;
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                tm.listen(cellListener, PhoneStateListener.LISTEN_CELL_INFO);
            } catch (Exception e) {
                Log.e("TrackService", "listen cell", e);
            }
        }
        // 轮询兜底：华为等机型 onCellInfoChanged 不回调，主动 getAllCellInfo 探测切换
        handler.postDelayed(cellPoll, CELL_POLL_MS);
    }

    /** 每 CELL_POLL_MS 主动拉一次小区信息（弥补回调缺失） */
    private final Runnable cellPoll = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            if (tm != null && Build.VERSION.SDK_INT >= 29 &&
                    ContextCompat.checkSelfPermission(TrackService.this, Manifest.permission.ACCESS_FINE_LOCATION)
                            == PackageManager.PERMISSION_GRANTED) {
                try { onCells(tm.getAllCellInfo()); } catch (Exception e) { Log.e("TrackService", "poll cell", e); }
            }
            handler.postDelayed(this, CELL_POLL_MS);
        }
    };

    private final PhoneStateListener cellListener = new PhoneStateListener() {
        @Override
        public void onCellInfoChanged(List<CellInfo> cellInfo) { onCells(cellInfo); }
    };

    private void onCells(List<CellInfo> list) {
        if (list == null || list.isEmpty()) return;
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) return;

        cellAvailable = true;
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
        if (TextUtils.equals(best, lastServingCell)) { pendingCell = null; return; }

        if (pendingCell == null || !TextUtils.equals(pendingCell, best)) {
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

    /**
     * 基站切换 → 过一站（仅在行程中校正 ETA）。
     * 关键修正：只有在列车确实“在行驶”(移动中) 时，才把切换当作过站证据；
     * 站台静止等待时的小区切换一律忽略，否则还没上车就走过好几站。
     * 另加最小站间间隔保护，避免一个站间内多小区连过。
     */
    private void onHandover() {
        if (!running || (phase != PHASE_RUNNING && phase != PHASE_ESTIMATING)) return;
        long now = System.currentTimeMillis();
        if (now - lastHandoverTs < MIN_HANDOVER_GAP_MS) return;
        if (!moving && !inertiaMoving) return;   // 静止（站台等待）不计数
        int ni = Math.min(displayIndex + 1, lastIndex);
        if (ni != displayIndex) {
            displayIndex = ni;
            lastHandoverTs = now;
            eta.resyncTo(displayIndex, now);
            push();
        }
    }

    /**
     * 无信号（估算）模式：用线性加速度传感器实测列车"走/停"来对齐站点索引。
     *  - 列车持续强振动 => 行驶中；振动消失并持续 STOP_HOLD_MS => 判定"已停稳"= 到达下一站
     *  - 停稳后再次强振动 => 判定"离站"= 离开当前站，重新锚定时刻表从该站起算
     * 这样显示跟随真实停车/出站，不再落后于死时刻表 —— 这正是此前
     * "已到站却显示途中、已开动才显示到这站"的根因（旧版惯性只点亮状态点，从不驱动站点）。
     */
    private void driveByInertia() {
        long now = System.currentTimeMillis();
        boolean strongNow = (now - lastStrongVibTs) < 1500;   // 1.5s 内有强振动 => 列车正在动
        if (strongNow) {
            if (trainStopped && displayIndex < lastIndex) {
                // 由停稳恢复振动 => 列车离站，重新锚定时刻表(防止死表继续按原速推进)
                trainStopped = false;
                lastStationTs = now;
                eta.resyncTo(displayIndex, now);
            }
        } else {
            // 持续无强振动：已行驶足够时间 => 列车停稳 => 到达下一站
            if (!trainStopped && trainEverMoved && displayIndex < lastIndex
                    && (now - lastStationTs) > MIN_TRAVEL_MS) {
                trainStopped = true;
                displayIndex = Math.min(displayIndex + 1, lastIndex);
                lastStationTs = now;
                eta.resyncTo(displayIndex, now);
                push();   // 触发到站 / 换乘 / 终点 提醒
            }
        }
    }

    // ===================== GPS =====================

    private void setupGps() {
        lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) return;
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) return;
        try {
            if (Build.VERSION.SDK_INT >= 24) {
                lm.registerGnssStatusCallback(gnssCallback, handler);
            }
        } catch (Exception e) { Log.e("TrackService", "gnss", e); }
        try {
            if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000, 0, gpsListener, Looper.getMainLooper());
                hasGps = true;
            }
        } catch (Exception e) { Log.e("TrackService", "gps req", e); }
    }

    private final GnssStatus.Callback gnssCallback = new GnssStatus.Callback() {
        @Override
        public void onSatelliteStatusChanged(GnssStatus status) {
            gpsSats = status.getSatelliteCount();
            hasGps = gpsSats > 0;
        }
    };

    private final LocationListener gpsListener = new LocationListener() {
        @Override
        public void onLocationChanged(Location loc) {
            if (loc == null) return;
            hasGpsFix = true;
            if (loc.hasSpeed()) lastSpeed = loc.getSpeed();
            if (lastLoc != null) gpsDist += lastLoc.distanceTo(loc);
            lastLoc = loc;
            lastGpsTs = System.currentTimeMillis();
        }
        @Override public void onStatusChanged(String provider, int status, android.os.Bundle extras) {}
        @Override public void onProviderEnabled(String provider) { hasGps = true; }
        @Override public void onProviderDisabled(String provider) { hasGps = false; }
    };

    // ===================== 惯性（线性加速度） =====================

    private void setupInertia() {
        sm = (SensorManager) getSystemService(Context.SENSOR_SERVICE);
        if (sm == null) return;
        Sensor acc = sm.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION);
        if (acc != null) {
            try { sm.registerListener(sensorListener, acc, SensorManager.SENSOR_DELAY_NORMAL); } catch (Exception e) {}
        }
    }

    private final SensorEventListener sensorListener = new SensorEventListener() {
        @Override
        public void onSensorChanged(SensorEvent e) {
            if (e.sensor.getType() == Sensor.TYPE_LINEAR_ACCELERATION) {
                float x = e.values[0], y = e.values[1], z = e.values[2];
                float mag = (float) Math.sqrt(x * x + y * y + z * z);
                long now = System.currentTimeMillis();
                if (mag > 1.5f) {
                    // 去抖：同一段连续振动累计为多次脉冲（列车持续振动会不断触发）
                    if (now - inertiaPulseTs > 300) {
                        inertiaSpikes++;
                        if (inertiaRunStart == 0) inertiaRunStart = now;
                    }
                    inertiaPulseTs = now;
                    lastStrongVibTs = now;
                    inertiaMoving = true;
                } else if (now - inertiaPulseTs > 3000) {
                    inertiaSpikes = 0;
                    inertiaRunStart = 0;
                    inertiaMoving = false;
                }
            }
        }
        @Override public void onAccuracyChanged(Sensor sensor, int accuracy) {}
    };

    // ===================== 提醒（弹窗+震动+铃声+语音） =====================

    public void fireAlert(String stationName, int isFinal, String type) {
        String title;
        if ("pre_transfer".equals(type) || "pre_final".equals(type)) title = "即将到达";
        else if ("transfer".equals(type)) title = "换乘站";
        else if ("arrive".equals(type)) title = "已到站";
        else title = "提醒";

        showAlertNotification(title, stationName, isFinal == 1);
        vibrate();
        playRingtone();
        speak(title + (stationName == null ? "" : (" " + stationName + " 站")));
    }

    private void showAlertNotification(String title, String station, boolean isFinal) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        Intent ai = new Intent(this, AlertActivity.class);
        ai.putExtra("title", title);
        ai.putExtra("station", station == null ? "" : station);
        ai.putExtra("isFinal", isFinal);
        PendingIntent fpi = PendingIntent.getActivity(this, ALERT_ID,
                ai, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification n = new NotificationCompat.Builder(this, CH_ALERT)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title)
                .setContentText((station == null ? "" : station + " 站") + (isFinal ? " · 请下车" : ""))
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setFullScreenIntent(fpi, true)        // 后台/锁屏也弹全屏窗
                .setAutoCancel(true)
                .setDefaults(NotificationCompat.DEFAULT_VIBRATE)
                .setOngoing(false)
                .build();
        nm.notify(ALERT_ID, n);
    }

    private void vibrate() {
        if (vibrator == null) return;
        long[] pattern = {0, 400, 200, 400, 200, 700};
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                vibrator.vibrate(VibrationEffect.createWaveform(pattern, -1));
            } else {
                vibrator.vibrate(pattern, -1);
            }
        } catch (Exception e) { Log.e("TrackService", "vibrate", e); }
    }

    private void playRingtone() {
        try {
            Uri uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM);
            if (uri == null) uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
            Ringtone r = RingtoneManager.getRingtone(this, uri);
            if (r != null) {
                r.setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build());
                r.play();
            }
        } catch (Exception e) { Log.e("TrackService", "ringtone", e); }
    }

    private void speak(String text) {
        if (tts == null) return;
        try {
            if (Build.VERSION.SDK_INT >= 21) {
                tts.speak(text, android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "alert");
            } else {
                tts.speak(text, android.speech.tts.TextToSpeech.QUEUE_FLUSH, null);
            }
        } catch (Exception e) { Log.e("TrackService", "tts", e); }
    }

    private void initMedia() {
        // 震动
        if (Build.VERSION.SDK_INT >= 31) {
            VibratorManager vm = (VibratorManager) getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
            if (vm != null) vibrator = vm.getDefaultVibrator();
        } else {
            vibrator = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
        }
        // 语音
        try {
            tts = new TextToSpeech(this, status -> {
                if (status == android.speech.tts.TextToSpeech.SUCCESS && tts != null) {
                    tts.setLanguage(java.util.Locale.CHINA);
                    if (Build.VERSION.SDK_INT >= 21) {
                        tts.setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_ALARM)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build());
                    }
                }
            });
        } catch (Exception e) { Log.e("TrackService", "tts init", e); }
    }

    // ===================== 由 JS 桥调用 =====================

    public void resync(int idx) {
        if (idx < 0) idx = 0;
        if (idx > lastIndex) idx = lastIndex;
        displayIndex = idx;
        if (phase == PHASE_RUNNING || phase == PHASE_ESTIMATING) eta.resyncTo(idx, System.currentTimeMillis());
        push();
    }

    public void advanceManual() { onHandover(); }

    public void stopTracking() {
        running = false;
        phase = PHASE_ARRIVED;
        handler.removeCallbacks(tick);
        handler.removeCallbacks(cellPoll);
        if (tm != null) {
            try { tm.listen(cellListener, PhoneStateListener.LISTEN_NONE); } catch (Exception ignored) {}
        }
        if (lm != null) {
            try { lm.removeUpdates(gpsListener); } catch (Exception ignored) {}
            try { if (Build.VERSION.SDK_INT >= 24) lm.unregisterGnssStatusCallback(gnssCallback); } catch (Exception ignored) {}
        }
        if (sm != null) {
            try { sm.unregisterListener(sensorListener); } catch (Exception ignored) {}
        }
        if (tts != null) { try { tts.stop(); tts.shutdown(); } catch (Exception ignored) {} }
        stopForeground(true);
    }

    // ===================== 回传 / 通知 =====================

    private void push() {
        if (listener != null) listener.onProgress(displayIndex);
    }

    private void pushStatus() {
        updateTrackNotification();
        if (statusListener == null) return;
        try {
            long now = System.currentTimeMillis();
            boolean bgLoc = Build.VERSION.SDK_INT < 29 ||
                    ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                            == PackageManager.PERMISSION_GRANTED;
            JSONObject o = new JSONObject();
            o.put("phase", phase == PHASE_WAITING ? "waiting"
                    : (phase == PHASE_RUNNING ? "running"
                    : (phase == PHASE_ESTIMATING ? "estimating" : "arrived")));
            o.put("located", located());
            o.put("bgLoc", bgLoc);
            o.put("waitHint", phase == PHASE_WAITING && (now - waitStart > 20000));
            o.put("idx", displayIndex);
            o.put("cur", currentName());
            o.put("next", nextName());
            o.put("gpsSats", gpsSats);
            o.put("hasGps", hasGps);
            o.put("hasGpsFix", hasGpsFix);
            o.put("cell", lastServingCell == null ? "无" : lastServingCell);
            o.put("cellAvail", cellAvailable);
            o.put("moving", moving);
            statusListener.onStatus(o.toString());
        } catch (JSONException e) { Log.e("TrackService", "status json", e); }
    }

    private String currentName() {
        return displayIndex < stations.length ? stations[displayIndex] : "";
    }
    private String nextName() {
        return (displayIndex + 1) < stations.length ? stations[displayIndex + 1] : "终点";
    }

    private Notification buildTrackNotification() {
        createChannels();
        Intent i = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE);
        String phaseTxt = phase == PHASE_WAITING ? "等待发车…"
                : (phase == PHASE_RUNNING ? "行程中·定位"
                : (phase == PHASE_ESTIMATING ? "估算中·无信号" : "已到达"));
        return new NotificationCompat.Builder(this, CH_TRACK)
                .setContentTitle("地铁提醒 · " + phaseTxt)
                .setContentText("当前：" + currentName() + "   下一站：" + nextName())
                .setSmallIcon(R.drawable.ic_notification)
                .setContentIntent(pi)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .build();
    }

    private void updateTrackNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTIF_ID, buildTrackNotification());
    }

    private void createChannels() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (nm.getNotificationChannel(CH_TRACK) == null) {
                NotificationChannel c = new NotificationChannel(CH_TRACK, "行程跟踪", NotificationManager.IMPORTANCE_LOW);
                nm.createNotificationChannel(c);
            }
            if (nm.getNotificationChannel(CH_ALERT) == null) {
                NotificationChannel ca = new NotificationChannel(CH_ALERT, "到站提醒", NotificationManager.IMPORTANCE_HIGH);
                ca.setBypassDnd(true);                       // 尽力穿透勿扰
                ca.enableVibration(true);
                ca.setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM),
                        new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build());
                nm.createNotificationChannel(ca);
            }
        }
    }

    @Override
    public void onDestroy() {
        stopTracking();
        super.onDestroy();
    }
}
