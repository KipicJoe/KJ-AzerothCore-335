/* KipicJoe 艾泽拉斯 — 前端逻辑 */
(function () {
  'use strict';

  var A = window.Android || {};
  var $ = function (id) { return document.getElementById(id); };
  var curLog = 'worldserver';
  var curItem = null;
  var itemOrig = null;

  /* ── 工具 ── */
  function toast(msg, ms) {
    var t = $('toast');
    t.textContent = msg;
    t.classList.add('on');
    clearTimeout(t._tid);
    t._tid = setTimeout(function () { t.classList.remove('on'); }, ms || 2000);
  }
  function safeCall(name, def) {
    try {
      return (typeof A[name] === 'function') ? A[name]() : def;
    } catch (e) { return def; }
  }
  function parseJSON(s, def) {
    try { return typeof s === 'string' ? JSON.parse(s) : (s || def); }
    catch (e) { return def; }
  }

  /* ── 页面切换 ── */
  function switchPage(p) {
    var i, n;
    var secs = document.querySelectorAll('main section');
    for (i = 0; i < secs.length; i++) secs[i].classList.remove('on');
    var target = $('p-' + p);
    if (target) target.classList.add('on');

    var btns = document.querySelectorAll('nav button');
    for (n = 0; n < btns.length; n++) {
      btns[n].classList.toggle('on', btns[n].getAttribute('data-p') === p);
    }
    if (p === 'logs') refreshLog();
    if (p === 'lua') refreshLua();
  }

  /* ── 状态刷新 ── */
  var ST_TXT = { 0: ['未启动', 'err'], 1: ['启动中…', 'warn'], 2: ['运行中', 'ok'] };
  /* 沙箱：启动链的第 0 步。0 红=未启动 / 1 黄=启动中 / 2 绿=已启动 */
  var ST_SBX = { 0: ['未启动', 'err'], 1: ['启动中…', 'warn'], 2: ['已启动', 'ok'] };

  /* 启动/停止/重启过渡期间为 true：阻止 3 秒一次的轮询把按钮文字刷回去 */
  var uiBusy = false;

  function applyStatus(j) {
    var keys = ['db', 'auth', 'world'], i, k, v, el, m;
    /* ── 第 0 格：沙箱 ── */
    if (j && typeof j.sbx === 'number') {
      var se = $('s-sbx');
      if (se) {
        if (stageT0.sbx != null && j.sbx === 1) {
          /* 正在计时"启动中 Ns"，交给计时器，别把它刷回静态文字 */
        } else if (se.className.indexOf('warn') >= 0 && j.sbx === 1) {
          /* 已经是黄的，保持 */
        } else {
          var sm = ST_SBX[j.sbx] || ST_SBX[0];
          se.textContent = sm[0];
          se.className = 'v ' + sm[1];
        }
      }
      if (typeof paintKjb === 'function') paintKjb(j.sbx, j.db, j.auth, j.world);
    }
    for (i = 0; i < 3; i++) {
      k = keys[i];
      v = (j && typeof j[k] === 'number') ? j[k] : 0;
      el = $('s-' + k);
      m = ST_TXT[v] || ST_TXT[0];
      el.textContent = m[0];
      el.className = 'v ' + m[1];
    }
    var running = j && j.db === 2 && j.auth === 2 && j.world === 2;
    var tb = $('btn-toggle'), rb = $('btn-restart');
    if (!uiBusy && tb) {
      tb.textContent = running ? '停止服务器' : '启动服务器';
      tb.className = running ? 'act danger' : 'act';
      tb.setAttribute('data-run', running ? '1' : '0');
      tb.disabled = false;
    }
    if (rb) rb.disabled = !running;
  }

  function refreshStatus() {
    var j = parseJSON(safeCall('status', '{}'), {});
    applyStatus(j);
    var ip = safeCall('localIp', '');
    if (ip) {
      $('addr').textContent = ip;
      $('d-host').textContent = ip;
    } else {
      $('addr').textContent = '未连接网络';
    }
    var mem = safeCall('memInfo', '');
    if (mem) $('s-mem').textContent = mem;
    /* 在线人数不再定时查库：那是每秒开一个 proot + mariadb 客户端，纯浪费内存和电。
       只在点「停止」时查一次，查到的结果顺带显示出来。 */
  }

  /* ── 启动 / 停止 / 重启 ── */
  /** 过渡状态：锁住主按钮，避免连点 */
  /** 只换文字，保持锁定（用于「等待玩家下线（2 人）」这种会变的提示） */
  function busyLabel(t) {
    var b = $('btn-toggle');
    if (b) b.textContent = t;
  }

  function busyToggle(t) {
    uiBusy = true;
    var b = $('btn-toggle');
    if (b) { b.disabled = true; b.textContent = t; }
    var r = $('btn-restart');
    if (r) r.disabled = true;
  }

  /**
   * 重启 = 先停再起。停止是异步的（世界服要存盘、mariadbd 要关表），
   * 留 6 秒再接启动；并着发会撞上端口未释放、aria_log_control 锁未清除。
   */
  function doRestart() {
    if (!A || typeof A.stopServer !== 'function' || typeof A.startServer !== 'function') {
      toast('桥接未就绪'); return;
    }
    // 第一步：重新探一次本机地址（网络换过之后必须靠这一步把 realmlist 拉回正确值）
    busyLabel('刷新 IP…');
    var ip = '';
    try { ip = A.clearIp ? (A.clearIp() || '') : ''; } catch (e) {}
    if (ip) {
      var a = document.getElementById('addr');
      if (a) a.textContent = ip;
    }
    // 第二步：按同样的门禁停止（只查一次，有人就不让重启）
    busyLabel('检查在线人数…');
    setTimeout(function () {
      checkPlayersThenStop(function () {
        // 第三步：停稳之后再起，启动链路里会再把 realmlist 写一遍
        setTimeout(function () { try { A.startServer(); } catch (e) {} }, 1500);
      });
    }, 300);
  }

  function doStart() {
  try { window.Android.clearEvents(); evLocal = []; evPush('点击启动服务器'); evStartPoll(); } catch (e) {}
    if (typeof A.startServer !== 'function') { toast('桥接未就绪'); return; }
    busyToggle('启动中…');
    /* 沙箱是启动链的第 0 步：点下去第一格立刻进"启动中"，
       真正的绿灯由 Java 侧 bootSandbox() 通过 __stage('sbx','running') 点亮 */
    try { if (typeof window.__stage === 'function') window.__stage('sbx', 'starting'); } catch (e) {}
    try { if (typeof paintKjb === 'function') paintKjb(1, 0, 0, 0); } catch (e) {}
    A.startServer();
    toast('正在启动，请勿切后台');
  }
  /**
   * 停止必须先等在线人数归零。
   * 世界服被 SIGTERM 时会存盘，但如果这时候还有人在地图里，角色数据会停在半路。
   * 人数到 0 之后再等 4 秒 —— 那 4 秒是给「刚退出登录、写库还没落盘」的情况留的。
   */
  function doStop() {
    if (typeof A.stopServer !== 'function') { toast('桥接未就绪'); return; }
    busyToggle('检查在线人数…');
    // 先让「检查在线人数…」这一帧画出来，再去做同步查询（查库要起一次 proot，1~2 秒）
    setTimeout(function () { checkPlayersThenStop(null); }, 60);
  }

  /**
   * 查一次在线人数，不做循环。
   * 有人 → 拒绝停止，把人数显示出来，让用户自己决定等还是踢人；
   * 0 人 → 倒计时 4 秒后自动停（4 秒是给「刚登出、库还没落盘」留的窗口）。
   */
  function checkPlayersThenStop(onStopped) {
    var n = 0, bots = 0;
    try { n = (window.Android && window.Android.onlineCount) ? window.Android.onlineCount() : 0; } catch (e) { n = 0; }
    try { bots = (window.Android && window.Android.onlineBots) ? window.Android.onlineBots() : 0; } catch (e) { bots = 0; }
    if (bots > n) bots = n;

    var on = document.getElementById('s-online');
    if (on) on.textContent = n > 0 ? (n + (bots > 0 ? '（机器人 ' + bots + '·真人 ' + (n - bots) + '）' : '')) : '0';

    /* 停止绝不因为有人在线就被挡下来：那些 20 个「玩家」是 mod-playerbots 的机器人，
       它们在线是常态，挡着就等于永远关不掉。有人在线只做提示，照样停。 */
    if (n > 0) toast('在线 ' + n + ' 人' + (bots > 0 ? '（机器人 ' + bots + '）' : '') + '，强制停服', 3000);
    busyLabel('停止中…');
    setTimeout(function () {
      try { A.stopServer(); } catch (e) {}
      if (typeof onStopped === 'function') setTimeout(onStopped, 8000);
    }, 600);
  }


  /* ── 机器人 ── */
  var MAXBOT = 500;
  function fmtMem(n) {
    var mb = Math.round(n * 15);
    return mb >= 1024 ? ('约 ' + (mb / 1024).toFixed(1) + ' GB') : ('约 ' + mb + ' MB');
  }
  function setBotNum(n) {
    n = Math.max(10, Math.min(MAXBOT, parseInt(n, 10) || 24));
    $('bot-num').textContent = n;
    $('bot-range').value = n;
    $('bot-mem').textContent = fmtMem(n);
    var chips = document.querySelectorAll('.chip[data-n]');
    for (var i = 0; i < chips.length; i++) {
      chips[i].classList.toggle('on', parseInt(chips[i].getAttribute('data-n'), 10) === n);
    }
  }
  function applyBots() {
    var n = parseInt($('bot-num').textContent, 10) || 24;
    if (typeof A.setBots !== 'function') { toast('桥接未就绪'); return; }
    toast('正在写入配置…');
    var r = A.setBots(n);
    toast(r || '已应用', 3000);
  }

  /* ── 装备 ── */
  var STAT_NAMES = {
    0: '—', 1: '生命', 3: '敏捷', 4: '力量', 5: '智力', 6: '精神', 7: '耐力',
    12: '防御等级', 13: '躲闪', 14: '招架', 15: '格挡', 16: '命中', 17: '暴击',
    18: '法术命中', 19: '法术暴击', 20: '急速', 21: '专精', 22: '韧性',
    31: '护甲穿透', 32: '法术强度', 35: '韧性', 36: '急速', 37: '专精',
    38: '攻击强度', 39: '法术强度', 43: '法力回复', 44: '护甲穿透'
  };
  function statOptions(sel) {
    var h = '<option value="0">无</option>';
    var k;
    for (k in STAT_NAMES) {
      if (k === '0') continue;
      h += '<option value="' + k + '"' + (String(sel) === k ? ' selected' : '') + '>' + STAT_NAMES[k] + '</option>';
    }
    return h;
  }
  function renderStats(stats) {
    var h = '', i, s;
    for (i = 0; i < 10; i++) {
      s = (stats && stats[i]) || { type: 0, val: 0 };
      h += '<div class="g2" style="margin-bottom:6px">' +
           '<select data-st="' + i + '">' + statOptions(s.type) + '</select>' +
           '<input type="number" data-sv="' + i + '" value="' + (s.val || 0) + '">' +
           '</div>';
    }
    $('stats').innerHTML = h;
  }
  var TRIGGERS = [[0, '0 使用'], [1, '1 装备'], [2, '2 击中'], [6, '6 学会']];
  function spellRows(d) {
    var h = '', i, id, tr, ch, cd, opts, j;
    for (i = 0; i < 5; i++) {
      id = (d && d['spellid_' + (i + 1)]) || 0;
      tr = (d && d['spelltrigger_' + (i + 1)]) || 0;
      ch = (d && d['spellcharges_' + (i + 1)]) || 0;
      cd = (d && d['spellcooldown_' + (i + 1)] !== undefined) ? d['spellcooldown_' + (i + 1)] : -1;
      opts = '';
      for (j = 0; j < TRIGGERS.length; j++) {
        opts += '<option value="' + TRIGGERS[j][0] + '"' + (String(tr) === String(TRIGGERS[j][0]) ? ' selected' : '') + '>' + TRIGGERS[j][1] + '</option>';
      }
      h += '<div style="display:flex;gap:6px;margin-bottom:6px">' +
           '<input type="number" data-sp="' + (i + 1) + '" value="' + (id || 0) + '" placeholder="技能ID" style="flex:1">' +
           '<select data-st2="' + (i + 1) + '" style="flex:0 0 96px">' + opts + '</select>' +
           '<input type="number" data-sc="' + (i + 1) + '" value="' + (ch || 0) + '" placeholder="次数" style="flex:0 0 72px">' +
           '<input type="number" data-sd="' + (i + 1) + '" value="' + (cd === null ? -1 : cd) + '" placeholder="冷却ms" style="flex:0 0 96px">' +
           '</div>';
    }
    $('spells').innerHTML = h;
  }

  function collectItem() {
    var stats = [], i, sel, val;
    for (i = 0; i < 10; i++) {
      sel = document.querySelector('select[data-st="' + i + '"]');
      val = document.querySelector('input[data-sv="' + i + '"]');
      stats.push({ type: parseInt(sel.value, 10) || 0, val: parseInt(val.value, 10) || 0 });
    }
    var it = {
      entry: curItem ? curItem.entry : 0,
      name: $('f-name').value,
      Quality: parseInt($('f-quality').value, 10) || 0,
      ItemLevel: parseInt($('f-ilvl').value, 10) || 0,
      armor: parseInt($('f-armor').value, 10) || 0,
      MaxDurability: parseInt($('f-dura').value, 10) || 0,
      dmg_min1: parseInt($('f-dmin').value, 10) || 0,
      dmg_max1: parseInt($('f-dmax').value, 10) || 0,
      holy_res: parseInt($('f-holy').value, 10) || 0,
      fire_res: parseInt($('f-fire').value, 10) || 0,
      nature_res: parseInt($('f-nature').value, 10) || 0,
      frost_res: parseInt($('f-frost').value, 10) || 0,
      shadow_res: parseInt($('f-shadow').value, 10) || 0,
      arcane_res: parseInt($('f-arcane').value, 10) || 0,
      RequiredLevel: parseInt($('f-reqlv').value, 10) || 0,
      AllowableClass: parseInt($('f-class').value, 10) || -1,
      stats: stats
    };
    /* 5 个技能槽：spellid_N / spelltrigger_N / spellcharges_N / spellcooldown_N */
    var n, e;
    for (n = 1; n <= 5; n++) {
      e = document.querySelector('input[data-sp="' + n + '"]');
      it['spellid_' + n] = e ? (parseInt(e.value, 10) || 0) : 0;
      e = document.querySelector('select[data-st2="' + n + '"]');
      it['spelltrigger_' + n] = e ? (parseInt(e.value, 10) || 0) : 0;
      e = document.querySelector('input[data-sc="' + n + '"]');
      it['spellcharges_' + n] = e ? (parseInt(e.value, 10) || 0) : 0;
      e = document.querySelector('input[data-sd="' + n + '"]');
      it['spellcooldown_' + n] = e ? (parseInt(e.value, 10) || -1) : -1;
    }
    return it;
  }
  function fillItem(d) {
    curItem = d; itemOrig = JSON.parse(JSON.stringify(d));
    $('item-edit').style.display = 'block';
    $('item-entry').textContent = d.entry;
    $('f-name').value = d.name || '';
    $('f-quality').value = String(d.Quality || 0);
    $('f-ilvl').value = d.ItemLevel || 0;
    $('f-armor').value = d.armor || 0;
    $('f-dura').value = d.MaxDurability || 0;
    $('f-dmin').value = d.dmg_min1 || 0;
    $('f-dmax').value = d.dmg_max1 || 0;
    $('f-holy').value = d.holy_res || 0;
    $('f-fire').value = d.fire_res || 0;
    $('f-nature').value = d.nature_res || 0;
    $('f-frost').value = d.frost_res || 0;
    $('f-shadow').value = d.shadow_res || 0;
    $('f-arcane').value = d.arcane_res || 0;
    $('f-reqlv').value = d.RequiredLevel || 0;
    $('f-class').value = (d.AllowableClass === undefined ? -1 : d.AllowableClass);
    renderStats(d.stats);
    spellRows(d);
  }
  /* 候选列表（全局 findItemCands/pickItem）要用到它，挂到 window 上 */
  window.__fillItem = function (d) { fillItem(d); };

  function findItem() {
    var q = $('item-q').value.trim();
    if (!q) { toast('请输入物品 ID 或名称'); return; }
    if (typeof A.findItem !== 'function') { toast('桥接未就绪'); return; }
    toast('查询中…');
    var d = parseJSON(A.findItem(q), null);
    if (!d || !d.entry) { toast('未找到'); return; }
    fillItem(d);
  }
  function saveItem() {
    if (!curItem) { toast('请先查询物品'); return; }
    if (typeof A.saveItem !== 'function') { toast('桥接未就绪'); return; }
    var d = collectItem();
    toast('保存中…');
    var r = A.saveItem(JSON.stringify(d));
    toast(r || '已保存', 3000);
  }

  /* ── Lua ── */
  function refreshLua() {
    if (typeof A.listLua !== 'function') {
      $('lua-list').innerHTML = '<div class="empty">桥接未就绪</div>';
      return;
    }
    var arr = parseJSON(A.listLua(), []);
    if (!arr || !arr.length) {
      $('lua-list').innerHTML = '<div class="empty">目录为空</div>';
      return;
    }
    var h = '', i, f;
    for (i = 0; i < arr.length; i++) {
      f = arr[i];
      h += '<div class="file"><span class="nm">' + f.name + '</span>' +
           '<span class="sz">' + (f.size || 0) + ' B</span>' +
           '<button class="mini danger" onclick="delLua(\'' + f.name + '\')">删除</button></div>';
    }
    $('lua-list').innerHTML = h;
  }
  window.refreshLua = refreshLua;   // 供全局区调用

  /* ── 日志 ── */
  function refreshLog() {
    if (typeof A.tailLog !== 'function') {
      $('logbox').textContent = '桥接未就绪';
      return;
    }
    var s = A.tailLog(curLog) || '';
    var box = $('logbox');
    var atBottom = box.scrollHeight - box.scrollTop - box.clientHeight < 40;
    box.textContent = s || '(空)';
    if (atBottom) box.scrollTop = box.scrollHeight;
  }

  /* ── 事件绑定 ── */
  function bind() {
    var i, el, els;

    els = document.querySelectorAll('nav button');
    for (i = 0; i < els.length; i++) {
      els[i].addEventListener('click', function () {
        switchPage(this.getAttribute('data-p'));
      });
    }

    var tb = $('btn-toggle');
    if (tb) tb.addEventListener('click', function () {
      if (tb.getAttribute('data-run') === '1') doStop(); else doStart();
    });
    var rb = $('btn-restart');
    if (rb) rb.addEventListener('click', doRestart);

    $('bot-range').addEventListener('input', function () {
      setBotNum(this.value);
    });
    els = document.querySelectorAll('.chip[data-n]');
    for (i = 0; i < els.length; i++) {
      els[i].addEventListener('click', function () {
        setBotNum(this.getAttribute('data-n'));
      });
    }
    $('btn-bots').addEventListener('click', applyBots);

    $('ratio').addEventListener('input', function () {
      var a = parseInt(this.value, 10);
      $('ratio-txt').textContent = a + '% / ' + (100 - a) + '%';
    });

    $('btn-item-find').addEventListener('click', findItemCands);
    $('btn-item-save').addEventListener('click', saveItem);
    $('btn-item-reset').addEventListener('click', function () {
      if (itemOrig) fillItem(JSON.parse(JSON.stringify(itemOrig)));
    });

    els = document.querySelectorAll('.chip[data-log]');
    for (i = 0; i < els.length; i++) {
      els[i].addEventListener('click', function () {
        var b, all = document.querySelectorAll('.chip[data-log]');
        for (b = 0; b < all.length; b++) all[b].classList.remove('on');
        this.classList.add('on');
        curLog = this.getAttribute('data-log');
        refreshLog();
      });
    }
    $('btn-lua-reload').addEventListener('click', function () {
      if (typeof A.reloadEluna === 'function') {
        toast(A.reloadEluna() || '已触发');
      } else { toast('桥接未就绪'); }
    });
  if (window.Android) {
    try { if (Android.freeSpace) { var _fe = $('d-free'); if (_fe) _fe.textContent = Android.freeSpace(); } } catch (e) {}
    try { if (window.__refreshDataState) window.__refreshDataState(); } catch (e) {}
  }
  var ba = document.getElementById('btn-accounts');
  if (ba) ba.addEventListener('click', function () {
    var box = _g('db-diag');
    if (box) { box.style.display = 'block'; box.textContent = '读账号…'; }
    setTimeout(function () {
      var t = '';
      var q = (document.getElementById('acc-q') || {}).value || '';
      try { t = window.Android && window.Android.accounts ? window.Android.accounts(q) : '桥接未就绪'; }
      catch (e) { t = '查询异常: ' + e; }
      if (box) { box.textContent = t; box.style.display = 'block'; }
    }, 30);
  });
  var bd = document.getElementById('btn-dbdiag');
  if (bd) bd.addEventListener('click', function () {
    var box = _g('db-diag');
    if (box) { box.style.display = 'block'; box.textContent = '诊断中…（约 2 秒）'; }
    setTimeout(function () {
      var t = '';
      try { t = window.Android && window.Android.dbDiag ? window.Android.dbDiag() : '桥接未就绪'; }
      catch (e) { t = '诊断异常: ' + e; }
      if (box) { box.textContent = t; box.style.display = 'block'; }
    }, 30);
  });
  var rb = document.getElementById('btn-reg');
  if (rb) rb.addEventListener('click', openReg);
  var bi = document.getElementById('btn-import');
  if (bi) bi.addEventListener('click', function () {
      if (typeof A.importData === 'function') { toast('请选择数据包…'); A.importData(); }
      else { toast('桥接未就绪'); }
    });
  }

  /* ── Java 回调入口 ── */
  // ── 每个服务各自的"启动中已经过了几秒" ──
  // 计时器只在 starting 期间跑，500ms 一跳；全部退出 starting 就自动停表。
  var stageT0 = {}, stageTick = null;

  function stagePaint(k, sec) {
    var el = document.getElementById('s-' + k);
    if (!el) return;
    el.className = 'v warn';
    el.innerHTML = '启动中<span class="tick"> ' + sec + 's</span>';
  }
  function stageEnsureTick() {
    if (stageTick) return;
    stageTick = setInterval(function () {
      var alive = false;
      for (var k in stageT0) {
        if (stageT0[k] == null) continue;
        alive = true;
        stagePaint(k, Math.round((Date.now() - stageT0[k]) / 1000));
      }
      if (!alive) { clearInterval(stageTick); stageTick = null; }
    }, 500);
  }
  window.stageClearAll = function () {
    for (var k in stageT0) stageT0[k] = null;
    if (stageTick) { clearInterval(stageTick); stageTick = null; }
  };

  window.__stage = function (k, v) {
    try { evPush('[' + k + '] ' + v); } catch (e) {}
    var el = document.getElementById('s-' + k);
    if (v === 'starting') {              // 进 starting：起表
      stageT0[k] = Date.now();
      stageEnsureTick();
      stagePaint(k, 0);
      return;
    }
    stageT0[k] = null;                   // 离开 starting：停表
    var txt, cls;
    if (v === 'running') { txt = (k === 'sbx') ? '已启动' : '运行中'; cls = 'ok'; }
    else if (v === 'stopping') { txt = '停止中…'; cls = 'warn'; }
    else { txt = '未启动'; cls = 'err'; }
    if (el) { el.textContent = txt; el.className = 'v ' + cls; }
    /* 方块同步：sbx/db/auth/world 对应第 1~4 格 */
    var ix = { sbx: 0, db: 1, auth: 2, world: 3 }[k];
    if (typeof ix === 'number') {
      kjbState[ix] = (v === 'running') ? 2 : (v === 'starting' || v === 'stopping') ? 1 : 0;
      if (typeof paintKjb === 'function') {
        paintKjb(kjbState[0], kjbState[1], kjbState[2], kjbState[3]);
      }
    }
  };
  window.__done = function (ok) {
    try { evPush('__done(' + ok + ')'); } catch (e) {}
    uiBusy = false;                    // 过渡结束，按钮交还给轮询
    try { window.stageClearAll(); } catch (e0) {}
    try { refreshStatus(); } catch (e) {}
    if (ok) { toast('全部启动完成', 4000); }
    else {
      var e = '';
      try { e = window.Android.startErr() || ''; } catch (x) { }
      if (e) { toast('启动失败，服务端输出如下：', 6000); $('logbox').textContent = e; }
      else { toast('启动失败，查看日志', 5000); }
    }
  };
  window.__stopped = function () {
    try { evPush('__stopped'); } catch (e) {}
    uiBusy = false;
    try { window.stageClearAll(); } catch (e0) {}
    try { refreshStatus(); } catch (e) {}
    toast('服务器已停止', 3000);
  };

  window.__doneOld = function (ok) {
      /* 分离按钮已合并为 btn-toggle，交给 refreshStatus() */
    toast(ok ? '服务器已启动' : '启动失败，查看日志', 3000);
    refreshStatus();
  };
  window.__prootReady = function (ok) {
    var el = $('d-rootfs');
    el.textContent = ok ? '已就绪' : '解压失败';
    el.className = 'v ' + (ok ? 'ok' : 'err');
  };
  window.__status = function (s) {
  if ($("db-expose") && typeof s.expose !== "undefined") $("db-expose").checked = (s.expose === 1);
    applyStatus(parseJSON(s, {}));
  };
  window.__toast = function (m) { toast(m, 2500); };
  /* 导入结果：只按真实状态刷新，不再无条件全标“已导入” */
  ;

  /* 单个包的失败原因，单独一行红字显示 */
  ;

  /* 按目录内容刷新三项状态（不看标志文件，避免半途失败被当成已完成） */
  window.__refreshDataState = function () {
    if (!window.Android) return;
    try {
      var st = JSON.parse(Android.dataState());
      var m = { rootfs: 'd-rootfs', db: 'd-db', data: 'd-map' };
      for (var k in m) {
        var el = $(m[k]);
        if (!el) continue;
        var v = st[k];
        el.textContent = v ? '已导入' : '未导入';
        el.style.color = v ? 'var(--ok)' : 'var(--warn)';
      }
    } catch (e) {}
  };

  /* ── 启动 ── */
  function init() {
    bind();
    setBotNum(24);
    renderStats(null);
    refreshStatus();
    setInterval(refreshStatus, 3000);
    // 按要求：不在打开时自动检测，只在点「检测本机 IP」时查一次。
    setInterval(function () {
      if ($('p-logs').classList.contains('on')) refreshLog();
    }, 2000);
    var v = safeCall('version', '');
    if (v) $('ver').textContent = v;
  }
  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', init);
  } else {
    init();
  }
})();


