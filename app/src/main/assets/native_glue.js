/*
 * 原生桥接脚本（仅在有 MetroNative 桥的原生壳里生效）。
 * 作用：复用 PWA 现有全部 UI / 路线 / 提醒 / 前一站校验逻辑，
 * 只把"行程推进"改由原生前台服务驱动（基站小区切换 + ETA 融合）。
 * 在浏览器里（无 MetroNative）本脚本直接 no-op，PWA 行为不变。
 */
(function () {
  if (!window.MetroNative) return;

  var _origStart = window.startTrip;
  var _origEnd = window.endTrip;
  var _origManual = window.advanceStation;
  var _origConfirm = window.confirmVerify;

  // ---- 开始行程：交给原生服务 ----
  window.startTrip = function () {
    if (!window.MetroNative) { if (_origStart) _origStart(); return; }
    if (!state.start || !state.end || state.start.name === state.end.name) return;
    if (!state.plannedPath || state.plannedPath.length === 0) { showToast('无法计算路径'); return; }

    // 先走原 startTrip 完成 UI 初始化（选站区禁用、进度条等）
    if (_origStart) _origStart();
    // 立即停掉原 PWA 的传感器/计时引擎，改由原生驱动
    try { if (window.stopRealPositioning) stopRealPositioning(); } catch (e) {}
    try { if (state.timer) { clearInterval(state.timer); state.timer = null; } } catch (e) {}
    state.nativeMode = true;

    // 构造传给原生服务的载荷：完整站序列 + 各区间典型耗时
    var arr = state.tripStations || [];
    var durs = [];
    try {
      if (window.segTimes) {
        for (var s = 0; s < state.tripSegments.length; s++) {
          var lid = state.tripSegments[s].lineId;
          var n = state.tripSegments[s].stations.length - 1;
          var avg = 150000;
          var st = window.segTimes[lid];
          if (st && st.length) {
            var t = 0; for (var k = 0; k < st.length; k++) t += st[k];
            avg = Math.round(t / st.length);
          }
          for (var j = 0; j < n; j++) durs.push(avg);
        }
      }
    } catch (e) {}
    if (durs.length === 0) for (var i = 0; i < arr.length - 1; i++) durs.push(150000);

    MetroNative.startTrip(JSON.stringify({ stations: arr, durations: durs }));
  };

  // ---- 原生回传：收到当前站索引，驱动提醒/校验 ----
  window.__nativeProgress = function (idx) {
    if (!state.nativeMode) return;
    state.tripIdx = idx;
    try { renderProgress(); } catch (e) {}

    var alertPoints = (typeof getAlertPoints === 'function') ? getAlertPoints() : [];
    var allowPre = state.reminders.timing !== 'arrive';
    var allowArrive = state.reminders.timing !== 'pre';
    for (var a = 0; a < alertPoints.length; a++) {
      var ap = alertPoints[a];
      if (allowPre && !state.preFired.has(ap.stationName) && state.tripIdx === ap.preIdx) {
        state.preFired.add(ap.stationName);
        queueAlert(ap.isFinal ? 'pre_final' : 'pre_transfer', ap.stationName, 2000, ap);
      }
      if (allowArrive && !state.arriveFired.has(ap.stationName) && state.tripIdx >= ap.arriveIdx) {
        state.arriveFired.add(ap.stationName);
        queueAlert(ap.isFinal ? 'arrive' : 'transfer', ap.stationName, ap.isFinal ? 3000 : 2000, ap);
      }
    }
  };

  // ---- 手动"已过一站"：转发给原生 ----
  window.advanceStation = function (manual) {
    if (state.nativeMode && window.MetroNative) { MetroNative.advanceManual(); return; }
    if (_origManual) _origManual(manual);
  };

  // ---- 前一站校验：确认正确/选真实站后，同步原生显示索引 ----
  window.confirmVerify = function (actualIdx) {
    if (_origConfirm) _origConfirm(actualIdx);
    if (state.nativeMode && window.MetroNative) {
      try { MetroNative.resync(actualIdx); } catch (e) {}
    }
  };

  // ---- 结束行程：停掉原生服务 ----
  window.endTrip = function () {
    if (state.nativeMode && window.MetroNative) {
      try { MetroNative.stopTrip(); } catch (e) {}
    }
    if (_origEnd) _origEnd();
  };
})();
