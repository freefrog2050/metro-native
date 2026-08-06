package com.metro.reminder;

/**
 * 时刻表 / 区间耗时引擎（ETA）。
 * 思路：以"某站 + 当时时间戳"为参考点，按各区间典型耗时推算当前应到达第几站。
 * 参考点可由基站小区切换（handover）随时校正，避免时间漂移累积。
 */
public class EtaEngine {

    private final long[] segMs;   // 每个区间耗时（毫秒），长度 = 站数 - 1
    private int refIndex;
    private long refTime;

    public EtaEngine(long[] segMs) {
        this.segMs = (segMs != null && segMs.length > 0) ? segMs : new long[]{150000};
    }

    /** 在某站(idx)发生校正时调用，重置参考点 */
    public void resyncTo(int idx, long nowMs) {
        this.refIndex = Math.max(0, Math.min(idx, segMs.length));
        this.refTime = nowMs;
    }

    /** 当前应到达的站索引（下限 refIndex，上限最后一站） */
    public int currentIndex() {
        long elapsed = System.currentTimeMillis() - refTime;
        int idx = refIndex;
        long acc = 0;
        while (idx < segMs.length && acc + segMs[idx] <= elapsed) {
            acc += segMs[idx];
            idx++;
        }
        return Math.min(idx, segMs.length);
    }
}