/* ── 8.7 局域网扫描 ── */
function scanLan() {
  var box = document.getElementById('scan-result');
  if (box) box.textContent = '正在扫描同网段 3724 端口…';
  if (!window.Android) { if (box) box.textContent = '桥接未就绪'; return; }
  if (typeof window.Android.scanLanAsync !== 'function') { if (box) box.textContent = '扫描接口未注入'; return; }
  try { window.Android.scanLanAsync(); }
  catch (e) { if (box) box.textContent = '扫描调用失败: ' + e; }
}

/* ── 8.8 lua 管理 ── */
function delLua(name) {
  if (!window.Android || typeof window.Android.deleteLua !== 'function') {
    window.__toast('桥接未就绪', 3000); return;
  }
  var r = window.Android.deleteLua(name);
  window.__toast(r || '已删除', 3000);
  if (window.refreshLua) window.refreshLua();
}

function importLua() {
  if (typeof window.Android.importLua !== 'function') { window.__toast('桥接未就绪'); return; }
  window.Android.importLua();
}

window.delLua = delLua;
window.importLua = importLua;
window.scanLan = scanLan;

window.__luaDone = function (ok, name, bytes) {
  window.__toast(ok ? ('已导入 ' + name + '（' + bytes + ' 字节）') : '导入失败', 3500);
  refreshLua();
};

