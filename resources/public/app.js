/* ========================================================================
   PixivCrawler Web - 前端逻辑
   原生 JS, 无构建步骤. 所有事件处理均直接绑 DOM.
   关注点: 图片列表滚动性能 (缩略图 + content-visibility)、预览弹窗内存回收.
   ======================================================================== */
(function () {
  'use strict';

  // ---------------------------------------------------------------- API
  function api(url, opts = {}) {
    opts.headers = opts.headers || {};
    opts.headers['Content-Type'] = 'application/json';
    if (opts.body && typeof opts.body !== 'string') {
      opts.body = JSON.stringify(opts.body);
    }
    return fetch(url, opts).then(async (r) => {
      const data = r.status === 204 ? null : await r.json().catch(() => ({}));
      if (!r.ok) {
        toast((data && data.message) || ('请求失败 (' + r.status + ')'), 'error', 9000);
      }
      return { ok: r.ok, status: r.status, data };
    }).catch((err) => {
      toast('网络异常: ' + err.message, 'error');
      return { ok: false, data: { message: err.message } };
    });
  }

  // ---------------------------------------------------------------- Toast
  const toastEl = document.getElementById('toast');
  let toastTimer = null;
  function toast(msg, type = '', duration = 2800) {
    toastEl.textContent = msg;
    toastEl.className = 'toast show ' + type;
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => { toastEl.classList.remove('show'); }, duration);
  }

  // ---------------------------------------------------------------- SSE
  let es = null;
  let sseFirstOpen = true;
  let sseWarned = false;
  function connectSSE() {
    if (es) { try { es.close(); } catch {} es = null; }
    es = new EventSource('/api/events');
    es.onopen = () => {
      if (sseWarned) {
        sseWarned = false;
        appendLog('info', 'SSE 连接已恢复');
      }
      if (sseFirstOpen) {
        sseFirstOpen = false;
      } else {
        // 断线期间的新图不会补发, 重连后重新拉当前页
        loadImages(pg.page);
      }
    };
    es.onerror = () => {
      if (sseWarned) return;
      sseWarned = true;
      appendLog('warn', 'SSE 连接中断, 浏览器会自动重连…');
    };
    es.onmessage = (ev) => {
      try {
        handleEvent(JSON.parse(ev.data));
      } catch {}
    };
  }

  function handleEvent(evt) {
    const p = evt.payload || {};
    switch (evt.type) {
      case 'sseConnected':
        break;
      case 'runStart':
        updateState('RUNNING');
        toggleButtons(true);
        appendLog('info', '▶ 开始爬取 ' + p.startpage + ' → Crawled/' + p.mode + '/');
        break;
      case 'runEnd':
        updateState(p.state || 'IDLE');
        toggleButtons(p.state === 'RUNNING');
        refreshSchedule();
        break;
      case 'log':
        appendLog(p.level, p.message);
        break;
      case 'listPageStart':
        appendLog('info', '▶ 列表页: ' + p.url);
        break;
      case 'listPageEnd':
        appendLog('info', '✓ 列表页完成, 本页 ' + p.artworks + ' 张, 下一页: ' + (p.nextPage || '无'));
        break;
      case 'artworkStart':
        appendLog('info', '  🔍 artwork ' + p.artworkId);
        break;
      case 'artworkEnd':
        appendLog('info', '  ✓ artwork ' + p.artworkId + ' (' + p.pages + ' 页)');
        break;
      case 'fileDownloaded':
        appendLog('info', '    ↓ [' + p.mode + '] ' + p.filename + ' (' + p.bytes + ' bytes)');
        onNewImage(p);
        break;
      case 'error':
        appendLog('error', '✗ [' + p.stage + '] ' + p.message);
        break;
      case 'fatalError':
        appendLog('error', '☠ 致命错误: ' + p.message);
        updateState('ERROR');
        toggleButtons(false);
        toast('爬虫崩溃: ' + p.message, 'error');
        break;
      case 'finished':
        appendLog('warn', '🏁 ' + p.reason);
        toast('爬虫结束: ' + p.reason);
        break;
      case 'schedule':
        applySchedule(p);
        break;
    }
  }

  // ---------------------------------------------------------------- 状态 / 按钮
  const stateBadge = document.getElementById('stateBadge');
  const btnStart = document.getElementById('btnStart');
  const btnStop = document.getElementById('btnStop');
  function updateState(s) {
    const map = { RUNNING: '运行中', IDLE: '空闲', STOPPING: '停止中', ERROR: '错误' };
    stateBadge.textContent = map[s] || s;
    stateBadge.className = 'badge ' + (s === 'RUNNING' ? 'running' : s === 'ERROR' ? 'error' : 'idle');
  }
  function toggleButtons(running) {
    btnStart.disabled = running;
    btnStop.disabled = !running;
  }

  // ---------------------------------------------------------------- 日志 (只保留最近 100 行)
  const logBox = document.getElementById('logBox');
  let logEntries = [];
  const MAX_LOG = 100;
  function appendLog(level, msg) {
    // 先判断是否停在底部 (追加之后再算会被折行高度影响), 再用 rAF 滚动避免强制同步布局
    const stick = logBox.scrollHeight - logBox.scrollTop - logBox.clientHeight < 40;
    const line = document.createElement('div');
    line.className = 'l-' + level;
    const ts = new Date().toLocaleTimeString('zh-CN', { hour12: false });
    line.textContent = '[' + ts + '] ' + msg;
    logBox.appendChild(line);
    logEntries.push(line);
    while (logEntries.length > MAX_LOG) {
      const old = logEntries.shift();
      if (old && old.parentNode) old.parentNode.removeChild(old);
    }
    if (stick) requestAnimationFrame(() => { logBox.scrollTop = logBox.scrollHeight; });
  }

  // ---------------------------------------------------------------- 图片网格 (分页 100/页)
  const gallery = document.getElementById('gallery');
  const galleryScroll = document.getElementById('galleryScroll');
  const emptyTip = document.getElementById('emptyTip');
  const filterCount = document.getElementById('filterCount');
  const kindFilterBtns = Array.from(document.querySelectorAll('#kindFilter .filter-btn'));
  const counts = { all: 0, image: 0, gif: 0, video: 0 };
  let kindFilter = 'all';   // all | image | gif | video

  /** 当前筛选是否包含该类型 */
  function matchesFilter(kind) {
    return kindFilter === 'all' || kindFilter === kind;
  }
  const pager = document.getElementById('pager');
  const pagerInfo = document.getElementById('pagerInfo');
  const jumpPage = document.getElementById('jumpPage');

  const PAGE_SIZE = 100;
  const pg = { page: 1, totalPages: 1, total: 0 };
  const seen = new Set(); // 当前页已渲染的 key (mode/filename), 防重复插入
  const pageItems = [];   // 当前页的图片数据, 预览弹窗左右切换用
  let loadSeq = 0;        // 翻页请求序号, 丢弃过期响应
  // 已保存的代理: "开始爬取"只用它, 避免把设置弹窗里没点保存的临时输入静默写入配置
  let savedProxy = { host: '', port: '' };

  const FALLBACK_IMG = 'data:image/svg+xml;utf8,<svg xmlns="http://www.w3.org/2000/svg" width="200" height="200"><rect width="200" height="200" fill="%233d59a1"/><text x="50%" y="50%" font-size="14" fill="%23c0caf5" text-anchor="middle" dominant-baseline="middle">加载失败</text></svg>';

  function keyOf(it) {
    return (it.mode ? it.mode + '/' : '') + it.filename;
  }

  /** 后端会带 kind, SSE 推来的新图没有, 这里按扩展名兜底 */
  function kindOf(it) {
    if (it.kind) return it.kind;
    const n = (it.filename || '').toLowerCase();
    if (/\.(mp4|webm|mov|m4v)$/.test(n)) return 'video';
    if (n.endsWith('.gif')) return 'gif';
    return 'image';
  }

  function makeCard(it) {
    const kind = kindOf(it);
    const item = document.createElement('div');
    item.className = 'gallery-item' + (kind === 'video' ? ' video' : '');
    item.dataset.key = keyOf(it);
    item.title = keyOf(it);

    if (kind === 'video') {
      // 视频没有缩略图: 用深色占位 + 居中播放按钮, 点击后在 lightGallery 里播放
      const play = document.createElement('div');
      play.className = 'play';
      play.appendChild(document.createElement('span'));
      item.appendChild(play);
    } else {
      const img = document.createElement('img');
      img.loading = 'lazy';
      img.decoding = 'async';
      img.alt = it.filename;
      // 列表用 480px 缩略图, 原图只在预览时加载, 否则上百张大图解码会把滚动拖垮
      img.src = it.thumbUrl || it.url;
      img.onerror = () => { img.onerror = null; img.src = FALLBACK_IMG; };
      item.appendChild(img);
    }

    if (kind === 'gif') {
      const tag = document.createElement('div');
      tag.className = 'tag';
      tag.textContent = 'GIF';
      item.appendChild(tag);
    }

    const label = document.createElement('div');
    label.className = 'fn';
    label.textContent = (it.mode ? it.mode + ' · ' : '') + it.filename;

    item.appendChild(label);
    item.addEventListener('click', () => openGalleryByKey(keyOf(it)));
    return item;
  }

  function updatePager() {
    filterCount.textContent = pg.total;
    pager.hidden = pg.total <= PAGE_SIZE;
    pagerInfo.textContent = '第 ' + pg.page + ' / ' + pg.totalPages + ' 页 · 共 ' + pg.total + ' 张';
    jumpPage.max = pg.totalPages;
    // 用户正在输入跳页时不要覆盖输入框 (SSE 每来一张图都会刷新分页)
    if (document.activeElement !== jumpPage) jumpPage.value = pg.page;
    const atFirst = pg.page <= 1;
    const atLast = pg.page >= pg.totalPages;
    document.getElementById('btnFirst').disabled = atFirst;
    document.getElementById('btnPrev').disabled = atFirst;
    document.getElementById('btnNext').disabled = atLast;
    document.getElementById('btnLast').disabled = atLast;
  }

  function updateEmpty() {
    emptyTip.classList.toggle('show', pg.total === 0);
  }

  async function loadImages(page) {
    const seq = ++loadSeq;
    const r = await api('/api/images?page=' + page + '&size=' + PAGE_SIZE + '&kind=' + kindFilter);
    if (seq !== loadSeq) return;   // 有更新的翻页请求, 丢弃本次过期结果
    if (!r.ok || !r.data) return;
    const d = r.data;
    pg.page = d.page || 1;
    pg.totalPages = d.totalPages || 1;
    pg.total = d.total || 0;
    if (d.counts) {
      counts.all = d.counts.all || 0;
      counts.image = d.counts.image || 0;
      counts.gif = d.counts.gif || 0;
      counts.video = d.counts.video || 0;
    }

    gallery.innerHTML = '';
    seen.clear();
    pageItems.length = 0;
    const frag = document.createDocumentFragment();
    (d.items || []).forEach((it) => {
      seen.add(keyOf(it));
      pageItems.push(it);
      frag.appendChild(makeCard(it));
    });
    gallery.appendChild(frag);

    updatePager();
    updateEmpty();
    galleryScroll.scrollTop = 0;
  }

  /** SSE 实时新增: 归一化字段后插到最前面 */
  function onNewImage(p) {
    if (!p || !p.filename) return;
    // SSE 载荷用的是 imageUrl, 列表接口用的是 url, 这里统一成 url
    const item = {
      filename: p.filename,
      mode: p.mode || '',
      url: p.imageUrl || p.url,
      thumbUrl: p.thumbUrl,
      bytes: p.bytes
    };
    const k = keyOf(item);
    if (seen.has(k)) return;

    const kind = kindOf(item);
    counts.all += 1;
    counts[kind] = (counts[kind] || 0) + 1;
    filterCount.textContent = counts[kindFilter] || 0;
    if (!matchesFilter(kind)) return;

    pg.total += 1;
    pg.totalPages = Math.max(1, Math.ceil(pg.total / PAGE_SIZE));

    if (pg.page === 1) {
      gallery.prepend(makeCard(item));
      seen.add(k);
      pageItems.unshift(item);
      // 超出每页容量就裁掉末尾, 保证 DOM 数量恒定
      while (gallery.children.length > PAGE_SIZE) {
        const last = gallery.lastElementChild;
        if (last && last.dataset.key) seen.delete(last.dataset.key);
        if (last) last.remove();
        pageItems.pop();
      }
    }
    updatePager();
    updateEmpty();
  }

  // 分类筛选: 全部 / 图片 / 动图 (动图 = GIF + 视频)
  kindFilterBtns.forEach((btn) => {
    btn.addEventListener('click', () => {
      const k = btn.dataset.kind;
      if (k === kindFilter) return;
      kindFilter = k;
      kindFilterBtns.forEach((b) => b.classList.toggle('active', b === btn));
      loadImages(1);
    });
  });

  // 分页控件
  document.getElementById('btnFirst').addEventListener('click', () => loadImages(1));
  document.getElementById('btnPrev').addEventListener('click', () => loadImages(pg.page - 1));
  document.getElementById('btnNext').addEventListener('click', () => loadImages(pg.page + 1));
  document.getElementById('btnLast').addEventListener('click', () => loadImages(pg.totalPages));
  jumpPage.addEventListener('keydown', (e) => {
    if (e.key !== 'Enter') return;
    const p = parseInt(jumpPage.value, 10);
    if (!isNaN(p)) loadImages(p);
  });

  // ---------------------------------------------------------------- 预览 (lightGallery: 图片 / GIF / 视频)
  const lgRoot = document.getElementById('lightgallery');
  let lg = null;

  function videoMime(name) {
    const n = name.toLowerCase();
    if (n.endsWith('.webm')) return 'video/webm';
    if (n.endsWith('.mov')) return 'video/quicktime';
    if (n.endsWith('.m4v')) return 'video/x-m4v';
    return 'video/mp4';
  }

  function escHtml(s) {
    return String(s).replace(/[&<>"']/g, (c) => ({
      '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'
    }[c]));
  }

  function buildLgItems() {
    return pageItems.map((it) => {
      const sub = '<div class="lg-sub">' + escHtml(keyOf(it)) + '</div>';
      if (kindOf(it) === 'video') {
        // 直接给 src 会被 lightGallery 当成图片 (isVideo 只识别 youtube/vimeo),
        // 只有 src 为空且带 video 配置时才会走 HTML5 video 分支
        const attrs = { controls: '', preload: 'metadata', playsinline: '' };
        // 动图转出来的视频按动图处理: 自动静音循环播放
        if (/_ugoira\.(webm|mp4)$/i.test(it.filename || '')) {
          attrs.loop = '';
          attrs.autoplay = '';
          attrs.muted = '';
        }
        return {
          subHtml: sub,
          video: {
            source: [{ src: it.url, type: videoMime(it.filename) }],
            attributes: attrs
          }
        };
      }
      return { src: it.url, thumb: it.thumbUrl || it.url, subHtml: sub };
    });
  }

  // ---- 静态图片: 滚轮缩放 + 左键拖动 (视频 / GIF 不启用) ----
  const zs = { img: null, scale: 1, x: 0, y: 0, dragging: false, sx: 0, sy: 0, ox: 0, oy: 0, stage: null };
  const MIN_SCALE = 0.2;   // 允许缩小到 20%

  function currentLgImage() {
    const slide = document.querySelector('.lg-outer .lg-item.lg-current');
    return slide ? slide.querySelector('img.lg-object') : null;
  }

  function isZoomable(img) {
    const src = (img && (img.getAttribute('src') || img.src)) || '';
    return !!src && !/\.gif($|\?)/i.test(src);
  }

  function applyZoom() {
    if (!zs.img) return;
    zs.img.style.transform = 'translate(' + zs.x + 'px,' + zs.y + 'px) scale(' + zs.scale + ')';
    zs.img.style.cursor = Math.abs(zs.scale - 1) > 0.01 ? (zs.dragging ? 'grabbing' : 'grab') : '';
  }

  function resetZoom() {
    if (zs.img) {
      zs.img.style.transform = '';
      zs.img.style.cursor = '';
    }
    zs.img = null; zs.scale = 1; zs.x = 0; zs.y = 0; zs.dragging = false;
  }

  /** 放大时限制在图片自身范围内; 缩小时允许在整个预览区域内移动, 只要不拖出视野 */
  function clampPan() {
    if (!zs.img) return;
    if (zs.scale >= 1) {
      const maxX = zs.img.clientWidth * (zs.scale - 1) / 2;
      const maxY = zs.img.clientHeight * (zs.scale - 1) / 2;
      zs.x = Math.max(-maxX, Math.min(maxX, zs.x));
      zs.y = Math.max(-maxY, Math.min(maxY, zs.y));
    } else {
      const box = zs.stage ? zs.stage.getBoundingClientRect() : { width: window.innerWidth, height: window.innerHeight };
      const maxX = box.width / 2;
      const maxY = box.height / 2;
      zs.x = Math.max(-maxX, Math.min(maxX, zs.x));
      zs.y = Math.max(-maxY, Math.min(maxY, zs.y));
    }
  }

  function onDragMove(e) {
    if (!zs.dragging) return;
    zs.x = zs.ox + (e.clientX - zs.sx);
    zs.y = zs.oy + (e.clientY - zs.sy);
    clampPan();
    applyZoom();
  }

  function onDragEnd() {
    if (!zs.dragging) return;
    zs.dragging = false;
    applyZoom();
  }

  // 全局只绑一次, 拖动状态由 zs.dragging 控制
  window.addEventListener('mousemove', onDragMove);
  window.addEventListener('mouseup', onDragEnd);

  /** lightGallery 每次打开都会新建 DOM, 滚轮/按下事件在这里重新绑 */
  function bindZoom(outer) {
    if (!outer) return;
    zs.stage = outer;
    outer.addEventListener('wheel', (e) => {
      const img = currentLgImage();
      if (!isZoomable(img)) return;
      e.preventDefault();
      e.stopPropagation();
      if (zs.img !== img) { resetZoom(); zs.img = img; }
      const prev = zs.scale;
      const next = Math.min(8, Math.max(MIN_SCALE, prev * (e.deltaY < 0 ? 1.2 : 1 / 1.2)));
      if (next === prev) return;
      // 以鼠标位置为中心缩放
      const rect = img.getBoundingClientRect();
      const cx = e.clientX - (rect.left + rect.width / 2);
      const cy = e.clientY - (rect.top + rect.height / 2);
      const ratio = next / prev;
      zs.x = cx - (cx - zs.x) * ratio;
      zs.y = cy - (cy - zs.y) * ratio;
      zs.scale = next;
      if (next === 1) { zs.x = 0; zs.y = 0; }
      clampPan();
      applyZoom();
    }, { passive: false });

    outer.addEventListener('mousedown', (e) => {
      if (e.button !== 0) return;
      const img = currentLgImage();
      if (!isZoomable(img) || Math.abs(zs.scale - 1) <= 0.01) return;
      e.preventDefault();
      e.stopPropagation();
      zs.img = img;
      zs.dragging = true;
      zs.sx = e.clientX;
      zs.sy = e.clientY;
      zs.ox = zs.x;
      zs.oy = zs.y;
      applyZoom();
    });
  }

  /** 用 lightGallery 打开当前页第 index 项 (图片 / GIF / 视频统一入口) */
  function openGalleryAt(index) {
    if (!pageItems.length) return;
    const i = Math.max(0, Math.min(pageItems.length - 1, index));
    if (lg) {
      try { lg.destroy(true); } catch (e) { /* 已销毁 */ }
      lg = null;
    }
    lg = lightGallery(lgRoot, {
      dynamic: true,
      dynamicEl: buildLgItems(),
      index: i,
      plugins: [lgVideo],
      speed: 250,
      counter: true,
      download: false,
      // 拖动平移由自己实现, 关掉组件自带的鼠标拖拽以免抢事件
      enableDrag: false,
      onBeforeSlide: () => resetZoom()
    });
    lg.openGallery(i);
    bindZoom(document.querySelector('.lg-outer'));
  }

  function openGalleryByKey(key) {
    const idx = pageItems.findIndex((it) => keyOf(it) === key);
    openGalleryAt(idx >= 0 ? idx : 0);
  }

  document.addEventListener('keydown', (e) => {
    if (e.key !== 'Escape') return;
    document.querySelectorAll('.modal-overlay:not([hidden])').forEach((m) => { m.hidden = true; });
    resetSpForm();
  });

  // ---------------------------------------------------------------- 设置弹窗
  const settingsModal = document.getElementById('settingsModal');
  document.getElementById('btnOpenSettings').addEventListener('click', () => {
    refreshLoginStatus();
    settingsModal.hidden = false;
  });

  document.querySelectorAll('[data-close]').forEach((el) => {
    el.addEventListener('click', () => {
      const modal = document.getElementById(el.dataset.close);
      if (modal) modal.hidden = true;
      if (el.dataset.close === 'startpageModal') resetSpForm();
    });
  });

  [settingsModal, document.getElementById('startpageModal'), document.getElementById('scheduleModal')].forEach((m) => {
    if (!m) return;
    m.addEventListener('click', (e) => {
      if (e.target === m) {
        m.hidden = true;
        if (m.id === 'startpageModal') resetSpForm();
      }
    });
  });

  document.querySelectorAll('.tab-btn').forEach((btn) => {
    btn.addEventListener('click', () => {
      document.querySelectorAll('.tab-btn').forEach((b) => b.classList.remove('active'));
      document.querySelectorAll('.tab-pane').forEach((p) => p.classList.remove('active'));
      btn.classList.add('active');
      const pane = document.querySelector('.tab-pane[data-pane="' + btn.dataset.tab + '"]');
      if (pane) pane.classList.add('active');
    });
  });

  // ---------------------------------------------------------------- 登录验证 (Pixiv, PHPSESSID cookie)
  document.getElementById('btnLoginVerify').addEventListener('click', async () => {
    const phpsessid = document.getElementById('phpsessid').value.trim();
    const res = await api('/api/login', { method: 'POST', body: { phpsessid } });
    if (res.ok && res.data && res.data.loggedIn) {
      toast('欢迎 ' + res.data.name, 'success');
      refreshLoginStatus();
      updateTopUser(res.data);
    }
  });

  // ---------------------------------------------------------------- 弹窗登录 (服务端无头浏览器)
  const phpsessidInput = document.getElementById('phpsessid');
  const loginBrowserModal = document.getElementById('loginBrowserModal');
  const browserShot = document.getElementById('browserShot');
  const browserScreen = document.getElementById('browserScreen');
  const browserHint = document.getElementById('browserHint');
  const browserLoading = document.getElementById('browserLoading');
  let shotTimer = null;
  let statusTimer = null;
  let startTick = null;
  let shotFails = 0;
  // 用户是否已经在弹窗里操作过 (未操作时 pixiv 下发的匿名 cookie 校验失败不算错误)
  let browserTouched = false;

  document.getElementById('btnTogglePhpsessid').addEventListener('click', () => {
    const show = phpsessidInput.type === 'password';
    phpsessidInput.type = show ? 'text' : 'password';
    document.getElementById('btnTogglePhpsessid').textContent = show ? '🙈' : '👁';
  });

  document.getElementById('btnCopyPhpsessid').addEventListener('click', async () => {
    const value = phpsessidInput.value.trim();
    if (!value) { toast('暂无可复制的 PHPSESSID', 'error'); return; }
    try {
      if (navigator.clipboard && window.isSecureContext) {
        await navigator.clipboard.writeText(value);
      } else {
        // http 页面下 clipboard API 不可用, 回退到临时 textarea + execCommand
        const tmp = document.createElement('textarea');
        tmp.value = value;
        tmp.style.position = 'fixed';
        tmp.style.opacity = '0';
        document.body.appendChild(tmp);
        tmp.select();
        const ok = document.execCommand('copy');
        document.body.removeChild(tmp);
        if (!ok) throw new Error('浏览器拒绝了复制命令');
      }
      toast('PHPSESSID 已复制到剪贴板', 'success');
    } catch (err) {
      toast('复制失败: ' + err.message, 'error');
    }
  });

  document.getElementById('btnBrowserLogin').addEventListener('click', async () => {
    if (!loginBrowserModal.hidden) return;
    loginBrowserModal.hidden = false;
    browserReleased = false;
    browserTouched = false;
    browserHint.textContent = '正在启动浏览器，请稍候…';
    browserLoading.hidden = false;
    browserShot.removeAttribute('src');
    // 首次启动要解压浏览器驱动, 可能需要一分钟, 显示耗时避免用户以为卡死
    let secs = 0;
    startTick = setInterval(() => {
      secs++;
      browserHint.textContent = '正在启动浏览器… (' + secs + 's)';
    }, 1000);
    const res = await api('/api/login/browser/start', {
      method: 'POST',
      body: {
        proxyHost: document.getElementById('proxyHost').value.trim(),
        proxyPort: document.getElementById('proxyPort').value.trim()
      }
    });
    if (startTick) { clearInterval(startTick); startTick = null; }
    if (!res.ok) {
      loginBrowserModal.hidden = true;
      return;
    }
    browserHint.textContent = '请在下方页面中登录 Pixiv…';
    startBrowserPolling();
  });

  function startBrowserPolling() {
    stopBrowserPolling();
    shotFails = 0;
    pollShot();
    statusTimer = setInterval(pollBrowserStatus, 1500);
  }

  function stopBrowserPolling() {
    if (shotTimer) { clearTimeout(shotTimer); shotTimer = null; }
    if (statusTimer) { clearInterval(statusTimer); statusTimer = null; }
    if (startTick) { clearInterval(startTick); startTick = null; }
  }

  // 弹窗被任意方式关闭 (关闭按钮 / Esc / 登录成功) 时, 释放服务端浏览器
  let browserReleased = false;
  function releaseBrowser() {
    stopBrowserPolling();
    if (browserReleased) return;
    browserReleased = true;
    api('/api/login/browser/close', { method: 'POST' });
  }

  // 直接复用 <img> 的加载事件: 先等这一帧显示完再请求下一帧, 避免请求堆积
  browserShot.addEventListener('load', () => {
    if (loginBrowserModal.hidden) return;
    shotFails = 0;
    browserLoading.hidden = true;
    shotTimer = setTimeout(pollShot, 700);
  });
  browserShot.addEventListener('error', () => {
    if (loginBrowserModal.hidden) return;
    shotFails++;
    // 偶尔抓帧失败属正常 (页面正在跳转), 连续失败才提示
    if (shotFails === 4) browserHint.textContent = '页面暂无响应，正在重试…';
    shotTimer = setTimeout(pollShot, 900);
  });

  function pollShot() {
    if (loginBrowserModal.hidden) { releaseBrowser(); return; }
    browserShot.src = '/api/login/browser/shot?t=' + Date.now();
  }

  async function pollBrowserStatus() {
    if (loginBrowserModal.hidden) { releaseBrowser(); return; }
    const { ok, data } = await api('/api/login/browser/status');
    if (!ok || !data) return;
    if (!data.running) {
      browserHint.textContent = '浏览器已关闭，请重新打开登录弹窗';
      stopBrowserPolling();
      return;
    }
    if (data.loggedIn && data.phpsessid) {
      // 拿到 cookie: 填入设置(默认密文显示) + 关闭弹窗 + 刷新顶部用户信息
      phpsessidInput.value = data.phpsessid;
      loginBrowserModal.hidden = true;
      releaseBrowser();
      toast('登录成功，PHPSESSID 已自动填入', 'success');
      refreshLoginStatus();
      updateTopUser(data);
      return;
    }
    if (data.verifying) browserHint.textContent = '检测到登录信息，正在校验…';
    else if (data.error && browserTouched) browserHint.textContent = '暂未检测到有效登录（' + data.error + '），可继续操作或重新登录';
    else browserHint.textContent = '请在上方页面中登录 Pixiv…';
  }

  // 截图坐标 → 真实页面坐标 (图片可能被缩放)
  function shotCoord(e) {
    const rect = browserShot.getBoundingClientRect();
    const w = browserShot.naturalWidth || rect.width;
    const h = browserShot.naturalHeight || rect.height;
    return {
      x: Math.round((e.clientX - rect.left) * (w / rect.width)),
      y: Math.round((e.clientY - rect.top) * (h / rect.height))
    };
  }

  function sendBrowserInput(payload) {
    if (loginBrowserModal.hidden) return;
    browserTouched = true;
    api('/api/login/browser/input', { method: 'POST', body: payload });
  }

  browserShot.addEventListener('click', (e) => {
    const c = shotCoord(e);
    // 先移到该点再点击, 页面上的 hover 状态更接近真实鼠标
    sendBrowserInput({ type: 'click', x: c.x, y: c.y });
    browserScreen.focus();
  });

  let wheelTimer = null;
  let wheelDx = 0;
  let wheelDy = 0;
  browserShot.addEventListener('wheel', (e) => {
    e.preventDefault();
    // deltaMode 1 = 行, 换算成像素
    const scale = e.deltaMode === 1 ? 30 : 1;
    wheelDx += e.deltaX * scale;
    wheelDy += e.deltaY * scale;
    if (wheelTimer) return;
    wheelTimer = setTimeout(() => {
      sendBrowserInput({ type: 'wheel', dx: wheelDx, dy: wheelDy });
      wheelDx = 0; wheelDy = 0; wheelTimer = null;
    }, 60);
  }, { passive: false });

  document.addEventListener('keydown', (e) => {
    if (loginBrowserModal.hidden) return;
    // Esc 走通用关闭逻辑
    if (e.key === 'Escape' || e.ctrlKey || e.metaKey || e.altKey) return;
    if (e.key === 'Enter' || e.key === 'Backspace' || e.key === 'Tab' || e.key === 'Delete') {
      e.preventDefault();
      sendBrowserInput({ type: 'key', key: e.key });
    } else if (e.key.length === 1) {
      e.preventDefault();
      sendBrowserInput({ type: 'text', text: e.key });
    }
  });

  // ---------------------------------------------------------------- 网络自检
  document.getElementById('btnDiagnose').addEventListener('click', async () => {
    const box = document.getElementById('diagResult');
    box.hidden = false;
    box.textContent = '检测中，请稍候（最长约 45 秒）…';

    const proxyHost = document.getElementById('proxyHost').value.trim();
    const proxyPort = document.getElementById('proxyPort').value.trim();
    // 自检只测当前输入, 不写配置; 只有点"保存设置"才持久化
    const r = await api('/api/diagnose?host=' + encodeURIComponent(proxyHost)
      + '&port=' + encodeURIComponent(proxyPort));
    if (!r.ok || !r.data) { box.textContent = '自检请求失败'; return; }

    const d = r.data;
    const lines = [];
    const mark = (o) => (o && o.ok) ? '✅' : '❌';
    lines.push('代理配置: ' + (d.hasProxy ? (d.proxyHost + ':' + d.proxyPort) : '未配置'));
    lines.push('运行环境: ' + (d.inContainer ? 'Docker 容器内' : '宿主机'));
    lines.push('');
    if (d.proxyTcp) lines.push(mark(d.proxyTcp) + ' 代理 TCP 连通  ' + d.proxyTcp.detail);
    lines.push(mark(d.direct) + ' 直连 Pixiv       ' + d.direct.detail);
    if (d.viaProxy) lines.push(mark(d.viaProxy) + ' 经代理访问 Pixiv ' + d.viaProxy.detail);
    lines.push('');
    if (d.viaProxy && !d.viaProxy.ok) {
      const st = d.viaProxy.status;
      if (st === 502 || st === 503 || st === 504) {
        lines.push('结论: 代理可达, 但代理出口连不上 Pixiv (网关 ' + st + ')。');
        lines.push('      请在你的代理软件里更换节点/检查订阅是否过期。');
      } else {
        lines.push('结论: 经代理访问 Pixiv 失败, 详见上方明细。');
      }
    } else if (d.viaProxy && d.viaProxy.ok) {
      lines.push('结论: 代理链路正常, 可以尝试验证登录。');
    } else if (d.direct && d.direct.ok) {
      lines.push('结论: 直连 Pixiv 正常, 不需要代理。');
    } else {
      lines.push('结论: 直连和代理都不通, 请先修好网络。');
    }

    box.textContent = lines.join('\n');
  });

  // ---------------------------------------------------------------- 左侧代理检测 (只测已保存的代理)
  const btnCheckProxy = document.getElementById('btnCheckProxy');
  const proxyCheckMark = document.getElementById('proxyCheck');

  function resetProxyCheck() {
    proxyCheckMark.hidden = true;
    proxyCheckMark.textContent = '';
    proxyCheckMark.className = 'proxy-check';
  }

  function setProxyCheck(usable) {
    proxyCheckMark.textContent = usable ? '✓' : '✕';
    proxyCheckMark.className = 'proxy-check ' + (usable ? 'ok' : 'bad');
    proxyCheckMark.hidden = false;
  }

  btnCheckProxy.addEventListener('click', async () => {
    if (btnCheckProxy.disabled) return;
    if (!savedProxy.host) {
      resetProxyCheck();
      setProxyCheck(false);
      toast('未配置代理', 'error');
      return;
    }
    btnCheckProxy.disabled = true;
    btnCheckProxy.textContent = '检测中…';
    resetProxyCheck();
    try {
      // 与设置弹窗的自检共用接口: 代理 TCP 可达且能经代理访问 Pixiv 才算可用
      const r = await api('/api/diagnose?host=' + encodeURIComponent(savedProxy.host)
        + '&port=' + encodeURIComponent(savedProxy.port));
      if (!r.ok || !r.data) return;   // 请求本身失败(如并发超限 503)时不误判为不可用
      const d = r.data;
      const usable = !!(d.hasProxy && d.proxyTcp && d.proxyTcp.ok && d.viaProxy && d.viaProxy.ok);
      setProxyCheck(usable);
      toast(usable ? '代理可用' : '代理不可用，请检查节点或订阅', usable ? 'success' : 'error');
    } finally {
      btnCheckProxy.disabled = false;
      btnCheckProxy.textContent = '检测';
    }
  });

  function refreshLoginStatus() {
    api('/api/me').then(({ ok, data }) => {
      const box = document.getElementById('loginStatus');
      box.textContent = '';
      if (ok && data && data.loggedIn) {
        // 昵称来自 pixiv, 必须用 textContent 拼接, 不能 innerHTML
        const span = document.createElement('span');
        span.style.color = '#9ece6a';
        span.textContent = '✓ 已登录为 ';
        const name = document.createElement('b');
        name.textContent = data.name || data.account || '';
        span.appendChild(name);
        box.appendChild(span);
        updateTopUser(data);
      } else {
        const span = document.createElement('span');
        span.style.color = '#f7768e';
        span.textContent = '✗ 未登录';
        box.appendChild(span);
      }
    });
  }

  function updateTopUser(data) {
    const avatar = document.getElementById('userAvatar');
    const name = document.getElementById('userName');
    name.textContent = data.name || data.account || '未登录';
    if (data.avatarUrl) {
      // 头像直链有防盗链, 由后端带 Referer 转发, 浏览器直连会 403 显示裂图
      avatar.onerror = () => { avatar.hidden = true; };
      avatar.src = '/api/avatar?url=' + encodeURIComponent(data.avatarUrl);
      avatar.hidden = false;
    }
    else avatar.hidden = true;
  }

  // ---------------------------------------------------------------- 保存设置 (代理)
  document.getElementById('btnSaveSettings').addEventListener('click', async () => {
    const proxyHost = document.getElementById('proxyHost').value.trim();
    const proxyPort = document.getElementById('proxyPort').value.trim();
    const res = await api('/api/config', {
      method: 'POST',
      body: { proxy: { host: proxyHost, port: proxyPort } }
    });
    if (res.ok) {
      savedProxy = { host: proxyHost, port: proxyPort };
      // 代理配置变了, 旧的检测结果不再有效
      resetProxyCheck();
      toast('设置已保存', 'success');
      document.getElementById('proxyDisplay').textContent =
        proxyHost ? proxyHost + ':' + proxyPort : '未配置';
      settingsModal.hidden = true;
    }
  });

  // ---------------------------------------------------------------- 起始页管理
  const startpageModal = document.getElementById('startpageModal');
  const spList = document.getElementById('spList');
  const spUrl = document.getElementById('spUrl');
  const spMode = document.getElementById('spMode');
  const spDefault = document.getElementById('spDefault');
  const btnSpAdd = document.getElementById('btnSpAdd');
  const btnSpCancel = document.getElementById('btnSpCancel');
  let editingIndex = -1;

  function renderStartPages(data) {
    const items = (data && data.items) || [];
    spList.innerHTML = '';

    if (!items.length) {
      const empty = document.createElement('div');
      empty.className = 'sp-empty';
      empty.textContent = '还没有起始页地址，请在下方新增';
      spList.appendChild(empty);
    }

    items.forEach((it) => {
      const row = document.createElement('div');
      row.className = 'sp-item' + (it.default ? ' is-default' : '');

      const info = document.createElement('div');
      info.className = 'sp-info';
      const top = document.createElement('div');
      top.className = 'sp-top';

      const mode = document.createElement('span');
      mode.className = 'sp-mode';
      mode.textContent = it.mode || 'default';
      top.appendChild(mode);

      if (it.default) {
        const badge = document.createElement('span');
        badge.className = 'sp-default-badge';
        badge.textContent = '默认';
        top.appendChild(badge);
      }

      const url = document.createElement('div');
      url.className = 'sp-url';
      url.textContent = it.url;

      info.appendChild(top);
      info.appendChild(url);

      const ops = document.createElement('div');
      ops.className = 'sp-ops';

      if (!it.default) {
        const b = document.createElement('button');
        b.className = 'btn small-btn';
        b.textContent = '设为默认';
        b.addEventListener('click', () => mutateStartPage({ action: 'setDefault', index: it.index }));
        ops.appendChild(b);
      }

      const eb = document.createElement('button');
      eb.className = 'btn small-btn';
      eb.textContent = '编辑';
      eb.addEventListener('click', () => startEdit(it));
      ops.appendChild(eb);

      const db = document.createElement('button');
      db.className = 'btn small-btn danger';
      db.textContent = '删除';
      db.addEventListener('click', () => {
        if (!confirm('确定删除该地址？')) return;
        mutateStartPage({ action: 'delete', index: it.index });
      });
      ops.appendChild(db);

      row.appendChild(info);
      row.appendChild(ops);
      spList.appendChild(row);
    });

    document.getElementById('startpageDisplay').textContent =
      (data && data.defaultUrl) || '未配置';
  }

  async function loadStartPages() {
    const r = await api('/api/startpages');
    if (r.ok && r.data) renderStartPages(r.data);
  }

  async function mutateStartPage(body) {
    const r = await api('/api/startpages', { method: 'POST', body });
    if (r.ok && r.data) {
      const wasEditing = editingIndex >= 0;
      renderStartPages(r.data);
      resetSpForm();
      toast(wasEditing ? '地址已更新' : '已保存', 'success');
    }
  }

  function resetSpForm() {
    editingIndex = -1;
    spUrl.value = '';
    spMode.value = '';
    spDefault.checked = false;
    btnSpAdd.textContent = '新增地址';
    btnSpCancel.hidden = true;
  }

  function startEdit(it) {
    editingIndex = it.index;
    spUrl.value = it.url;
    spMode.value = it.mode || '';
    spDefault.checked = !!it.default;
    btnSpAdd.textContent = '保存修改';
    btnSpCancel.hidden = false;
    spUrl.focus();
  }

  btnSpAdd.addEventListener('click', () => {
    mutateStartPage({
      action: editingIndex >= 0 ? 'update' : 'add',
      index: editingIndex,
      url: spUrl.value.trim(),
      mode: spMode.value.trim(),
      isDefault: spDefault.checked
    });
  });
  btnSpCancel.addEventListener('click', resetSpForm);

  document.getElementById('btnManageStartpages').addEventListener('click', () => {
    resetSpForm();
    startpageModal.hidden = false;
    loadStartPages();
  });

  // ---------------------------------------------------------------- 定时任务设置
  const scheduleModal = document.getElementById('scheduleModal');
  const scheduleCron = document.getElementById('scheduleCron');
  const scheduleInfo = document.getElementById('scheduleInfo');
  const btnSchedule = document.getElementById('btnSchedule');

  function scheduleRadio(enabled) {
    document.querySelectorAll('input[name="scheduleEnabled"]').forEach((r) => {
      r.checked = (r.value === '1') === enabled;
    });
  }

  function scheduleRadioValue() {
    const el = document.querySelector('input[name="scheduleEnabled"]:checked');
    return !!el && el.value === '1';
  }

  function renderScheduleInfo(d) {
    const lines = [];
    lines.push('状态：' + (d.enabled ? '<span class="on">已启用</span>' : '<span class="off">已禁用</span>'));
    lines.push('定时计划：<b>' + escHtml(d.cron || '') + '</b>');
    lines.push('下次执行：<b>' + escHtml(d.enabled && d.nextRunText ? d.nextRunText : '—') + '</b>');
    if (d.lastRunText) {
      lines.push('上次执行：' + escHtml(d.lastRunText) + '（' + escHtml(d.lastResult || '—') + '）');
    }
    scheduleInfo.innerHTML = lines.join('<br>');
  }

  /** 后端状态 / SSE schedule 事件统一入口 */
  function applySchedule(d) {
    if (!d) return;
    btnSchedule.classList.toggle('schedule-on', !!d.enabled);
    btnSchedule.title = d.enabled
      ? '定时任务已启用' + (d.nextRunText ? '，下次执行 ' + d.nextRunText : '')
      : '定时任务设置';
    // 弹窗打开时不覆盖用户正在编辑的内容, 只刷新只读信息
    if (scheduleModal.hidden) {
      scheduleRadio(!!d.enabled);
      scheduleCron.value = d.cron || '';
    }
    renderScheduleInfo(d);
  }

  async function refreshSchedule() {
    const r = await api('/api/schedule');
    if (r.ok && r.data) applySchedule(r.data);
  }

  btnSchedule.addEventListener('click', async () => {
    await refreshSchedule();
    scheduleModal.hidden = false;
  });

  document.querySelectorAll('.cron-presets .chip').forEach((chip) => {
    chip.addEventListener('click', () => { scheduleCron.value = chip.dataset.cron; });
  });

  document.getElementById('btnSaveSchedule').addEventListener('click', async () => {
    const cron = scheduleCron.value.trim();
    if (!cron) { toast('请填写定时计划', 'error'); return; }
    const res = await api('/api/schedule', {
      method: 'POST',
      body: { enabled: scheduleRadioValue(), cron }
    });
    if (!res.ok || !res.data) return;
    applySchedule(res.data);
    toast(res.data.enabled ? '定时任务已启用' : '定时任务已禁用', 'success');
    scheduleModal.hidden = true;
  });

  // ---------------------------------------------------------------- 控制面板: 开始 / 停止
  btnStart.addEventListener('click', async () => {
    const phpsessid = document.getElementById('phpsessid').value.trim();
    const res = await api('/api/crawl/start', {
      method: 'POST',
      body: { phpsessid, proxyHost: savedProxy.host, proxyPort: savedProxy.port }
    });
    if (res.ok && res.data && res.data.started) {
      toast('爬虫已启动', 'success');
      toggleButtons(true);
    }
  });

  btnStop.addEventListener('click', async () => {
    const res = await api('/api/crawl/stop', { method: 'POST' });
    if (res.ok && res.data && res.data.stopped) {
      toast('爬虫已停止', 'success');
      toggleButtons(false);
    } else {
      toast('停止失败', 'error');
    }
  });

  // ---------------------------------------------------------------- 启动
  async function bootstrap() {
    // 1) 拉当前配置填充表单
    const cfg = await api('/api/config');
    if (cfg.ok && cfg.data) {
      document.getElementById('inputSavePath').value = cfg.data.savePath || '';
      document.getElementById('proxyHost').value = (cfg.data.proxy && cfg.data.proxy.host) || '';
      document.getElementById('proxyPort').value = (cfg.data.proxy && cfg.data.proxy.port) || '';
      savedProxy = { host: (cfg.data.proxy && cfg.data.proxy.host) || '',
                     port: (cfg.data.proxy && cfg.data.proxy.port) || '' };
      document.getElementById('proxyDisplay').textContent =
        (cfg.data.proxy && cfg.data.proxy.host) ? cfg.data.proxy.host + ':' + cfg.data.proxy.port : '未配置';
      // 已保存的 cookie 回填到设置里 (默认密文显示, 可直接复制)
      phpsessidInput.value = cfg.data.phpsessid || '';
    }

    // 2) 起始页列表 (默认地址)
    await loadStartPages();

    // 3) 登录状态
    const me = await api('/api/me');
    if (me.ok && me.data && me.data.loggedIn) updateTopUser(me.data);

    // 4) 爬取状态
    const st = await api('/api/crawl/status');
    if (st.ok && st.data) {
      updateState(st.data.state || 'IDLE');
      toggleButtons(st.data.state === 'RUNNING');
    }

    // 5) 先把磁盘上已有的图片列出来 (刷新页面也不会丢)
    await loadImages(1);

    // 6) 定时任务状态 (启用时按钮高亮, 并显示下次执行时间)
    await refreshSchedule();

    // 7) 连上 SSE
    connectSSE();

    // 8) 周期刷新状态 (弥补 EventSource 偶尔丢包)
    setInterval(async () => {
      const r = await api('/api/crawl/status');
      if (r.ok && r.data) {
        const s = r.data.state;
        updateState(s);
        toggleButtons(s === 'RUNNING');
      }
      refreshSchedule();
    }, 15000);
  }

  document.addEventListener('DOMContentLoaded', bootstrap);
})();
