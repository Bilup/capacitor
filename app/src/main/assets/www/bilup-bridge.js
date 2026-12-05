/*
 * Bilup 原生桥（Web 侧）
 * ---------------------------------------------------------------------------
 * 契约：
 *   window.Bilup.profile()      → { level, budgetMb, heapClassMb, lowRam, pssMb, crashes }
 *   window.Bilup.save(json)     → boolean（快照落盘成功与否）
 *   window.Bilup.saveBlob(id, fmt, base64) → boolean（上传新素材）
 *   window.Bilup.load()         → string（上次快照，没有则空串）
 *   window.Bilup.pageReady()    → void（页面可交互，看门狗从此刻计时）
 *   window.Bilup.toast(msg)     → void
 *   window.Bilup.openExternal(u)→ void（交给系统浏览器）
 *   window.Bilup.exit(reason)   → void（退出编辑器回首页）
 *   window.Bilup.log(kind, d)   → void（写结构化事件，排障用）
 *   window.Bilup.pss()          → number（当前进程 PSS，MB，取不到为 -1）
 *   window.Bilup.onFlush        → 由页面赋值；宿主返回键时会调用，用于刷快照
 *
 * 两层设计的原因：
 *   原生只暴露 window.BilupNative（同步、原始）。这一层把它包成安全对象 ——
 *   缺桥时不抛异常（浏览器里调试 GUI 也能跑），并对参数做收敛。
 *
 * 心跳必须由**主线程**发出，不能放进 Worker：
 *   看门狗要判断的是"主线程是否被积木死循环卡死"。放 Worker 里的话，
 *   主线程卡死时心跳照跳，看门狗永远不会触发 —— 等于没装。
 */
(function () {
  'use strict';

  var native = window.BilupNative || null;

  var Bilup = {
    available: !!native,
    /** 页面可自行覆盖：宿主返回键/切后台时刷一次快照 */
    onFlush: null,

    profile: function () {
      if (!native) { return { level: 'browser', budgetMb: 0 }; }
      try { return JSON.parse(native.deviceProfile()); } catch (e) { return { level: 'unknown' }; }
    },

    save: function (json) {
      if (!native) { return false; }
      try { return !!native.saveSnapshot(String(json)); } catch (e) { return false; }
    },

    /**
     * 上传"编辑过程中新产生"的素材（画板新增造型、录音）。
     * base64 只用于新素材，已落盘的素材 JSON 侧会跳过，所以膨胀可接受。
     */
    saveBlob: function (assetId, dataFormat, base64) {
      if (!native) { return false; }
      try { return !!native.saveBlob(String(assetId), String(dataFormat), String(base64)); }
      catch (e) { return false; }
    },

    load: function () {
      if (!native) { return ''; }
      try { return native.loadSnapshot() || ''; } catch (e) { return ''; }
    },

    toast: function (msg) {
      if (!native) { return; }
      try { native.toast(String(msg == null ? '' : msg)); } catch (e) {}
    },

    openExternal: function (url) {
      if (!native) { window.open(url, '_blank'); return; }
      try { native.openExternal(String(url)); } catch (e) {}
    },

    exit: function (reason) {
      if (!native) { return; }
      try { native.exitToGuard(String(reason || 'user')); } catch (e) {}
    },

    log: function (kind, detail) {
      if (!native) { return; }
      try { native.logEvent(String(kind), String(detail == null ? '' : detail)); } catch (e) {}
    },

    pss: function () {
      if (!native) { return -1; }
      try { return native.pssMb(); } catch (e) { return -1; }
    }
  };

  window.Bilup = Bilup;

  // 宿主返回键会调它：给页面一个把内存状态刷到磁盘的机会
  window.__bilupFlush = function () {
    try {
      if (typeof Bilup.onFlush === 'function') { return Bilup.onFlush(); }
    } catch (e) {}
    return false;
  };

  if (!native) { return; }

  // ---- 心跳：1s 一次，只在页面可见时发 ----
  var seq = 0;
  setInterval(function () {
    if (document.visibilityState === 'hidden') { return; }
    try { native.beat(); seq++; } catch (e) {}
  }, 1000);

  /*
   * pageReady() 刻意**不在这里自动调用**。
   *
   * 看门狗从 pageReady 那一刻开始计时；如果页面一 load 就报 ready，
   * 打开大作品时主线程要连续忙十几秒解压/解码，会被误判成"卡死"然后重载 ——
   * 变成一个自己把自己拖死的循环。
   *
   * 正确做法：由页面在"真的可以交互"之后调用。
   *   · 占位页 index.html 里直接调；
   *   · 接入 scratch-gui 后由 src/lib/bilup-mobile.js 在 loadProject 完成后调。
   */
  Bilup.pageReady = function () {
    try { native.pageReady(); } catch (e) {}
  };

  // ---- 内存水位自检：编辑 30 分钟才崩的，基本都是泄漏而不是峰值 ----
  setInterval(function () {
    var m = Bilup.pss();
    if (m > 0) { try { native.logEvent('mem_sample', 'pss=' + m); } catch (e) {} }
  }, 60000);
})();