window.__scanDone = function (json) {
  var box = document.getElementById('scan-result');
  if (!box) return;
  var j = null;
  try { j = JSON.parse(json); } catch (e) { box.textContent = '返回格式异常'; return; }
  if (j.error) { box.textContent = j.self ? ('本机 ' + j.self + ' · ' + j.error) : j.error; return; }
  var hosts = j.hosts || [];
  if (!hosts.length) {
    box.textContent = '本机 ' + (j.self || '?') + ' · 同网段未发现运行中的服务器';
    return;
  }
  box.textContent = '本机 ' + (j.self || '?') + ' · 发现 ' + hosts.length + ' 台: ' + hosts.join(', ');
}


/* ── 数据库局域网开关 ── */
function toggleDbExpose(on) {
  if (typeof window.Android.setDbExpose !== 'function') { window.__toast('桥接未就绪'); return; }
  var r = window.Android.setDbExpose(!!on);
  window.__toast(r || '已切换', 3000);
}

/* ── 日志清理 ── */
function cleanLogs() {
  if (typeof window.Android.cleanLogs !== 'function') { window.__toast('桥接未就绪'); return; }
  var r = window.Android.cleanLogs();
  window.__toast(r || '已清理', 3000);
  refreshLog();
}

window.toggleDbExpose = toggleDbExpose;
window.cleanLogs = cleanLogs;


