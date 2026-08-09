package com.metro.reminder;

/**
 * 时刻表 / 区间耗时引擎（ETA）。
 * 思路：以"某站 + 当时时间戳"为参考点，按各区间典型耗时推算当前应到达第几站。
 * 参考点可由基站小区切换（handover）随时校正，避免时间漂移累积。
 *
 * 关键修正：每个区间"到站"后有一段站台停靠时间(dwell)，
 * 所以到达某站后需等停靠结束才进入下一区间——这样列车进站停车期间
 * 显示"已到达该站"，不会在停车时就把时刻表往前推（解决"停车后才显示到站"）。
 */
public class EtaEngine {

    private final long[] segMs;   // 每个区间运行耗时（毫秒），长度 = 站数 - 1
    private final long dwellMs;   // 每站站台停靠耗时（毫秒）
    private int refIndex;
    private long refTime;

    public EtaEngine(long[] segMs, long dwellMs) {
        this.segMs = (segMs != null && segMs.length > 0) ? segMs : new long[]{150000};
        this.dwellMs = dwellMs > 0 ? dwellMs : 0;
    }

    /** 在某站(idx)发生校正时调用，重置参考点 */
    public void resyncTo(int idx, long nowMs) {
        this.refIndex = Math.max(0, Math.min(idx, segMs.length));
        this.refTime = nowMs;
    }

    /** 当前应处于的站索引（下限 refIndex，上限最后一站） */
    public int currentIndex() {
        long elapsed = System.currentTimeMillis() - refTime;
        int idx = refIndex;
        long acc = 0;
        while (idx < segMs.length) {
            // 运行到下一站
            if (acc + segMs[idx] > elapsed) return idx;   // 还在去 idx+1 的路上，当前在 idx 站
            acc += segMs[idx];
            idx++;                                        // 到达 idx 站
            if (idx >= segMs.length) break;               // 已到终点站，不再计停靠
            // 在 idx 站停靠
            if (acc + dwellMs > elapsed) return idx;      // 停靠中，当前就在 idx 站
            acc += dwellMs;
        }
        return Math.min(idx, segMs.length);
    }
}
