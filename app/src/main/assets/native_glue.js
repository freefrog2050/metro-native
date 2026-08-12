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

  // ---- 原生回传：收到当前站索引，驱动提醒 ----
  // 提醒媒体（弹窗/震动/铃声/语音）一律交给原生 TrackService.fireAlert 处理，
  // 这样即使 App 在后台/锁屏也能可靠触达。
  window.__nativeProgress = function (idx) {
    if (!state.nativeMode) return;
    state.tripIdx = idx;
    try { renderProgress(); } catch (e) {}
    try { updateTripUI(); } catch (e) {}

    var alertPoints = (typeof getAlertPoints === 'function') ? getAlertPoints() : [];
    var allowPre = state.reminders.timing !== 'arrive';
    var allowArrive = state.reminders.timing !== 'pre';
    for (var a = 0; a < alertPoints.length; a++) {
      var ap = alertPoints[a];
      if (allowPre && !state.preFired.has(ap.stationName) && state.tripIdx === ap.preIdx) {
        state.preFired.add(ap.stationName);
        if (window.MetroNative) MetroNative.fireAlert(ap.stationName, ap.isFinal ? 1 : 0, ap.isFinal ? 'pre_final' : 'pre_transfer');
      }
      if (allowArrive && !state.arriveFired.has(ap.stationName) && state.tripIdx >= ap.arriveIdx) {
        state.arriveFired.add(ap.stationName);
        if (window.MetroNative) MetroNative.fireAlert(ap.stationName, ap.isFinal ? 1 : 0, ap.isFinal ? 'arrive' : 'transfer');
        if (ap.isFinal) setTimeout(endTrip, 3500);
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

  // ---- 原生状态回传：相位/GPS卫星/基站/是否在动 ----
  window.__nativeStatus = function (st) {
    if (!st) return;
    try {
      var bar = document.getElementById('nativeStatus');
      if (!bar) {
        bar = document.createElement('div');
        bar.id = 'nativeStatus';
        bar.style.cssText = 'position:fixed;left:0;right:0;bottom:0;z-index:9999;background:#222;color:#fff;' +
          'font-size:12px;padding:6px 10px;display:flex;justify-content:space-between;gap:8px;flex-wrap:wrap;';
        (document.body || document.documentElement).appendChild(bar);
      }
      var phaseTxt = st.phase === 'waiting' ? '等待发车'
        : (st.phase === 'running' ? '行程中·定位'
        : (st.phase === 'estimating' ? '估算中·惯性推算' : '已到达'));
      var gpsTxt = st.hasGps ? ('GPS卫星 ' + (st.gpsSats || 0)) : 'GPS无信号';
      var cellTxt = st.cellAvail ? ('基站 ' + (st.cell || '无')) : '基站不可用';
      var moveTxt = st.moving ? '● 移动中' : '○ 静止';
      var di = st.idx | 0;
      var html = '<span>状态：' + phaseTxt + '</span><span>' + gpsTxt + '</span><span>' + cellTxt + '</span><span>' + moveTxt + '</span>';
      if (!st.bgLoc) html += '<span style="color:#ff8a65;">缺后台定位权限</span>';
      if (di === (state.tripStations ? state.tripStations.length - 2 : -1))
        html += '<span style="color:#ffd54f;">终点站请到站后点“校正”确认</span>';
      if (st.phase === 'waiting') {
        if (st.waitHint) html += '<span style="color:#ffb74d;">未检测到发车信号</span>';
        html += '<span id="forceDepartBtn" style="color:#4fc3f7;text-decoration:underline;">确认已发车</span>';
      }
      bar.innerHTML = html;

      // 等待发车：手动确认按钮（检测器失效时的回退）
      if (st.phase === 'waiting') {
        var btn = document.getElementById('forceDepartBtn');
        if (btn && !btn._bound) {
          btn._bound = true;
          btn.onclick = function () {
            if (window.MetroNative) MetroNative.forceDepart();
            btn.textContent = '已发车…';
          };
        }
      }

      // 覆盖页面内“当前/下一站”状态行（替换 PWA 残留的“基站无信号”）
      var ns = document.getElementById('nextStationLine');
      if (ns && state.tripStations) {
        var allSt = state.tripStations;
        var di = st.idx | 0;
        var nxt = (di + 1) < allSt.length ? allSt[di + 1] : '终点';
        ns.innerHTML = '<div style="text-align:center;font-size:13px;color:#6b8e6d;">当前：' + (allSt[di] || '') +
          ' ｜ 下一站：' + nxt + '</div>' +
          '<div style="display:flex;justify-content:center;gap:10px;margin-top:4px;font-size:10px;color:#999;">' +
          '<span>' + phaseTxt + '</span><span>' + gpsTxt + '</span><span>' + cellTxt + '</span><span>' + moveTxt + '</span></div>';
      }
    } catch (e) {}
  };
})();