// ── 单包导入 ──────────────────────────────────────────────

// ── 单包导入 ──────────────────────────────────────────────

/* ---- 网络状态：类型 + IPv4（IPv6 已按要求取消） ---- */
var netTick = null, netT0 = 0;

window.refreshNet = function (manual) {
  var a  = document.getElementById('addr');
  var t  = document.getElementById('net-type');
  var bt = document.getElementById('btn-net');

  function paint(sec) {
    if (a) a.textContent = '检测中… ' + sec + 's';
    if (t) t.textContent = manual ? '正在重新检测本机地址' : '正在检测网络';
  }
  paint(0);
  if (netTick) clearInterval(netTick);
  netT0 = Date.now();
  netTick = setInterval(function () {
    if (a && a.textContent.indexOf('检测中') === 0)
      a.textContent = '检测中… ' + Math.round((Date.now() - netT0) / 1000) + 's';
  }, 400);
  if (bt) { bt.disabled = true; bt.textContent = '检测中…'; }

  // 让"检测中 0s"先绘制出来，再进同步调用（同步调用会阻塞主线程）
  setTimeout(function () {
    var j = null;
    try {
      if (window.Android && typeof window.Android.netInfo === 'function')
        j = JSON.parse(window.Android.netInfo());
    } catch (e) { j = null; }

    // netInfo 在部分机型取网卡会被系统拦，退回 localIp() 保证永远有结果
    if (!j || !j.v4) {
      var ip0 = '';
      try { ip0 = (window.Android && window.Android.localIp) ? (window.Android.localIp() || '') : ''; } catch (e2) {}
      var is4 = /^[0-9]{1,3}(\.[0-9]{1,3}){3}$/.test(ip0);
      j = { type: (j && j.type) ? j.type : '未知', v4: is4 ? ip0 : ((j && j.v4) || '') };
    }

    if (netTick) { clearInterval(netTick); netTick = null; }
    if (bt) { bt.disabled = false; bt.textContent = '检测本机当前IP'; }

    var ip = j.v4 || '';
    if (a) a.textContent = ip || '未连接网络';
    if (t) t.textContent = (j.type || '未知') + ' · ' + (isFix(j.type) ? '可联网' : '不可联网');
    var dh = document.getElementById('d-host');
    if (dh) dh.textContent = ip || '—';
  }, 60);
};

window.toggleV6 = function (on) {
  if (window.Android && typeof window.Android.setPreferV6 === 'function') {
    window.Android.setPreferV6(!!on);
  }
  window.refreshNet();
};

// 注意：window.__toast() 和 document.getElementById() 都定义在最外层 IIFE 内部，这几个函数在全局作用域，
// 取不到它们。上一版就是在这里抛 ReferenceError，导致点按钮完全没反应。
var KIND_NAME = { rootfs: '运行环境', db: '数据库', data: '地图数据' };

function _t(msg) { if (window.__toast) window.__toast(msg); }
function _el(id) { return document.getElementById(id); }

function _impBtn(kind) {
  var bs = document.getElementsByTagName('button');
  for (var i = 0; i < bs.length; i++) {
    var oc = bs[i].getAttribute('onclick') || '';
    if (oc.indexOf("'" + kind + "'") >= 0) return bs[i];
  }
  return null;
}

function _stEl(kind) {
  return _el('d-' + (kind === 'data' ? 'map' : kind));
}

function _setErr(msg) {
  var e = _el('imp-err');
  if (!e) return;
  if (!msg) { e.style.display = 'none'; e.textContent = ''; return; }
  e.style.display = 'block';
  e.textContent = msg;
}

function importOne(kind) {
  _t('收到点击：' + kind);
  if (!window.Android) { _t('页面桥接对象缺失，请重启 App'); return; }
  if (typeof window.Android.importKind !== 'function') { _t('导入接口未注入，请重启 App'); return; }
  try {
    window.Android.importKind(kind);
  } catch (e) {
    _t('调用失败: ' + (e && e.message ? e.message : e));
  }
}

window.__importStart = function (kind) {
  var b = _impBtn(kind);
  if (b) { b.disabled = true; b.textContent = '导入中…'; }
  var el = _stEl(kind);
  if (el) { el.textContent = '导入中…'; el.className = 'v warn'; }
  _setErr('');
};

window.__importOk = function (kind, n) {
  var b = _impBtn(kind);
  if (b) { b.disabled = false; b.textContent = '重新导入'; }
  _t((KIND_NAME[kind] || kind) + ' 导入完成，共 ' + n + ' 个文件');
  __refreshDataState();
};

window.__importErr = function (kind, msg) {
  var b = _impBtn(kind);
  if (b) { b.disabled = false; b.textContent = '重试'; }
  var el = _stEl(kind);
  if (el) { el.textContent = '失败'; el.className = 'v err'; }
  _setErr((KIND_NAME[kind] || kind) + '：' + msg);
};

window.__refreshDataState = function () {
  if (!window.Android || typeof window.Android.dataState !== 'function') return;
  try {
    var st = JSON.parse(window.Android.dataState());
    var map = { rootfs: 'd-rootfs', db: 'd-db', data: 'd-map' };
    for (var k in map) {
      var el = _el(map[k]);
      if (!el) continue;
      if (k === 'rootfs') {
        /* 运行环境已随 APK 打包：内置就是"已集成"，不再谈导入 */
        el.textContent = (st.builtin === 1) ? '已集成（内置）'
                        : (st.rootfsReady === 1 ? '已解压，未就绪' : '待解压');
        el.className = 'v ok';
        el.style.color = (st.rootfsReady === 1 || st.builtin === 1) ? '#3fb950' : '#d29922';
        continue;
      }
      if (st[k] === 1) { el.textContent = '已导入'; el.className = 'v ok'; }
      else { el.textContent = '未导入'; el.className = 'v'; }
    }
    /* 运行环境那一行下面挂诊断：解压失败必须把原文摊出来，
       否则界面上只剩"解压失败"四个字，等于没有信息。 */
    var box = _el('d-rootfs-msg');
    if (box) {
      var dg = '';
      try {
        if (typeof window.Android.rootfsDiag === 'function') dg = window.Android.rootfsDiag() || '';
      } catch (x0) { dg = ''; }
      var p = String(dg).split('|');
      if (!dg) {
        box.textContent = '';
      } else if (p[0] === 'OK') {
        box.textContent = '运行环境已就位 · 内部存储剩余 ' + p[1];
        box.style.color = '#8b949e';
      } else {
        box.innerHTML = '运行环境未就位 · 剩余 ' + p[1]
          + (p[2] ? '<br>' + p[2] : '（点「启动服务器」重新解压）');
        box.style.color = '#f85149';
      }
    }
  } catch (e) {}
};

if (document.readyState === 'loading') {
  document.addEventListener('DOMContentLoaded', function () { setTimeout(__refreshDataState, 400); });
} else {
  setTimeout(__refreshDataState, 400);
}

window.selfTest = function () {
  var pre = document.getElementById('selftest-out');
  if (!pre) return;
  pre.style.display = 'block';
  pre.textContent = '正在自检…';
  if (!window.Android || typeof window.Android.selfTest !== 'function') {
    pre.textContent = '桥接未就绪：window.Android.selfTest 不存在';
    return;
  }
  var raw;
  try { raw = window.Android.selfTest(); }
  catch (e) { pre.textContent = '调用异常: ' + e; return; }
  var j = null;
  try { j = JSON.parse(raw); } catch (e) { pre.textContent = '原始返回:\n' + raw; return; }
  var lines = [];
  lines.push('libDir: ' + j.libDir);
  lines.push('');
  ['proot','talloc','shmem'].forEach(function (k) {
    var o = j[k] || {};
    lines.push(k.padEnd(6) + ' exists=' + o.exists + '  size=' + o.size + '  canExec=' + o.canExec);
  });
  lines.push('');
  lines.push('proot --version: ' + j.prootRun);
  lines.push('进沙箱探针     : ' + j.rootfsRun);
  lines.push('');
  lines.push('残留服务进程  : ' + (j.residual === undefined ? '?' : j.residual));
  lines.push('bin/sh 可执行  : ' + (j.shPerm || '?') + '   mariadbd: ' + (j.mdPerm || '?'));
  lines.push('launcherErr    : ' + (j.launcherErr || '(空)'));
  lines.push('rootfs 顶层文件: ' + j.rootfsFiles);
  lines.push('db/data 文件数 : ' + j.dbFiles);
  lines.push('data 文件数    : ' + j.dataFiles);
  pre.textContent = lines.join('\n');
};

function diagDb() {
  var el = document.getElementById('logbox');
  if (!el) return;
  el.textContent = '诊断中（6 秒）...';
  setTimeout(function () {
    var out = '';
    try { out = window.Android.diagDb(); } catch (e) { out = '调用异常: ' + e; }
    out = (out || '(无输出)').replace(/\\n/g, '\n');
    el.textContent = out;
  }, 50);
}

function diagAll() {
  var el = document.getElementById('diag-out') || document.getElementById('logbox');
  if (!el) return;
  el.textContent = '正在检查运行环境 / 数据库 / 地图数据，请稍候…';
  setTimeout(function () {
    var out = '';
    try { out = window.Android.diagAll(); } catch (e) { out = '调用异常: ' + e; }
    out = (out || '(无输出)').replace(/\\n/g, '\n');
    el.textContent = out;
    var mm = out.match(/共 (\d+) 项异常/);
    var bad = mm ? parseInt(mm[1], 10) : (out.match(/\[!!\]/g) || []).length;
    if (window.__toast) {
      window.__toast(bad === 0 ? '三项全部正常' : ('发现 ' + bad + ' 项异常'), 4000);
    }
  }, 50);
}


/* ── 启动失败时把服务端原文直接摊在主页上，不用去翻日志页 ── */
window.__starterr = function (msg) {
  var m = (msg || '').trim();
  if (!m.length) m = '(启动失败，但没有任何输出 —— 连 proot 都没起来)';
  evPush('──────────────────');
  evPush('[启动失败] ' + m);
  evPush('──────────────────');
};


/* ══════ 服务器诊断弹窗 ══════ */

function openDiag() {
  var m = document.getElementById('diag-mask');
  if (m) m.classList.add('on');
}
function closeDiag() {
  var m = document.getElementById('diag-mask');
  if (m) m.classList.remove('on');
}

/* IP 诊断：把本机地址、realmlist 里写的地址、三个端口监听摆在一起比 */
function diagIpUI() {
  var out = document.getElementById('diag-out');
  if (!out) return;
  out.textContent = '正在检查 IP 与 realmlist…';
  setTimeout(function () {
    var s = '';
    try { s = window.Android.diagIp(); } catch (e) { s = '调用异常: ' + e; }
    s = (s || '(无输出)').replace(/\\n/g, '\n');
    out.textContent = s;
    if (window.__toast) {
      window.__toast(/\[!!\]/.test(s) ? 'IP 不一致，建议点「重」重启服务器' : 'IP 正常', 4000);
    }
  }, 60);
}

/* 复制诊断内容：先走原生剪贴板，失败再退回 execCommand */
function copyDiag() {
  var out = document.getElementById('diag-out');
  if (!out) return;
  var txt = out.textContent || '';
  if (!txt) return;
  var ok = false;
  try { ok = window.Android.copyText(txt); } catch (e) { ok = false; }
  if (!ok) {
    try {
      var ta = document.createElement('textarea');
      ta.value = txt;
      ta.style.position = 'fixed';
      ta.style.left = '-9999px';
      document.body.appendChild(ta);
      ta.select();
      ok = document.execCommand('copy');
      document.body.removeChild(ta);
    } catch (e2) { ok = false; }
  }
  if (window.__toast) window.__toast(ok ? '已复制到剪贴板' : '复制失败，可长按选择文字', 3000);
}

/* ══════ 视口自适应 ══════
   底部栏要贴底，靠的是"容器高度 = 这台设备真实可视高度"。
   window.innerHeight 在某些 WebView 上包含被系统占掉的区域，
   visualViewport.height 才是肉眼能看到的那块，优先用它。
   每台手机打开/旋转/软键盘弹出时都重量一次，所以是自适应的。 */
function fitViewport() {
  var vv = window.visualViewport;
  var h = Math.round((vv && vv.height) ? vv.height : (window.innerHeight || 0));
  if (!h) return;
  document.documentElement.style.height = h + 'px';
  document.body.style.height = h + 'px';
  document.body.style.overflow = 'hidden';
}
function fitSoon() { setTimeout(fitViewport, 0); setTimeout(fitViewport, 120); }

fitSoon();
window.addEventListener('load', fitSoon);
window.addEventListener('resize', fitSoon);
window.addEventListener('orientationchange', function () { setTimeout(fitViewport, 260); });
if (window.visualViewport) {
  window.visualViewport.addEventListener('resize', fitSoon);
  window.visualViewport.addEventListener('scroll', fitSoon);
}

/* 布局诊断：任何一台手机上出问题，把这段发回来就能定位，不用再猜 */
function diagLayout() {
  var out = document.getElementById('diag-out');
  if (!out) return;
  var nav = document.querySelector('nav');
  var nr = nav ? nav.getBoundingClientRect() : null;
  var vv = window.visualViewport;
  var lines = [
    '=== 布局诊断 ===',
    'window.innerWidth      : ' + window.innerWidth,
    'window.innerHeight     : ' + window.innerHeight,
    'visualViewport.width   : ' + (vv ? Math.round(vv.width) : 'n/a'),
    'visualViewport.height  : ' + (vv ? Math.round(vv.height) : 'n/a'),
    'visualViewport.scale   : ' + (vv ? vv.scale : 'n/a'),
    'devicePixelRatio       : ' + window.devicePixelRatio,
    'screen.width x height  : ' + screen.width + ' x ' + screen.height,
    'documentElement.clientHeight : ' + document.documentElement.clientHeight,
    'body.clientHeight      : ' + document.body.clientHeight,
    'html style.height      : ' + (document.documentElement.style.height || '(未设)'),
    'body style.height      : ' + (document.body.style.height || '(未设)'),
    '',
    'nav.getBoundingClientRect:',
    nr ? ('  top=' + Math.round(nr.top) + '  bottom=' + Math.round(nr.bottom) + '  height=' + Math.round(nr.height)) : '  (无 nav)',
    'nav 底边到视口底的距离 : ' + (nr ? Math.round(window.innerHeight - nr.bottom) : 'n/a') + ' px（0 表示贴底）',
    'nav position           : ' + (nav ? (getComputedStyle(nav).position) : 'n/a'),
    '',
    '判定：距离 <= 2px 即底部栏正常；> 2px 说明容器高度与真实可视高度不一致'
  ];
  out.textContent = lines.join('\n');
  if (window.__toast) window.__toast('布局诊断完成', 2500);
}


/* ══════ 数据库 / 核心 两个标签页 ══════ */

/* 把主页上的两张卡片搬到「数据库」页，不搬 DOM 重建，避免两份状态 */
function moveDbCards() {
  var dbSec = document.getElementById('p-db');
  var home  = document.getElementById('p-home');
  if (!dbSec || !home) return;
  var cards = home.querySelectorAll('.card');
  for (var i = 0; i < cards.length; i++) {
    var t = cards[i].textContent || '';
    if (t.indexOf('数据库连接（供') >= 0 || (t.indexOf('数据包') >= 0 && t.indexOf('可用空间') >= 0)) {
      dbSec.appendChild(cards[i]);
    }
  }
}

/* 核数说明：不写死，每次现测 */
function refreshCpu() {
  var j = null;
  try { j = JSON.parse(window.Android.cpuInfo()); } catch (e) { j = null; }
  if (!j) { if (window.__toast) window.__toast('读取 CPU 信息失败', 3000); return; }

  var total = j.total || 1, online = j.online || total, sug = j.suggest || Math.max(1, Math.floor(total / 2));
  var proc = j.proc || total, maxC = j.max || Math.max(1, online - 1);
  document.getElementById('c-total').textContent  = total + ' 核';
  document.getElementById('c-online').textContent = online + ' 核';
  var cp = document.getElementById('c-proc'); if (cp) cp.textContent = proc + ' 核';
  var cm = document.getElementById('c-max');  if (cm) cm.textContent = maxC + ' 核（至少给系统留 1 核）';
  document.getElementById('c-suggest').textContent = sug + ' 核' + (j.conf === false ? '（配置未就绪）' : '');

  var sc = document.getElementById('sl-cores');
  sc.max = maxC; sc.value = Math.min(sug, maxC);
  var sm = document.getElementById('sl-map'); sm.max = maxC;
  var st = document.getElementById('sl-wdb'); st.max = Math.max(1, Math.min(4, maxC));
  var sc2 = document.getElementById('sl-cdb'); sc2.max = Math.max(1, Math.min(4, maxC));

  if (j.saved) {                              // 回填上次保存的值
    if (j.saved.cores) sc.value = j.saved.cores;
    if (j.saved.map)   sm.value = j.saved.map;
    if (j.saved.wdb)   st.value = j.saved.wdb;
    if (j.saved.cdb)   sc2.value = j.saved.cdb;
  }
  coreSlide();
}

function coreSlide() {
  var sc = document.getElementById('sl-cores');
  var sm = document.getElementById('sl-map');
  var st = document.getElementById('sl-wdb');
  var sc2 = document.getElementById('sl-cdb');

  var cores = +sc.value, map = +sm.value, wdb = +st.value, cdb = +sc2.value;
  if (map > cores) { map = cores; sm.value = cores; }
  if (cores > +sc.max) { cores = +sc.max; sc.value = cores; }

  document.getElementById('c-cores').textContent = cores + ' 核';
  document.getElementById('t-map').textContent = map + ' 线程';
  document.getElementById('t-wdb').textContent = wdb + ' 线程';
  document.getElementById('t-cdb').textContent = cdb + ' 线程';

  var total = map + wdb + cdb + 1;            // +1 是认证/登录库常驻 1
  var warn = total > cores * 2 ? '（线程数超过核数两倍，可能抢核）' : '';
  document.getElementById('t-sum').textContent = '合计约 ' + total + ' 个线程，占用 ' + cores + ' 核 ' + warn;
}

function saveCpuUI() {
  var sc = document.getElementById('sl-cores');
  var sm = document.getElementById('sl-map');
  var st = document.getElementById('sl-wdb');
  var sc2 = document.getElementById('sl-cdb');
  var r = '';
  try {
    r = window.Android.saveCpu(+sc.value, +sm.value, +st.value, +sc2.value);
  } catch (e) { r = '调用异常: ' + e; }
  if (window.__toast) window.__toast(r || '已保存，重启服务器生效', 4000);
}

setTimeout(moveDbCards, 200);
setTimeout(refreshCpu, 400);


/* 打开时把上次的失败原因摆出来：不依赖启动那一刻的 JS 链路 */
function loadLastErr() {
  var m = '';
  try { m = window.Android.lastErr() || ''; } catch (e) { m = ''; }
  if (m && m.trim().length) {
    evPush('════ 上次启动失败记录（开机时读到的）════');
    evPush(m.trim());
    evPush('════════════════════════════════');
  }
}
function showVersion() {
  var v = '';
  try { v = window.Android.appVersion() || ''; } catch (e) { v = ''; }
  var el = document.getElementById('ver');
  if (el && v) el.textContent = 'v' + v;
}
setTimeout(loadLastErr, 600);
setTimeout(showVersion, 300);


/* ══════ 服务器启动事件框 ══════ */
var evTick = null, evLocal = [];

function isFix(t) {                       // 只有 WiFi 才算局域网，别的设备才连得进来
  return String(t || '').indexOf('WiFi') >= 0;
}

function evTime() {
  var d = new Date(), p = function (n) { return (n < 10 ? '0' : '') + n; };
  return p(d.getHours()) + ':' + p(d.getMinutes()) + ':' + p(d.getSeconds());
}
function evPush(m) {                 // 唯一出口：写进 start.log，界面只读这个文件
  try { window.Android.logEvent(String(m)); } catch (e) { }
  evRender();
}
function evRender() {
  var box = document.getElementById('evbox');
  if (!box) return;
  var t = '';
  try { t = window.Android.events() || ''; } catch (e) { t = ''; }
  box.textContent = t.trim() || '（还没点启动）';
  box.scrollTop = box.scrollHeight;
}
function evStartPoll() {
  if (evTick) return;
  evTick = setInterval(evRender, 800);
}
function copyEvents() {
  var box = document.getElementById('evbox');
  if (!box) return;
  var t = box.textContent || '';
  var ok = false;
  try { ok = window.Android.copyText(t); } catch (e) { ok = false; }
  if (window.__toast) window.__toast(ok ? '已复制事件框内容' : '复制失败', 2500);
}
setTimeout(evRender, 700);


/* ══════ 事件框：清空 ══════ */
function clearBox() {
  try { window.Android.clearEvents(); } catch (e) { }
  evRender();
  if (window.__toast) window.__toast('已清空', 2000);
}

/* ══════ 登录页：圆形按钮启动沙盒 ══════ */
var bootT0 = 0, bootTick = null;

function bootStart() {
  var b = document.getElementById('btn-boot');
  var tip = document.getElementById('sp-tip');
  if (!b || b.className.indexOf('busy') >= 0) return;
  b.className = 'sp-ring busy';
  b.innerHTML = '<span class="sp-ico">…</span>';
  tip.textContent = '正在启动沙盒，请稍候';
  bootT0 = Date.now();
  bootTick = setInterval(function () {
    var el = document.getElementById('sp-time');
    if (el) el.textContent = ((Date.now() - bootT0) / 1000).toFixed(1) + ' s';
  }, 100);
  try { window.Android.clearEvents(); } catch (e) { }
  try { window.Android.sandboxBoot(); } catch (e) { bootDone(false); }
}

function bootDone(ok) {
  if (bootTick) { clearInterval(bootTick); bootTick = null; }
  var b = document.getElementById('btn-boot');
  var tip = document.getElementById('sp-tip');
  var t = document.getElementById('sp-time');
  if (ok) {
    if (t) t.textContent = ((Date.now() - bootT0) / 1000).toFixed(1) + ' s  沙盒就绪';
    if (tip) tip.textContent = '进入主界面…';
    setTimeout(function () {
      var sp = document.getElementById('splash');
      if (sp) sp.className = 'gone';
      evStartPoll(); evRender(); refreshStatus();
    }, 500);
  } else {
    if (b) { b.className = 'sp-ring'; b.innerHTML = '<span class="sp-ico">▶</span>'; }
    if (tip) tip.textContent = '启动失败，看下方的记录';
    var sp = document.getElementById('splash');
    if (sp) sp.className = 'gone';       // 放行，好让用户看到事件框
    evStartPoll(); evRender();
  }
}
window.__bootDone = bootDone;
document.addEventListener('DOMContentLoaded', function () {
  var b = document.getElementById('btn-boot');
  if (b) b.onclick = bootStart;
});


/* 沙盒诊断：探针结果直接写进事件框，同时弹窗里也显示一份 */
var _probeTimer = null;
function probeSandbox() {
  var out = document.getElementById('diag-out');
  var base = '';
  try { base = window.Android.events() || ''; } catch (e) { }
  if (out) out.textContent = '正在诊断沙盒，约 20~50 秒…\n';
  try { evStartPoll(); } catch (e) { }
  try { window.Android.sandboxProbe(); } catch (e) {
    if (out) out.textContent = '调用失败: ' + e;
    return;
  }
  if (_probeTimer) clearInterval(_probeTimer);
  _probeTimer = setInterval(function () {
    var now = '', seg = '';
    try { now = window.Android.events() || ''; } catch (e) { }
    seg = (now.length > base.length) ? now.substring(base.length) : now;
    var i = seg.indexOf('沙盒诊断');
    if (i > 0) seg = seg.substring(i - 8);
    if (out) out.textContent = seg || '（暂无输出，等几秒…）';
    if (seg.indexOf('诊断结束') >= 0) { clearInterval(_probeTimer); _probeTimer = null; }
  }, 700);
}





/* ───── 注册账号 ───── */
window.openReg = function () {
  var m = document.getElementById('reg-mask');
  var g = document.getElementById('reg-msg');
  if (g) g.textContent = '';
  if (m) m.style.display = 'flex';
};
window.closeReg = function () {
  var m = document.getElementById('reg-mask');
  if (m) m.style.display = 'none';
};
window.doReg = function () {
  var u = document.getElementById('reg-u').value.trim();
  var p = document.getElementById('reg-p').value;
  var g = parseInt(document.getElementById('reg-g').value, 10);
  var msg = document.getElementById('reg-msg');
  if (!u || !p) { msg.textContent = '账号和密码都要填'; msg.style.color = '#f85149'; return; }
  msg.textContent = '创建中…'; msg.style.color = '#8b949e';
  try { window.Android.registerAccount(u, p, g); }
  catch (e) { msg.textContent = '调用失败: ' + e; msg.style.color = '#f85149'; }
};

/* ---------- 注册 / GM / 装备检索 ---------- */
function _g(id){ return document.getElementById(id); }
function _t(m){ if (window.__toast) window.__toast(m); }
function openReg(){ var m=_g('reg-mask'); if(m) m.style.display='flex'; var x=_g('reg-msg'); if(x) x.textContent=''; }
function closeReg(){ var m=_g('reg-mask'); if(m) m.style.display='none'; }
function doReg(){
  var u=(_g('reg-u')||{}).value||'', p=(_g('reg-p')||{}).value||'', g=parseInt((_g('reg-g')||{}).value||'0',10);
  if(!u||u.length<3||u.length>16){ if(_g('reg-msg')) _g('reg-msg').textContent='账号 3~16 位'; return; }
  if(!p||p.length<4||p.length>16){ if(_g('reg-msg')) _g('reg-msg').textContent='密码 4~16 位'; return; }
  if(_g('reg-msg')) _g('reg-msg').textContent='创建中…';
  try { window.Android.registerAccount(u,p,g); } catch(e){ if(_g('reg-msg')) _g('reg-msg').textContent='调用失败: '+e; }
}
window.__regDone=function(r){
  r=String(r||'');
  var ok=(r==='OK' || r.indexOf('OK')===0);
  var msg=_g('reg-msg');
  if(msg){
    msg.textContent = ok ? ('创建成功，可以直接进游戏登录' + (r.length>2 ? '　' + r : '')) : r;
    msg.style.color = ok ? '#3fb950' : '#f85149';
  }
  if(ok){ _t('账号已创建'); if(_g('reg-u')) _g('reg-u').value=''; if(_g('reg-p')) _g('reg-p').value=''; }
};
function gmSend(){
  var i=_g('gm-in'), o=_g('gm-out'); if(!i||!o) return;
  var c=(i.value||'').trim(); if(!c) return;
  o.textContent='> '+c+'\n执行中…';
  try { window.Android.gmCmd(c); } catch(e){ o.textContent='> '+c+'\n调用失败: '+e; }
}
window.__gmDone=function(t){
  var o=_g('gm-out'); if(!o) return;
  var prev=o.textContent||''; if(prev.indexOf('执行中…')>=0) prev=prev.replace('执行中…','');
  o.textContent=prev+(t||'(无返回)')+'\n';
  o.scrollTop=o.scrollHeight;
};
function gmSelfTest(){
  var o=_g('gm-out'); if(o) o.textContent='> .server info\n自检中（世界服必须已经跑起来）…';
  try { if (window.Android.gmSelfTest) window.Android.gmSelfTest(); else if (window.Android.gmCmd) window.Android.gmCmd('.server info'); }
  catch(e){ if(o) o.textContent='调用失败: '+e; }
}
function gmClear(){ var o=_g('gm-out'); if(o) o.textContent='（未执行）'; }
function gmCopy(){ var o=_g('gm-out'); if(!o) return; var t=o.textContent||'';
  try { window.Android.copyText(t); _t('已复制'); } catch(e){ _t('复制失败'); } }
function $v(id){ var e=_g(id); return e && e.value ? e.value : ''; }
function findItemCands(){
  var q=(_g('item-q')||{}).value||'';
  var box=_g('item-cands'), list=_g('item-cand-list'), n=_g('item-cand-n');
  if(!q.trim()){ _t('请输入编号 / 中文名 / 英文名'); return; }
  if(!window.Android || !window.Android.itemCandidates){ _t('桥接未就绪'); return; }
  if(box) box.style.display='block';
  if(list) list.innerHTML='<div class="hint">查询中…</div>';
  if(n) n.textContent='…';
  try { window.Android.itemCandidates(q.trim()); }   /* 异步，回包走 __candsDone */
  catch(e){ if(list) list.innerHTML='<div class="hint">调用失败: '+e+'</div>'; }
}

/* Java 侧回包：JSON 数组字符串 */
window.__candsDone=function(txt){
  var list=_g('item-cand-list'), n=_g('item-cand-n'), box=_g('item-cands');
  var arr=null;
  try { arr=JSON.parse(txt||'[]'); } catch(e){ arr=null; }
  if(!arr || !arr.length){
    var why='';
    try {
      if (window.Android && typeof window.Android.itemWhy === 'function') {
        why = window.Android.itemWhy($v('item-q'));
      }
    } catch(e0) { why=''; }
    if(list){
      list.innerHTML='<div class="hint" style="white-space:pre-line">没有匹配的装备（试试更短的关键词，或直接用编号）'
        + (why ? '\n库诊断：'+why : '') + '</div>';
    }
    if(n) n.textContent='0';
    return;
  }
  if(box) box.style.display='block';
  if(n) n.textContent=arr.length;
  var qn=['粗糙','普通','优秀','精良','史诗','传说','神器','传家宝'];
  var h='', i, it, nm;
  for(i=0;i<arr.length;i++){
    it=arr[i]; nm=it.cname? (it.cname+' / '+it.name) : it.name;
    h+='<div class="row" data-e="'+it.entry+'" style="cursor:pointer;padding:8px 0;border-bottom:1px solid rgba(255,255,255,.06)">'
      +'<span class="k" style="max-width:60%;overflow:hidden;text-overflow:ellipsis;white-space:nowrap">'+nm+'</span>'
      +'<span class="v" style="color:#8b949e;font-size:12px">#'+it.entry+' · iLv'+it.ilvl
      +' · '+(qn[it.quality]||('Q'+it.quality))+'</span></div>';
  }
  if(list){
    list.innerHTML=h;
    /* 事件委托：行是刚拼出来的字符串，逐行 addEventListener 容易错位 */
    list.onclick=function(ev){
      var t=ev&&ev.target;
      while(t && t!==list){
        if(t.getAttribute && t.getAttribute('data-e')){ pickItem(t.getAttribute('data-e')); return; }
        t=t.parentNode;
      }
    };
  }
};

function pickItem(entry){
  try {
    var d=JSON.parse(window.Android.findItem(String(entry))||'{}');
    if(!d || !d.entry){ _t('读取失败：'+entry); return; }
    var f = window.__fillItem || fillItem;
    f(d);
    var box=_g('item-cands'); if(box) box.style.display='none';
    _t('已载入 #'+entry);
  } catch(e){ _t('调用失败: '+e); }
}
function doItem(){
  var q=(_g('item-q')||{}).value||'', m=(_g('item-mode')||{}).value||'auto';
  if(!q.trim()){ _t('请输入查询内容'); return; }
  var o=_g('item-out'); if(o) o.textContent='查询中…';
  try { window.Android.itemSearch(q.trim(), m); } catch(e){ if(o) o.textContent='调用失败: '+e; }
}
window.__itemDone=function(t){ var o=_g('item-out'); if(o) o.textContent=t||'(无结果)'; };

/* ---------- 沙箱状态 + 电池灯牌 ---------- */
/* 四个方块的当前状态：0 红 / 1 黄 / 2 绿。启动链每推进一步就刷一次，
   不再等整条链跑完才更新。 */
var kjbState = [0, 0, 0, 0];

function paintKjb(sbx, db, auth, world){
  kjbState[0] = sbx|0; kjbState[1] = db|0; kjbState[2] = auth|0; kjbState[3] = world|0;
  var b=document.getElementById('kjb'); if(!b) return;
  var cells=b.querySelectorAll('div');
  var st=[sbx,db,auth,world];
  for(var i=0;i<4 && i<cells.length;i++){
    var v=st[i];
    cells[i].style.background = (v===2) ? 'linear-gradient(180deg,#3fb950,#2ea043)'
                             : (v===1) ? 'linear-gradient(180deg,#d29922,#bb8009)' : '#f85149';
  }
}
function paintSbx(v){
  var e=document.getElementById('s-sbx'); if(!e) return;
  v = (v===2||v===1) ? v : 0;
  if(v===2){ e.textContent='已启动'; e.className='v ok'; }
  else if(v===1){ e.textContent='启动中…'; e.className='v warn'; }
  else { e.textContent='未启动'; e.className='v err'; }
}
window.__sbx=function(v){ paintSbx(v); };

/* ---- 包装 __status：驱动标题栏四格灯与沙箱第一格 ---- */
(function(){
  var _orig = window.__status;
  window.__status = function (s) {
    try { if (typeof _orig === 'function') _orig(s); } catch (e) {}
    try {
      var o = JSON.parse(s);
      var sbx = (typeof o.sbx === 'number') ? o.sbx : 0;
      if (typeof paintSbx === 'function') paintSbx(sbx);
      if (typeof paintKjb === 'function') paintKjb(sbx, o.db|0, o.auth|0, o.world|0);
    } catch (e) {}
  };
})();
