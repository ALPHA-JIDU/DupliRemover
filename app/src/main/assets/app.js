(function () {
  'use strict';

  const BATCH_SIZE = 20;
  const CATEGORIES = [
    { id: 'all', label: 'All' },
    { id: 'favorites', label: 'Bookmarks' },
    { id: 'photos', label: 'Photos' },
    { id: 'videos', label: 'Videos' },
    { id: 'audio', label: 'Audio' },
    { id: 'documents', label: 'Documents' },
    { id: 'apks', label: 'APKs' },
    { id: 'others', label: 'Others' }
  ];

  const MODE_LABELS = {
    size_only: 'Size only',
    partial_hash: 'Head & tail 64 KB',
    full_hash: 'Full SHA-256',
    mixed: 'All 3 stages'
  };

  const state = {
    hasPermission: false,
    permissionAttempted: false,
    themeMode: 'system',
    activeTab: 'scan',
    volumes: [],
    selectedFolders: [],
    excludedFolders: [],
    favoriteFolders: [],
    favoriteFiles: [],
    favoriteFileSet: new Set(),
    hasResults: false,
    progress: {
      state: 'idle',
      scanMode: 'mixed',
      scanModeLabel: 'All 3 stages',
      stage: 'walking',
      stageLabel: 'Scanning folders',
      currentFolder: '',
      currentFile: '',
      filesScanned: 0,
      candidatesFound: 0,
      hashedCount: 0,
      hashTotal: 0,
      bytesProcessed: 0,
      bytesTotal: 0,
      stageStep: 1,
      stageTotal: 3,
      isIndeterminate: false,
      percent: 0,
      speedBytesPerSec: 0,
      etaSeconds: -1,
      groupCount: 0,
      totalWastedBytes: 0,
      cacheHits: 0,
      skippedCount: 0,
      errorMessage: null
    },
    quickFolders: [],
    minFileSizeBytes: 0,
    scanCategories: [],
    includeHiddenFolders: true,
    autoExpireBin: false,
    keepScreenOn: false,
    filter: 'all',
    searchQuery: '',
    folderFilter: '',
    availableFolders: [],
    sortBy: 'wasted',
    loadedGroups: [],
    groupIndex: new Map(),
    categoryCounts: {},
    totalGroups: 0,
    totalWastedBytes: 0,
    hasMoreGroups: false,
    selectedPaths: new Set(),
    selectedBytesMap: new Map(),
    fullGroupDeleteIds: new Set(),
    autoSelectTotalBytes: 0,
    binItems: [],
    binTotalBytes: 0,
    selectedBinIds: new Set(),
    cacheCount: 0,
    confirmCallback: null,
    previewTarget: null,
    toastTimer: null
  };

  let searchDebounceTimer = null;

  const MAX_CONCURRENT_THUMBS = 4;
  let thumbQueue = [];
  let thumbInFlight = 0;
  let thumbPaused = false;
  let thumbObserver = null;

  function ensureThumbObserver() {
    if (thumbObserver || !('IntersectionObserver' in window)) return thumbObserver;
    thumbObserver = new IntersectionObserver((entries) => {
      entries.forEach((entry) => {
        if (!entry.isIntersecting) return;
        const img = entry.target;
        thumbObserver.unobserve(img);
        enqueueThumb(img);
      });
    }, { root: el('main-content'), rootMargin: '220px 0px' });
    return thumbObserver;
  }

  function clearThumbQueue() {
    thumbQueue = [];
    if (thumbObserver) {
      thumbObserver.disconnect();
      thumbObserver = null;
    }
  }

  function enqueueThumb(img) {
    if (!img || !img.dataset || !img.dataset.thumbSrc) return;
    const src = img.dataset.thumbSrc;
    delete img.dataset.thumbSrc;
    const priority = img.dataset.thumbCat === 'photos' ? 0 : 1;
    thumbQueue.push({ img, src, priority });
    thumbQueue.sort((a, b) => a.priority - b.priority);
    pumpThumbQueue();
  }

  function observeThumb(img) {
    if (!img || !img.dataset.thumbSrc) return;
    const obs = ensureThumbObserver();
    if (obs) {
      obs.observe(img);
    } else {
      enqueueThumb(img);
    }
  }

  function pumpThumbQueue() {
    if (thumbPaused) return;
    while (thumbInFlight < MAX_CONCURRENT_THUMBS && thumbQueue.length > 0) {
      const job = thumbQueue.shift();
      if (!job.img.isConnected) continue;
      thumbInFlight++;
      const finish = () => {
        thumbInFlight = Math.max(0, thumbInFlight - 1);
        pumpThumbQueue();
      };
      job.img.addEventListener('load', () => {
        job.img.classList.add('is-loaded');
        finish();
      }, { once: true });
      job.img.addEventListener('error', () => {
        const box = job.img.parentElement;
        if (box) box.innerHTML = categorySvg(job.img.dataset.thumbCat || 'others');
        finish();
      }, { once: true });
      job.img.src = job.src;
    }
  }

  function bridge() {
    return window.AndroidBridge || null;
  }

  function safeParse(str, fallback) {
    if (!str) return fallback;
    try {
      return typeof str === 'string' ? JSON.parse(str) : str;
    } catch (_) {
      return fallback;
    }
  }

  function formatBytes(bytes) {
    const n = Number(bytes) || 0;
    if (n <= 0) return '0 B';
    const units = ['B', 'KB', 'MB', 'GB', 'TB'];
    const idx = Math.min(units.length - 1, Math.floor(Math.log(n) / Math.log(1024)));
    const val = n / Math.pow(1024, idx);
    return (idx === 0 ? Math.round(val) : val.toFixed(val >= 100 ? 0 : val >= 10 ? 1 : 2)) + ' ' + units[idx];
  }

  function formatDate(ms) {
    if (!ms) return '';
    try {
      const d = new Date(ms);
      return d.toLocaleDateString(undefined, { year: 'numeric', month: 'short', day: 'numeric' });
    } catch (_) {
      return '';
    }
  }

  function escapeHtml(text) {
    return String(text || '')
      .replace(/&/g, '&amp;')
      .replace(/</g, '&lt;')
      .replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;')
      .replace(/'/g, '&#39;');
  }

  function el(id) {
    return document.getElementById(id);
  }

  function showToast(message) {
    const node = el('toast');
    node.textContent = message;
    node.classList.remove('hidden');
    clearTimeout(state.toastTimer);
    state.toastTimer = setTimeout(() => {
      node.classList.add('hidden');
    }, 2600);
  }

  function starSvg(filled, size) {
    const px = size || 20;
    return '<svg width="' + px + '" height="' + px + '" viewBox="0 0 24 24" fill="' + (filled ? 'currentColor' : 'none') + '" stroke="currentColor" stroke-width="1.9" stroke-linejoin="round"><polygon points="12 2 15.09 8.26 22 9.27 17 14.14 18.18 21.02 12 17.77 5.82 21.02 7 14.14 2 9.27 8.91 8.26 12 2"/></svg>';
  }

  function categorySvg(cat) {
    switch (cat) {
      case 'photos':
        return '<svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8"><rect x="3" y="3" width="18" height="18" rx="2"/><circle cx="9" cy="9" r="2"/><path d="m21 15-5-5L5 21"/></svg>';
      case 'videos':
        return '<svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8"><rect x="2" y="5" width="14" height="14" rx="2"/><path d="m16 10 6-3v10l-6-3Z"/></svg>';
      case 'audio':
        return '<svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8"><path d="M9 18V5l12-2v13"/><circle cx="6" cy="18" r="3"/><circle cx="18" cy="16" r="3"/></svg>';
      case 'documents':
        return '<svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8"><path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8Z"/><path d="M14 2v6h6M8 13h8M8 17h5"/></svg>';
      case 'apks':
        return '<svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8"><path d="m7.5 4.27 9 5.15M21 8a2 2 0 0 0-1-1.73l-7-4a2 2 0 0 0-2 0l-7 4A2 2 0 0 0 3 8v8a2 2 0 0 0 1 1.73l7 4a2 2 0 0 0 2 0l7-4A2 2 0 0 0 21 16Z"/><path d="m3.3 7 8.7 5 8.7-5M12 22V12"/></svg>';
      default:
        return '<svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8"><path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8Z"/><path d="M14 2v6h6"/></svg>';
    }
  }

  function applyTheme(mode) {
    state.themeMode = mode || 'system';
    document.documentElement.setAttribute('data-theme', state.themeMode);
    document.querySelectorAll('[data-theme-choice]').forEach((btn) => {
      const active = btn.getAttribute('data-theme-choice') === state.themeMode;
      btn.classList.toggle('active', active);
      btn.setAttribute('aria-checked', String(active));
    });
  }

  function syncFavoritesFromBridge() {
    if (!bridge() || !bridge().getFavorites) return;
    const data = safeParse(bridge().getFavorites(), { files: [], folders: [] });
    state.favoriteFiles = data.files || [];
    state.favoriteFolders = data.folders || [];
    state.favoriteFileSet = new Set(state.favoriteFiles.map((f) => f.path));
  }

  function setTab(tab) {
    state.activeTab = tab;
    renderVisibility();
    if (tab === 'results') {
      loadGroups(true);
    } else if (tab === 'saved') {
      refreshSavedView();
    } else if (tab === 'bin') {
      refreshBin();
    } else if (tab === 'scan') {
      renderScanView();
    } else if (tab === 'settings') {
      renderSettingsView();
    }
    renderSelectionBar();
  }

  function renderVisibility() {
    const permView = el('view-permission');
    const views = {
      scan: el('view-scan'),
      results: el('view-results'),
      saved: el('view-saved'),
      bin: el('view-bin'),
      settings: el('view-settings')
    };

    const titles = {
      scan: 'Duplicate Finder',
      results: 'Results',
      saved: 'Saved',
      bin: 'Recycle bin',
      settings: 'Settings'
    };

    if (!state.hasPermission) {
      permView.classList.remove('hidden');
      Object.values(views).forEach((v) => v.classList.add('hidden'));
      el('permission-refused-note').classList.toggle('hidden', !state.permissionAttempted);
      el('topbar-title').textContent = 'Duplicate Finder';
      el('topbar-meta').textContent = '';
    } else {
      permView.classList.add('hidden');
      Object.entries(views).forEach(([key, node]) => {
        node.classList.toggle('hidden', key !== state.activeTab);
      });
      el('topbar-title').textContent = titles[state.activeTab] || 'Duplicate Finder';
      if (state.activeTab === 'results' && state.totalGroups > 0) {
        el('topbar-meta').textContent = formatBytes(state.totalWastedBytes);
      } else if (state.activeTab === 'saved') {
        const total = state.favoriteFiles.length + state.favoriteFolders.length;
        el('topbar-meta').textContent = total > 0 ? String(total) : '';
      } else if (state.activeTab === 'bin' && state.binItems.length > 0) {
        el('topbar-meta').textContent = formatBytes(state.binTotalBytes);
      } else {
        el('topbar-meta').textContent = '';
      }
    }

    document.querySelectorAll('.nav-btn').forEach((btn) => {
      btn.classList.toggle('active', btn.getAttribute('data-tab') === state.activeTab);
    });
    el('nav-bin-count').textContent = state.binItems.length > 0 ? '(' + state.binItems.length + ')' : '';
    const savedTotal = state.favoriteFiles.length + state.favoriteFolders.length;
    el('nav-saved-count').textContent = savedTotal > 0 ? '(' + savedTotal + ')' : '';
  }

  function startScanWithMode(scanMode) {
    if (!bridge()) return;
    state.selectedPaths.clear();
    state.selectedBytesMap.clear();
    state.fullGroupDeleteIds.clear();
    state.autoSelectTotalBytes = 0;
    el('results-failure-banner').classList.add('hidden');
    if (bridge().startScanWithMode) {
      bridge().startScanWithMode(JSON.stringify(state.selectedFolders), scanMode);
    } else {
      bridge().startScan(JSON.stringify(state.selectedFolders));
    }
  }

  function handleScanAnother() {
    state.selectedPaths.clear();
    state.selectedBytesMap.clear();
    state.fullGroupDeleteIds.clear();
    state.autoSelectTotalBytes = 0;
    state.loadedGroups = [];
    state.groupIndex.clear();
    state.totalGroups = 0;
    state.hasResults = false;
    state.progress = Object.assign({}, state.progress, {
      state: 'idle',
      percent: 0,
      isIndeterminate: false,
      bytesProcessed: 0,
      bytesTotal: 0,
      currentFile: '',
      currentFolder: '',
      errorMessage: null
    });
    if (bridge() && bridge().clearScanResults) {
      bridge().clearScanResults();
    }
    setTab('scan');
    el('main-content').scrollTop = 0;
  }

  function renderScanView() {
    const volContainer = el('volumes-list');
    if (!state.volumes.length) {
      volContainer.innerHTML = '<div class="list-row"><span class="meta-text">No storage detected</span></div>';
    } else {
      volContainer.innerHTML = state.volumes.map((v) => {
        const used = Math.max(0, (v.totalBytes || 0) - (v.freeBytes || 0));
        const pct = v.totalBytes > 0 ? Math.min(100, Math.round((used / v.totalBytes) * 100)) : 0;
        return (
          '<div class="list-row">' +
            '<div class="row-between">' +
              '<div style="min-width:0">' +
                '<div class="body-strong">' + escapeHtml(v.label) + '</div>' +
                '<div class="meta-text">' + escapeHtml(v.path) + '</div>' +
              '</div>' +
              '<div class="meta-strong tabular">' + formatBytes(v.freeBytes) + ' free</div>' +
            '</div>' +
            '<div class="volume-bar"><div class="volume-bar-fill" style="width:' + pct + '%"></div></div>' +
          '</div>'
        );
      }).join('');
    }

    el('scan-cache-meta').textContent = state.cacheCount > 0 ? state.cacheCount + ' cached' : '';

    const listEl = el('selected-folders-list');
    const descEl = el('scan-scope-desc');
    if (state.selectedFolders.length === 0) {
      listEl.classList.add('hidden');
      descEl.classList.remove('hidden');
      descEl.textContent = 'All storage';
    } else {
      descEl.classList.add('hidden');
      listEl.classList.remove('hidden');
      listEl.innerHTML = state.selectedFolders.map((folder) => {
        const isFav = state.favoriteFolders.includes(folder);
        return (
          '<div class="folder-item">' +
            '<span class="folder-path">' + escapeHtml(folder) + '</span>' +
            '<div class="folder-actions">' +
              '<button class="icon-btn icon-btn-sm star-btn' + (isFav ? ' starred' : '') + '" type="button" data-fav-folder="' + escapeHtml(folder) + '" aria-label="Bookmark folder">' +
                starSvg(isFav, 17) +
              '</button>' +
              '<button class="icon-btn icon-btn-sm" type="button" data-remove-scan-folder="' + escapeHtml(folder) + '" aria-label="Remove folder">' +
                '<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M18 6 6 18M6 6l12 12"/></svg>' +
              '</button>' +
            '</div>' +
          '</div>'
        );
      }).join('');

      listEl.querySelectorAll('[data-fav-folder]').forEach((btn) => {
        btn.addEventListener('click', () => {
          const path = btn.getAttribute('data-fav-folder');
          if (bridge() && bridge().toggleFavoriteFolder) {
            state.favoriteFolders = safeParse(bridge().toggleFavoriteFolder(path), []);
            showToast(state.favoriteFolders.includes(path) ? 'Folder saved' : 'Folder removed');
            renderScanView();
            renderVisibility();
          }
        });
      });

      listEl.querySelectorAll('[data-remove-scan-folder]').forEach((btn) => {
        btn.addEventListener('click', () => {
          const path = btn.getAttribute('data-remove-scan-folder');
          state.selectedFolders = state.selectedFolders.filter((p) => p !== path);
          if (bridge()) bridge().setSelectedFolders(JSON.stringify(state.selectedFolders));
          renderScanView();
        });
      });
    }

    // Quick preset folders (DCIM, Pictures, Downloads, etc.)
    const presetStrip = el('quick-folders-strip');
    if (presetStrip) {
      if (!state.quickFolders || state.quickFolders.length === 0) {
        presetStrip.classList.add('hidden');
        presetStrip.innerHTML = '';
      } else {
        presetStrip.classList.remove('hidden');
        presetStrip.innerHTML = state.quickFolders.map((qf) => {
          const active = state.selectedFolders.includes(qf.path);
          return '<button class="chip-btn chip-btn-sm' + (active ? ' active' : '') + '" type="button" data-quick-preset="' + escapeHtml(qf.path) + '">' + escapeHtml(qf.label) + '</button>';
        }).join('');
        presetStrip.querySelectorAll('[data-quick-preset]').forEach((btn) => {
          btn.addEventListener('click', () => {
            const p = btn.getAttribute('data-quick-preset');
            if (state.selectedFolders.includes(p)) {
              state.selectedFolders = state.selectedFolders.filter((x) => x !== p);
            } else {
              state.selectedFolders = state.selectedFolders.concat([p]);
            }
            if (bridge()) bridge().setSelectedFolders(JSON.stringify(state.selectedFolders));
            renderScanView();
          });
        });
      }
    }

    // Sync pre-scan filter controls
    const minSizeSel = el('scan-min-size');
    if (minSizeSel) minSizeSel.value = String(state.minFileSizeBytes || 0);
    document.querySelectorAll('[data-scan-cat]').forEach((btn) => {
      const cat = btn.getAttribute('data-scan-cat');
      btn.classList.toggle('active', state.scanCategories.includes(cat));
    });
    const scanHiddenCb = el('toggle-scan-hidden');
    if (scanHiddenCb) scanHiddenCb.checked = Boolean(state.includeHiddenFolders);

    const p = state.progress;
    const isRunning = p.state === 'scanning' || p.state === 'paused';
    const hasCompletedOrExisting = p.state === 'completed' || p.state === 'cancelled' || state.hasResults || state.totalGroups > 0;

    el('scan-progress-card').classList.toggle('hidden', !isRunning && p.state !== 'error');
    el('scan-summary-card').classList.toggle('hidden', !hasCompletedOrExisting || isRunning);
    el('scan-cta-wrap').classList.toggle('hidden', isRunning);

    if (isRunning || p.state === 'error') {
      const isPaused = p.state === 'paused';
      const indeterminate = Boolean(p.isIndeterminate) && p.state !== 'error';
      const pct = Math.min(100, Math.max(0, Number(p.percent) || 0));

      el('progress-stage-label').textContent = isPaused ? 'Paused' : (p.stageLabel || 'Scanning');
      const stepText = p.stageTotal > 1 ? 'Step ' + (p.stageStep || 1) + '/' + p.stageTotal : '';
      const modeText = p.scanModeLabel || MODE_LABELS[p.scanMode] || '';
      el('progress-stage-step').textContent = [modeText, stepText].filter(Boolean).join(' · ');

      el('progress-percent').textContent = indeterminate ? 'Indexing' : pct + '%';

      const fill = el('progress-fill');
      const track = el('progress-track');
      fill.classList.toggle('indeterminate', indeterminate);
      fill.classList.toggle('paused', isPaused);
      if (indeterminate) {
        fill.style.width = '';
        track.removeAttribute('aria-valuenow');
      } else {
        fill.style.width = pct + '%';
        track.setAttribute('aria-valuenow', String(pct));
      }

      // Real numeric subline: file ratio + byte ratio + live speed + ETA
      const parts = [];
      if (indeterminate) {
        if (p.bytesProcessed > 0) parts.push(formatBytes(p.bytesProcessed) + ' found');
      } else {
        if (p.hashTotal > 0) parts.push((p.hashedCount || 0) + ' / ' + p.hashTotal);
        if (p.bytesTotal > 0) parts.push(formatBytes(p.bytesProcessed || 0) + ' / ' + formatBytes(p.bytesTotal));
        if (!isPaused && p.speedBytesPerSec > 0) parts.push(formatBytes(p.speedBytesPerSec) + '/s');
        if (!isPaused && p.etaSeconds >= 0) parts.push('~' + formatEta(p.etaSeconds));
      }
      el('progress-subline').textContent = parts.join(' · ');

      const activeDisplay = p.currentFile
        ? (p.currentFolder ? p.currentFolder + '/' + p.currentFile : p.currentFile)
        : (p.currentFolder || '');
      el('progress-active-path').textContent = activeDisplay;

      el('progress-files').textContent = String(p.filesScanned || 0);
      el('progress-cache').textContent = String(p.cacheHits || 0);
      el('progress-skipped').textContent = String(p.skippedCount || 0);
      el('btn-pause-resume').textContent = isPaused ? 'Resume' : 'Pause';
      el('btn-pause-resume').classList.toggle('hidden', p.state === 'error');

      const errBox = el('progress-error');
      if (p.state === 'error' && p.errorMessage) {
        errBox.textContent = p.errorMessage;
        errBox.classList.remove('hidden');
      } else {
        errBox.classList.add('hidden');
      }
    }

    if (hasCompletedOrExisting && !isRunning) {
      el('summary-heading').textContent = p.state === 'cancelled' ? 'Stopped' : 'Complete';
      el('summary-mode-label').textContent = p.scanModeLabel || MODE_LABELS[p.scanMode] || '';
      el('summary-groups').textContent = String(p.groupCount || state.totalGroups || 0);
      el('summary-wasted').textContent = formatBytes(p.totalWastedBytes || state.totalWastedBytes || 0);
      el('summary-detail').textContent =
        (p.filesScanned || 0) + ' scanned · ' +
        (p.cacheHits || 0) + ' cached · ' +
        (p.skippedCount || 0) + ' skipped';
    }
  }

  function renderFilterTabs() {
    const strip = el('filter-strip');
    strip.innerHTML = CATEGORIES.map((cat) => {
      const count = state.categoryCounts[cat.id];
      const suffix = typeof count === 'number' ? ' ' + count : '';
      const active = state.filter === cat.id ? ' active' : '';
      return '<button class="filter-tab' + active + '" role="tab" aria-selected="' + (state.filter === cat.id) + '" data-filter="' + cat.id + '" type="button">' + escapeHtml(cat.label + suffix) + '</button>';
    }).join('');
    strip.querySelectorAll('[data-filter]').forEach((btn) => {
      btn.addEventListener('click', () => {
        state.filter = btn.getAttribute('data-filter');
        loadGroups(true);
      });
    });
  }

  function formatEta(seconds) {
    const s = Math.max(0, Math.round(Number(seconds) || 0));
    if (s < 60) return s + 's left';
    if (s < 3600) return Math.floor(s / 60) + 'm ' + (s % 60) + 's left';
    return Math.floor(s / 3600) + 'h ' + Math.floor((s % 3600) / 60) + 'm left';
  }

  function renderFolderFilterOptions() {
    const sel = el('results-folder-filter');
    if (!sel) return;
    const current = state.folderFilter || '';
    const folders = state.availableFolders || [];
    let html = '<option value="">All folders</option>';
    folders.forEach((f) => {
      const label = f.split('/').slice(-2).join('/') || f;
      const selected = f === current ? ' selected' : '';
      html += '<option value="' + escapeHtml(f) + '"' + selected + '>' + escapeHtml(label) + '</option>';
    });
    sel.innerHTML = html;
    sel.value = folders.includes(current) ? current : '';
  }

  function loadGroups(reset) {
    if (!bridge()) return;
    syncFavoritesFromBridge();
    const offset = reset ? 0 : state.loadedGroups.length;
    const raw = bridge().getGroupsPageFiltered
      ? bridge().getGroupsPageFiltered(state.filter, state.sortBy, state.searchQuery, state.folderFilter, offset, BATCH_SIZE)
      : bridge().getGroupsPage(state.filter, state.sortBy, offset, BATCH_SIZE);
    const data = safeParse(raw, { totalGroups: 0, totalWastedBytes: 0, categoryCounts: {}, availableFolders: [], groups: [], hasMore: false });

    state.totalGroups = data.totalGroups || 0;
    state.totalWastedBytes = data.totalWastedBytes || 0;
    state.categoryCounts = data.categoryCounts || {};
    state.availableFolders = data.availableFolders || [];
    state.hasMoreGroups = Boolean(data.hasMore);
    state.hasResults = ((data.categoryCounts && data.categoryCounts.all) || 0) > 0;
    renderFolderFilterOptions();

    if (reset) {
      clearThumbQueue();
      state.loadedGroups = data.groups || [];
      state.groupIndex.clear();
      el('groups-container').innerHTML = '';
    } else {
      state.loadedGroups = state.loadedGroups.concat(data.groups || []);
    }

    (data.groups || []).forEach((g) => {
      (g.files || []).forEach((f) => {
        state.groupIndex.set(f.path, { group: g, file: f });
      });
    });

    renderFilterTabs();
    renderResultsMeta();
    appendGroupCards(data.groups || [], offset);
    el('results-empty').classList.toggle('hidden', state.totalGroups > 0);
    el('load-more-sentinel').classList.toggle('hidden', !state.hasMoreGroups);

    const canScanAnother = state.progress.state === 'completed' || state.progress.state === 'cancelled' || state.hasResults;
    el('btn-results-scan-another').classList.toggle('hidden', !canScanAnother);

    renderVisibility();
  }

  function renderResultsMeta() {
    el('results-summary-text').textContent = state.totalGroups === 0
      ? '0 groups'
      : state.totalGroups + ' group' + (state.totalGroups === 1 ? '' : 's') + ' · ' + formatBytes(state.totalWastedBytes);
  }

  function fileStatusHtml(file, isSelected) {
    const deleteTag = isSelected ? ' · <span class="file-state-remove">Bin</span>' : '';
    return formatBytes(file.size) + ' · ' + escapeHtml(formatDate(file.lastModified)) + deleteTag;
  }

  function toggleFavoriteForFile(file) {
    if (!bridge() || !bridge().toggleFavoriteFile) return;
    const res = safeParse(bridge().toggleFavoriteFile(JSON.stringify({
      path: file.path,
      name: file.name,
      parentPath: file.parentPath,
      size: file.size,
      lastModified: file.lastModified,
      category: file.category,
      mimeType: file.mimeType
    })), { isFavorite: false });
    syncFavoritesFromBridge();
    updateRowFavoriteVisual(file.path, Boolean(res.isFavorite));
    if (state.previewTarget && state.previewTarget.file.path === file.path) {
      updatePreviewStar(Boolean(res.isFavorite));
    }
    showToast(res.isFavorite ? 'Bookmarked' : 'Removed');
    renderVisibility();
    if (state.activeTab === 'saved') refreshSavedView();
  }

  function updateRowFavoriteVisual(path, isFav) {
    el('groups-container').querySelectorAll('.file-row').forEach((row) => {
      if (row.dataset.path === path) {
        const star = row.querySelector('.star-btn');
        if (star) {
          star.classList.toggle('starred', isFav);
          star.innerHTML = starSvg(isFav, 15);
          star.setAttribute('aria-label', isFav ? 'Remove bookmark' : 'Bookmark file');
        }
      }
    });
  }

  function updatePreviewStar(isFav) {
    const btn = el('preview-favorite-btn');
    btn.classList.toggle('starred', isFav);
    btn.innerHTML = starSvg(isFav, 19);
    btn.setAttribute('aria-label', isFav ? 'Remove bookmark' : 'Bookmark file');
  }

  function appendGroupCards(groups, offset) {
    const container = el('groups-container');
    const frag = document.createDocumentFragment();
    const baseOffset = Number(offset) || 0;

    groups.forEach((group, idx) => {
      const card = document.createElement('article');
      card.className = 'group-card';
      card.dataset.groupId = group.id;

      const groupNumber = group.indexNumber || (baseOffset + idx + 1);
      const scanType = group.matchModeLabel || MODE_LABELS[group.matchMode] || 'All 3 stages';
      const isFullGroupSelected = state.fullGroupDeleteIds.has(group.id) ||
        (group.files.length > 0 && group.files.every((f) => state.selectedPaths.has(f.path)));

      const header = document.createElement('div');
      header.className = 'group-header';
      header.innerHTML =
        '<div class="group-header-info">' +
          '<span class="group-num">#' + groupNumber + '</span>' +
          '<span class="group-meta tabular">' +
            formatBytes(group.size) + ' · ' +
            group.files.length + ' copies · ' +
            escapeHtml(scanType) +
          '</span>' +
        '</div>' +
        '<label class="group-delete-label" aria-label="Delete entire group #' + groupNumber + '">' +
          '<input type="checkbox" class="group-delete-checkbox" ' + (isFullGroupSelected ? 'checked' : '') + ' />' +
          '<span>Delete group</span>' +
        '</label>';

      const groupCheckbox = header.querySelector('.group-delete-checkbox');
      groupCheckbox.addEventListener('change', () => {
        toggleFullGroupDelete(group, groupCheckbox.checked, card);
      });
      card.appendChild(header);

      group.files.forEach((file) => {
        const isSelected = state.selectedPaths.has(file.path);
        const isFav = Boolean(file.isFavorite || state.favoriteFileSet.has(file.path));
        const row = document.createElement('div');
        row.className = 'file-row' + (isSelected ? ' selected' : '');
        row.dataset.path = file.path;

        const thumbHtml = (file.category === 'photos' || file.category === 'videos') && file.thumbUrl
          ? '<img data-thumb-src="' + escapeHtml(file.thumbUrl) + '" data-thumb-cat="' + escapeHtml(file.category) + '" alt="" decoding="async" />'
          : categorySvg(file.category);

        row.innerHTML =
          '<div class="file-side-controls">' +
            '<label class="check-hitbox" aria-label="Select ' + escapeHtml(file.name) + '">' +
              '<input type="checkbox" ' + (isSelected ? 'checked' : '') + ' />' +
            '</label>' +
            '<button class="star-btn star-btn-compact' + (isFav ? ' starred' : '') + '" type="button" data-fav-path="' + escapeHtml(file.path) + '" aria-label="' + (isFav ? 'Remove bookmark' : 'Bookmark file') + '">' +
              starSvg(isFav, 15) +
            '</button>' +
          '</div>' +
          '<button type="button" class="thumb-box thumb-btn" aria-label="Preview ' + escapeHtml(file.name) + '">' +
            thumbHtml +
          '</button>' +
          '<div class="file-info">' +
            '<div class="file-name">' + escapeHtml(file.name) + '</div>' +
            '<div class="file-path">' + escapeHtml(file.parentPath) + '</div>' +
            '<div class="file-sub tabular">' + fileStatusHtml(file, isSelected) + '</div>' +
          '</div>';

        const img = row.querySelector('img');
        if (img) {
          observeThumb(img);
        }

        const checkbox = row.querySelector('input[type="checkbox"]');
        checkbox.addEventListener('change', () => {
          toggleFileSelection(group, file, checkbox.checked, checkbox);
        });

        row.querySelector('.thumb-btn').addEventListener('click', () => openPreview(group, file));
        row.querySelector('.file-info').addEventListener('click', () => openPreview(group, file));
        row.querySelector('[data-fav-path]').addEventListener('click', (e) => {
          e.stopPropagation();
          toggleFavoriteForFile(file);
        });

        card.appendChild(row);
      });

      frag.appendChild(card);
    });

    container.appendChild(frag);
  }

  function toggleFullGroupDelete(group, shouldDeleteAll, cardEl) {
    if (shouldDeleteAll) {
      state.fullGroupDeleteIds.add(group.id);
      group.files.forEach((f) => {
        state.selectedPaths.add(f.path);
        state.selectedBytesMap.set(f.path, f.size);
        updateRowSelectionVisual(f.path, true);
      });
    } else {
      state.fullGroupDeleteIds.delete(group.id);
      group.files.forEach((f) => {
        state.selectedPaths.delete(f.path);
        state.selectedBytesMap.delete(f.path);
        updateRowSelectionVisual(f.path, false);
      });
    }
    const headerCb = cardEl ? cardEl.querySelector('.group-delete-checkbox') : null;
    if (headerCb) headerCb.checked = shouldDeleteAll;
    renderSelectionBar();
  }

  function refreshSavedView() {
    syncFavoritesFromBridge();

    const folderEmpty = el('fav-folders-empty');
    const folderList = el('fav-folders-list');
    el('fav-folders-count').textContent = String(state.favoriteFolders.length);
    if (state.favoriteFolders.length === 0) {
      folderEmpty.classList.remove('hidden');
      folderList.classList.add('hidden');
    } else {
      folderEmpty.classList.add('hidden');
      folderList.classList.remove('hidden');
      folderList.innerHTML = state.favoriteFolders.map((folder) => (
        '<div class="list-row row-between">' +
          '<div class="folder-path">' + escapeHtml(folder) + '</div>' +
          '<div class="folder-actions">' +
            '<button class="text-btn" type="button" data-quick-scan="' + escapeHtml(folder) + '">Scan</button>' +
            '<button class="icon-btn icon-btn-sm star-btn starred" type="button" data-unfav-folder="' + escapeHtml(folder) + '" aria-label="Remove folder">' +
              starSvg(true, 17) +
            '</button>' +
          '</div>' +
        '</div>'
      )).join('');

      folderList.querySelectorAll('[data-quick-scan]').forEach((btn) => {
        btn.addEventListener('click', () => {
          const folder = btn.getAttribute('data-quick-scan');
          state.selectedFolders = [folder];
          if (bridge()) bridge().setSelectedFolders(JSON.stringify(state.selectedFolders));
          setTab('scan');
        });
      });

      folderList.querySelectorAll('[data-unfav-folder]').forEach((btn) => {
        btn.addEventListener('click', () => {
          const folder = btn.getAttribute('data-unfav-folder');
          if (bridge() && bridge().toggleFavoriteFolder) {
            state.favoriteFolders = safeParse(bridge().toggleFavoriteFolder(folder), []);
            refreshSavedView();
          }
        });
      });
    }

    const fileEmpty = el('fav-files-empty');
    const fileList = el('fav-files-list');
    el('fav-files-count').textContent = String(state.favoriteFiles.length);
    if (state.favoriteFiles.length === 0) {
      fileEmpty.classList.remove('hidden');
      fileList.classList.add('hidden');
    } else {
      fileEmpty.classList.add('hidden');
      fileList.classList.remove('hidden');
      fileList.innerHTML = state.favoriteFiles.map((file) => {
        const thumbHtml = (file.category === 'photos' && file.thumbUrl)
          ? '<img data-thumb-src="' + escapeHtml(file.thumbUrl) + '" data-thumb-cat="' + escapeHtml(file.category) + '" alt="" decoding="async" />'
          : categorySvg(file.category);
        return (
          '<div class="list-row saved-file-row" data-saved-path="' + escapeHtml(file.path) + '">' +
            '<button type="button" class="thumb-box thumb-btn thumb-box-bin" data-open-saved="' + escapeHtml(file.path) + '" aria-label="Open ' + escapeHtml(file.name) + '">' + thumbHtml + '</button>' +
            '<div class="file-info" data-open-saved="' + escapeHtml(file.path) + '">' +
              '<div class="file-name">' + escapeHtml(file.name) + '</div>' +
              '<div class="file-path">' + escapeHtml(file.parentPath) + '</div>' +
              '<div class="file-sub tabular">' + formatBytes(file.size) + ' · ' + escapeHtml(formatDate(file.lastModified)) + '</div>' +
            '</div>' +
            '<button class="icon-btn icon-btn-sm star-btn starred" type="button" data-unfav-file="' + escapeHtml(file.path) + '" aria-label="Remove bookmark">' +
              starSvg(true, 17) +
            '</button>' +
          '</div>'
        );
      }).join('');

      fileList.querySelectorAll('img').forEach((img) => {
        observeThumb(img);
      });

      fileList.querySelectorAll('[data-open-saved]').forEach((btn) => {
        btn.addEventListener('click', () => {
          const path = btn.getAttribute('data-open-saved');
          const item = state.favoriteFiles.find((f) => f.path === path);
          if (item && bridge()) bridge().openFile(item.path, item.mimeType);
        });
      });

      fileList.querySelectorAll('[data-unfav-file]').forEach((btn) => {
        btn.addEventListener('click', () => {
          const path = btn.getAttribute('data-unfav-file');
          if (bridge() && bridge().removeFavoriteFile) {
            bridge().removeFavoriteFile(path);
            showToast('Removed');
            refreshSavedView();
          }
        });
      });
    }

    renderVisibility();
  }

  function toggleFileSelection(group, file, shouldSelect, checkboxEl) {
    if (shouldSelect) {
      if (!state.fullGroupDeleteIds.has(group.id)) {
        const selectedCountInGroup = group.files.filter((f) => state.selectedPaths.has(f.path)).length;
        if (selectedCountInGroup >= group.files.length - 1) {
          if (checkboxEl) checkboxEl.checked = false;
          showToast('Use "Delete group" to remove all copies');
          return;
        }
      }
      state.selectedPaths.add(file.path);
      state.selectedBytesMap.set(file.path, file.size);
    } else {
      state.selectedPaths.delete(file.path);
      state.selectedBytesMap.delete(file.path);
      if (state.fullGroupDeleteIds.has(group.id)) {
        state.fullGroupDeleteIds.delete(group.id);
        const card = el('groups-container').querySelector('[data-group-id="' + CSS.escape(group.id) + '"]');
        const headerCb = card ? card.querySelector('.group-delete-checkbox') : null;
        if (headerCb) headerCb.checked = false;
      }
    }
    updateRowSelectionVisual(file.path, shouldSelect);
    renderSelectionBar();
  }

  function updateRowSelectionVisual(path, isSelected) {
    el('groups-container').querySelectorAll('.file-row').forEach((row) => {
      if (row.dataset.path === path) {
        row.classList.toggle('selected', isSelected);
        const cb = row.querySelector('input[type="checkbox"]');
        if (cb) cb.checked = isSelected;
        const sub = row.querySelector('.file-sub');
        const info = state.groupIndex.get(path);
        if (sub && info) {
          sub.innerHTML = fileStatusHtml(info.file, isSelected);
        }
      }
    });
  }

  function applyAutoSelect(mode, preferredFolder) {
    state.fullGroupDeleteIds.clear();
    if (mode === 'clear') {
      state.selectedPaths.clear();
      state.selectedBytesMap.clear();
      state.autoSelectTotalBytes = 0;
      loadGroups(true);
      renderSelectionBar();
      return;
    }
    if (!bridge()) return;
    const raw = bridge().computeAutoSelect(mode, preferredFolder || '', state.filter);
    const data = safeParse(raw, { paths: [], totalBytes: 0 });
    state.selectedPaths.clear();
    state.selectedBytesMap.clear();
    (data.paths || []).forEach((p) => {
      state.selectedPaths.add(p);
      const entry = state.groupIndex.get(p);
      if (entry) state.selectedBytesMap.set(p, entry.file.size);
    });
    state.autoSelectTotalBytes = data.totalBytes || 0;
    loadGroups(true);
    renderSelectionBar();
    showToast((data.paths || []).length + ' selected');
  }

  function computeSelectedBytes() {
    let sum = 0;
    let unknown = false;
    state.selectedPaths.forEach((p) => {
      if (state.selectedBytesMap.has(p)) sum += state.selectedBytesMap.get(p);
      else unknown = true;
    });
    if (unknown && state.autoSelectTotalBytes) return state.autoSelectTotalBytes;
    return sum;
  }

  function renderSelectionBar() {
    const bar = el('selection-bar');
    const actionsEl = el('selection-actions');
    if (!state.hasPermission) {
      bar.classList.add('hidden');
      return;
    }

    if (state.activeTab === 'results' && state.selectedPaths.size > 0) {
      const count = state.selectedPaths.size;
      const bytes = computeSelectedBytes();
      el('selection-count').textContent = count + ' selected';
      el('selection-bytes').textContent = formatBytes(bytes);
      actionsEl.innerHTML = '<button id="btn-move-to-bin" class="btn btn-primary btn-sm" type="button">Move to bin</button>';
      el('btn-move-to-bin').addEventListener('click', confirmMoveToBin);
      bar.classList.remove('hidden');
    } else if (state.activeTab === 'bin' && state.selectedBinIds.size > 0) {
      const count = state.selectedBinIds.size;
      const bytes = state.binItems
        .filter((i) => state.selectedBinIds.has(i.id))
        .reduce((acc, i) => acc + (i.size || 0), 0);
      el('selection-count').textContent = count + ' selected';
      el('selection-bytes').textContent = formatBytes(bytes);
      actionsEl.innerHTML =
        '<button id="btn-bin-restore" class="btn btn-secondary btn-sm" type="button">Restore</button>' +
        '<button id="btn-bin-delete" class="btn btn-danger btn-sm" type="button">Delete</button>';
      el('btn-bin-restore').addEventListener('click', handleRestoreSelected);
      el('btn-bin-delete').addEventListener('click', confirmDeleteForeverSelected);
      bar.classList.remove('hidden');
    } else {
      bar.classList.add('hidden');
    }
  }

  function openConfirm(title, message, okLabel, isDanger, onConfirm) {
    el('confirm-title').textContent = title;
    el('confirm-message').textContent = message;
    const okBtn = el('confirm-ok');
    okBtn.textContent = okLabel;
    okBtn.className = 'btn flex-1 ' + (isDanger ? 'btn-danger' : 'btn-primary');
    state.confirmCallback = onConfirm;
    el('confirm-modal').classList.remove('hidden');
  }

  function closeConfirm() {
    el('confirm-modal').classList.add('hidden');
    state.confirmCallback = null;
  }

  function confirmMoveToBin() {
    const count = state.selectedPaths.size;
    if (count === 0) return;
    const bytes = computeSelectedBytes();
    const fullCount = state.fullGroupDeleteIds.size;
    const fullNote = fullCount > 0
      ? ' ' + fullCount + ' full group' + (fullCount === 1 ? '' : 's') + ' will be removed completely.'
      : '';
    openConfirm(
      'Move ' + count + ' to recycle bin?',
      formatBytes(bytes) + '.' + fullNote,
      'Move to bin',
      fullCount > 0,
      () => {
        if (!bridge()) return;
        const paths = Array.from(state.selectedPaths);
        const fullGroupIds = Array.from(state.fullGroupDeleteIds);
        const rawRes = bridge().moveToRecycleBinWithOptions
          ? bridge().moveToRecycleBinWithOptions(JSON.stringify(paths), JSON.stringify(fullGroupIds))
          : bridge().moveToRecycleBin(JSON.stringify(paths));
        const res = safeParse(rawRes, null);
        state.selectedPaths.clear();
        state.selectedBytesMap.clear();
        state.fullGroupDeleteIds.clear();
        state.autoSelectTotalBytes = 0;

        if (!res) {
          showToast('Operation failed');
          return;
        }
        const failBanner = el('results-failure-banner');
        const notes = [];
        if (res.preservedCopies && res.preservedCopies.length > 0) {
          notes.push('Kept ' + res.preservedCopies.length + ' cop' + (res.preservedCopies.length === 1 ? 'y' : 'ies') + ' for safety.');
        }
        if (res.failures && res.failures.length > 0) {
          notes.push(res.failures.length + ' skipped: ' + res.failures.map((f) => f.path.split('/').pop() + ' (' + f.reason + ')').join('; '));
        }
        if (notes.length > 0) {
          failBanner.textContent = notes.join(' ');
          failBanner.classList.remove('hidden');
        } else {
          failBanner.classList.add('hidden');
        }

        state.binItems = safeParse(bridge().getRecycleBinItems(), { items: [] }).items || [];
        syncFavoritesFromBridge();
        loadGroups(true);
        renderSelectionBar();
        showToast('Moved ' + res.movedCount + ' (' + formatBytes(res.freedBytes) + ')');
      }
    );
  }

  function refreshBin() {
    if (!bridge()) return;
    const data = safeParse(bridge().getRecycleBinItems(), { totalBytes: 0, items: [] });
    state.binItems = data.items || [];
    state.binTotalBytes = data.totalBytes || 0;
    state.selectedBinIds.forEach((id) => {
      if (!state.binItems.some((i) => i.id === id)) state.selectedBinIds.delete(id);
    });

    el('bin-summary-text').textContent = state.binItems.length === 0
      ? 'Empty'
      : state.binItems.length + ' item' + (state.binItems.length === 1 ? '' : 's') + ' · ' + formatBytes(state.binTotalBytes);
    el('btn-empty-bin').classList.toggle('hidden', state.binItems.length === 0);
    el('bin-empty').classList.toggle('hidden', state.binItems.length > 0);

    const warnEl = el('bin-size-warning');
    if (warnEl) {
      const notes = [];
      if (state.binTotalBytes >= 500 * 1024 * 1024 || state.binItems.length >= 100) {
        notes.push('Bin is using ' + formatBytes(state.binTotalBytes) + ' (' + state.binItems.length + ' items). Empty it to reclaim space.');
      }
      if (state.autoExpireBin && state.binItems.length > 0) {
        notes.push('Items older than 30 days are auto-deleted.');
      }
      if (notes.length > 0) {
        warnEl.textContent = notes.join(' ');
        warnEl.classList.remove('hidden');
      } else {
        warnEl.classList.add('hidden');
      }
    }

    const listEl = el('bin-list');
    listEl.classList.toggle('hidden', state.binItems.length === 0);
    listEl.innerHTML = state.binItems.map((item) => {
      const checked = state.selectedBinIds.has(item.id);
      const thumbHtml = (item.category === 'photos' && item.thumbUrl)
        ? '<img data-thumb-src="' + escapeHtml(item.thumbUrl) + '" data-thumb-cat="' + escapeHtml(item.category) + '" alt="" decoding="async" />'
        : categorySvg(item.category);
      const originalDate = item.originalLastModified ? formatDate(item.originalLastModified) : 'Unknown';
      const deletedDate = item.deletedAt ? formatDate(item.deletedAt) : 'Unknown';
      return (
        '<div class="bin-row' + (checked ? ' selected' : '') + '" data-bin-id="' + escapeHtml(item.id) + '">' +
          '<label class="check-hitbox" aria-label="Select ' + escapeHtml(item.fileName) + '">' +
            '<input type="checkbox" ' + (checked ? 'checked' : '') + ' />' +
          '</label>' +
          '<div class="thumb-box thumb-box-bin">' + thumbHtml + '</div>' +
          '<div class="file-info">' +
            '<div class="file-name">' + escapeHtml(item.fileName) + '</div>' +
            '<div class="file-path">' + escapeHtml(item.originalPath) + '</div>' +
            '<div class="file-sub tabular">' + formatBytes(item.size) + '</div>' +
            '<div class="bin-dates">' +
              '<span><strong>Original date:</strong> ' + escapeHtml(originalDate) + '</span>' +
              '<span><strong>Deleted on:</strong> ' + escapeHtml(deletedDate) + '</span>' +
            '</div>' +
          '</div>' +
        '</div>'
      );
    }).join('');

    listEl.querySelectorAll('.bin-row').forEach((row) => {
      const id = row.getAttribute('data-bin-id');
      const img = row.querySelector('img');
      if (img) {
        observeThumb(img);
      }
      const cb = row.querySelector('input[type="checkbox"]');
      const toggle = (val) => {
        if (val) state.selectedBinIds.add(id);
        else state.selectedBinIds.delete(id);
        row.classList.toggle('selected', val);
        cb.checked = val;
        renderSelectionBar();
      };
      cb.addEventListener('change', () => toggle(cb.checked));
      row.querySelector('.file-info').addEventListener('click', () => toggle(!cb.checked));
    });

    renderVisibility();
    renderSelectionBar();
  }

  function handleRestoreSelected() {
    if (!bridge() || state.selectedBinIds.size === 0) return;
    const ids = Array.from(state.selectedBinIds);
    const res = safeParse(bridge().restoreFromBin(JSON.stringify(ids)), null);
    state.selectedBinIds.clear();
    const banner = el('bin-feedback-banner');
    if (res) {
      const notes = [];
      const renamed = (res.restored || []).filter((r) => r.renamedOnConflict);
      if (renamed.length > 0) {
        notes.push('Renamed ' + renamed.length + ' to avoid overwrite.');
      }
      if (res.failures && res.failures.length > 0) {
        notes.push('Failed: ' + res.failures.map((f) => f.path.split('/').pop() + ' (' + f.reason + ')').join('; '));
      }
      if (notes.length > 0) {
        banner.textContent = notes.join(' ');
        banner.classList.toggle('notice-danger', res.failures && res.failures.length > 0);
        banner.classList.remove('hidden');
      } else {
        banner.classList.add('hidden');
      }
      showToast('Restored ' + (res.restored ? res.restored.length : 0));
    }
    refreshBin();
  }

  function confirmDeleteForeverSelected() {
    const count = state.selectedBinIds.size;
    if (count === 0) return;
    openConfirm(
      'Delete ' + count + ' permanently?',
      'This cannot be undone.',
      'Delete',
      true,
      () => {
        if (!bridge()) return;
        const ids = Array.from(state.selectedBinIds);
        const res = safeParse(bridge().deleteForeverFromBin(JSON.stringify(ids)), null);
        state.selectedBinIds.clear();
        const banner = el('bin-feedback-banner');
        if (res && res.failures && res.failures.length > 0) {
          banner.textContent = 'Failed: ' + res.failures.map((f) => f.path.split('/').pop() + ' (' + f.reason + ')').join('; ');
          banner.classList.add('notice-danger');
          banner.classList.remove('hidden');
        } else {
          banner.classList.add('hidden');
        }
        if (res) showToast('Deleted ' + res.deletedCount);
        refreshBin();
      }
    );
  }

  function confirmEmptyBin() {
    if (state.binItems.length === 0) return;
    openConfirm(
      'Empty recycle bin?',
      state.binItems.length + ' items (' + formatBytes(state.binTotalBytes) + ') will be deleted permanently.',
      'Empty bin',
      true,
      () => {
        if (!bridge()) return;
        const res = safeParse(bridge().emptyRecycleBin(), null);
        state.selectedBinIds.clear();
        if (res && res.failures && res.failures.length > 0) {
          const banner = el('bin-feedback-banner');
          banner.textContent = res.failures.map((f) => f.reason).join('; ');
          banner.classList.add('notice-danger');
          banner.classList.remove('hidden');
        } else {
          el('bin-feedback-banner').classList.add('hidden');
        }
        if (res) showToast('Bin emptied');
        refreshBin();
      }
    );
  }

  function renderMediaFallback(body, file, mediaEl) {
    const code = mediaEl && mediaEl.error ? mediaEl.error.code : 0;
    const reason = (code === 3 || code === 4)
      ? 'Format not supported in inline preview'
      : 'Preview unavailable';
    const hasNative = Boolean(bridge() && typeof bridge().playMediaNative === 'function');
    body.className = 'preview-body';
    body.innerHTML =
      '<div class="preview-error-state">' +
        categorySvg(file.category) +
        '<span class="meta-text">' + escapeHtml(reason) + '</span>' +
        '<div class="preview-error-actions">' +
          (hasNative ? '<button type="button" class="btn btn-primary btn-sm" id="btn-play-native">Play in player</button>' : '') +
          '<button type="button" class="btn btn-secondary btn-sm" id="btn-fallback-open">Open with</button>' +
        '</div>' +
      '</div>';
    const nativeBtn = body.querySelector('#btn-play-native');
    if (nativeBtn) {
      nativeBtn.addEventListener('click', () => {
        if (bridge() && bridge().playMediaNative) bridge().playMediaNative(file.path);
      });
    }
    const openBtn = body.querySelector('#btn-fallback-open');
    if (openBtn) {
      openBtn.addEventListener('click', () => {
        if (bridge()) bridge().openFile(file.path, file.mimeType);
      });
    }
  }

  function attachPhotoZoom(container, img) {
    container.classList.add('preview-body--zoom');
    img.classList.add('zoomable-img');
    let scale = 1;
    let tx = 0;
    let ty = 0;
    let lastTapMs = 0;
    let startDist = 0;
    let startScale = 1;
    let panStartX = 0;
    let panStartY = 0;
    let baseTx = 0;
    let baseTy = 0;

    function applyTransform(animate) {
      img.style.transition = animate ? 'transform 0.16s ease' : 'none';
      img.style.transform = 'translate(' + tx + 'px, ' + ty + 'px) scale(' + scale + ')';
    }

    function distance(t1, t2) {
      const dx = t1.clientX - t2.clientX;
      const dy = t1.clientY - t2.clientY;
      return Math.hypot(dx, dy);
    }

    container.addEventListener('dblclick', () => {
      if (scale > 1.05) {
        scale = 1;
        tx = 0;
        ty = 0;
      } else {
        scale = 2.5;
      }
      applyTransform(true);
    });

    container.addEventListener('touchstart', (e) => {
      if (e.touches.length === 2) {
        startDist = distance(e.touches[0], e.touches[1]);
        startScale = scale;
      } else if (e.touches.length === 1) {
        const now = Date.now();
        if (now - lastTapMs < 280) {
          if (scale > 1.05) {
            scale = 1;
            tx = 0;
            ty = 0;
          } else {
            scale = 2.5;
          }
          applyTransform(true);
          lastTapMs = 0;
          return;
        }
        lastTapMs = now;
        panStartX = e.touches[0].clientX;
        panStartY = e.touches[0].clientY;
        baseTx = tx;
        baseTy = ty;
      }
    }, { passive: true });

    container.addEventListener('touchmove', (e) => {
      if (e.touches.length === 2 && startDist > 0) {
        e.preventDefault();
        const nextScale = startScale * (distance(e.touches[0], e.touches[1]) / startDist);
        scale = Math.min(4, Math.max(1, nextScale));
        if (scale <= 1.02) {
          tx = 0;
          ty = 0;
        }
        applyTransform(false);
      } else if (e.touches.length === 1 && scale > 1.05) {
        e.preventDefault();
        const maxPan = (scale - 1) * 140;
        tx = Math.min(maxPan, Math.max(-maxPan, baseTx + (e.touches[0].clientX - panStartX)));
        ty = Math.min(maxPan, Math.max(-maxPan, baseTy + (e.touches[0].clientY - panStartY)));
        applyTransform(false);
      }
    }, { passive: false });

    container.addEventListener('touchend', () => {
      if (scale <= 1.05) {
        scale = 1;
        tx = 0;
        ty = 0;
        applyTransform(true);
      }
    }, { passive: true });
  }

  function stepPreviewCopy(delta) {
    if (!state.previewTarget || !state.previewTarget.group || !state.previewTarget.group.files) return;
    const files = state.previewTarget.group.files;
    if (files.length < 2) return;
    const curIdx = files.findIndex((f) => f.path === state.previewTarget.file.path);
    const nextIdx = (curIdx + delta + files.length) % files.length;
    openPreview(state.previewTarget.group, files[nextIdx]);
  }

  function openPreview(group, file) {
    releasePreviewMedia();
    thumbPaused = true;
    state.previewTarget = { group, file };
    el('preview-title').textContent = file.name;
    updatePreviewStar(state.favoriteFileSet.has(file.path));

    const copyNav = el('preview-copy-nav');
    if (copyNav) {
      if (group && group.files && group.files.length >= 2) {
        const idx = group.files.findIndex((f) => f.path === file.path);
        el('preview-copy-label').textContent = 'Copy ' + (idx + 1) + ' of ' + group.files.length;
        copyNav.classList.remove('hidden');
      } else {
        copyNav.classList.add('hidden');
      }
    }

    const body = el('preview-body');
    body.className = 'preview-body';
    body.innerHTML = '';

    if (file.category === 'photos' && file.previewUrl) {
      body.classList.add('preview-body--media');
      const img = document.createElement('img');
      img.decoding = 'async';
      img.src = file.previewUrl;
      img.alt = file.name;
      img.addEventListener('error', () => {
        body.className = 'preview-body';
        body.innerHTML = '<div class="meta-text">Preview unavailable</div>';
      });
      body.appendChild(img);
      attachPhotoZoom(body, img);
    } else if (file.category === 'videos' && file.previewUrl) {
      body.classList.add('preview-body--media');
      const video = document.createElement('video');
      video.controls = true;
      video.playsInline = true;
      video.preload = 'metadata';
      video.setAttribute('controlsList', 'nodownload');
      video.src = file.previewUrl;
      video.addEventListener('error', () => renderMediaFallback(body, file, video));
      body.appendChild(video);
    } else if (file.category === 'audio' && file.previewUrl) {
      body.classList.add('preview-body--audio');
      const iconWrap = document.createElement('div');
      iconWrap.className = 'audio-stage-icon';
      iconWrap.innerHTML = categorySvg('audio');
      const audio = document.createElement('audio');
      audio.controls = true;
      audio.preload = 'auto';
      audio.setAttribute('controlsList', 'nodownload');
      audio.src = file.previewUrl;
      audio.addEventListener('error', () => renderMediaFallback(body, file, audio));
      body.appendChild(iconWrap);
      body.appendChild(audio);
    } else if (file.category === 'documents' && bridge() && /\.(txt|md|csv|json|xml|log)$/i.test(file.name)) {
      body.classList.add('preview-body--text');
      const pre = document.createElement('pre');
      pre.className = 'preview-text';
      pre.textContent = bridge().getTextPreview(file.path) || 'No preview';
      body.appendChild(pre);
    } else {
      body.innerHTML = '<div class="preview-error-state">' +
        categorySvg(file.category) +
        '<span class="meta-text">Use "Open with" to view</span>' +
        '</div>';
    }

    el('preview-meta').innerHTML =
      '<div>' + escapeHtml(file.path) + '</div>' +
      '<div class="tabular">' + formatBytes(file.size) + ' · ' + escapeHtml(formatDate(file.lastModified)) + '</div>';

    el('preview-toggle-select').textContent = state.selectedPaths.has(file.path) ? 'Keep' : 'Select';
    el('preview-modal').classList.remove('hidden');
  }

  function releasePreviewMedia() {
    const body = el('preview-body');
    if (!body) return;
    body.querySelectorAll('video, audio').forEach((media) => {
      try {
        media.pause();
        media.removeAttribute('src');
        media.load();
      } catch (_) {
        // ignore cleanup errors
      }
    });
    body.innerHTML = '';
  }

  function closePreview() {
    releasePreviewMedia();
    el('preview-modal').classList.add('hidden');
    state.previewTarget = null;
    thumbPaused = false;
    pumpThumbQueue();
  }

  function renderSettingsView() {
    applyTheme(state.themeMode);
    el('settings-cache-count').textContent = state.cacheCount + ' entr' + (state.cacheCount === 1 ? 'y' : 'ies');

    const empty = el('excluded-empty');
    const list = el('excluded-list');
    if (state.excludedFolders.length === 0) {
      empty.classList.remove('hidden');
      list.classList.add('hidden');
    } else {
      empty.classList.add('hidden');
      list.classList.remove('hidden');
      list.innerHTML = state.excludedFolders.map((folder) => (
        '<div class="folder-item">' +
          '<span class="folder-path">' + escapeHtml(folder) + '</span>' +
          '<button class="icon-btn icon-btn-sm" type="button" data-remove-excluded="' + escapeHtml(folder) + '" aria-label="Remove excluded folder">' +
            '<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M18 6 6 18M6 6l12 12"/></svg>' +
          '</button>' +
        '</div>'
      )).join('');
      list.querySelectorAll('[data-remove-excluded]').forEach((btn) => {
        btn.addEventListener('click', () => {
          const path = btn.getAttribute('data-remove-excluded');
          if (bridge()) state.excludedFolders = safeParse(bridge().removeExcludedFolder(path), []);
          renderSettingsView();
        });
      });
    }

    const keepOnCb = el('toggle-keep-screen-on');
    if (keepOnCb) keepOnCb.checked = Boolean(state.keepScreenOn);
    const expireCb = el('toggle-auto-expire-bin');
    if (expireCb) expireCb.checked = Boolean(state.autoExpireBin);
    const settingsHiddenCb = el('toggle-settings-hidden');
    if (settingsHiddenCb) settingsHiddenCb.checked = Boolean(state.includeHiddenFolders);
  }

  function bindEvents() {
    el('btn-grant-permission').addEventListener('click', () => {
      state.permissionAttempted = true;
      if (bridge()) bridge().requestAllFilesPermission();
    });

    el('btn-recheck-permission').addEventListener('click', () => {
      state.permissionAttempted = true;
      if (bridge()) {
        state.hasPermission = Boolean(bridge().hasAllFilesPermission());
        if (state.hasPermission) state.volumes = safeParse(bridge().getVolumes(), []);
      }
      renderVisibility();
      renderScanView();
    });

    document.querySelectorAll('.nav-btn').forEach((btn) => {
      btn.addEventListener('click', () => setTab(btn.getAttribute('data-tab')));
    });

    el('btn-add-scan-folder').addEventListener('click', () => {
      if (bridge()) bridge().pickFolder('scan');
    });

    document.querySelectorAll('[data-scan-mode]').forEach((btn) => {
      btn.addEventListener('click', () => {
        startScanWithMode(btn.getAttribute('data-scan-mode'));
      });
    });

    el('btn-pause-resume').addEventListener('click', () => {
      if (!bridge()) return;
      if (state.progress.state === 'paused') bridge().resumeScan();
      else bridge().pauseScan();
    });

    el('btn-cancel-scan').addEventListener('click', () => {
      if (bridge()) bridge().cancelScan();
    });

    el('btn-view-results').addEventListener('click', () => setTab('results'));
    el('btn-scan-another').addEventListener('click', handleScanAnother);
    el('btn-results-scan-another').addEventListener('click', handleScanAnother);
    el('btn-empty-go-scan').addEventListener('click', () => setTab('scan'));

    el('sort-select').addEventListener('change', (e) => {
      state.sortBy = e.target.value;
      loadGroups(true);
    });

    const minSizeSel = el('scan-min-size');
    if (minSizeSel) {
      minSizeSel.addEventListener('change', (e) => {
        const val = Number(e.target.value) || 0;
        state.minFileSizeBytes = val;
        if (bridge() && bridge().setMinFileSizeBytes) bridge().setMinFileSizeBytes(val);
      });
    }

    document.querySelectorAll('[data-scan-cat]').forEach((btn) => {
      btn.addEventListener('click', () => {
        const cat = btn.getAttribute('data-scan-cat');
        if (state.scanCategories.includes(cat)) {
          state.scanCategories = state.scanCategories.filter((c) => c !== cat);
        } else {
          state.scanCategories = state.scanCategories.concat([cat]);
        }
        if (bridge() && bridge().setScanCategories) {
          bridge().setScanCategories(JSON.stringify(state.scanCategories));
        }
        renderScanView();
      });
    });

    const setHiddenPref = (val) => {
      state.includeHiddenFolders = Boolean(val);
      if (bridge() && bridge().setIncludeHiddenFolders) {
        bridge().setIncludeHiddenFolders(state.includeHiddenFolders);
      }
      const a = el('toggle-scan-hidden');
      const b = el('toggle-settings-hidden');
      if (a) a.checked = state.includeHiddenFolders;
      if (b) b.checked = state.includeHiddenFolders;
    };
    const scanHiddenCb = el('toggle-scan-hidden');
    if (scanHiddenCb) scanHiddenCb.addEventListener('change', () => setHiddenPref(scanHiddenCb.checked));
    const settingsHiddenCb = el('toggle-settings-hidden');
    if (settingsHiddenCb) settingsHiddenCb.addEventListener('change', () => setHiddenPref(settingsHiddenCb.checked));

    const keepOnCb = el('toggle-keep-screen-on');
    if (keepOnCb) {
      keepOnCb.addEventListener('change', () => {
        state.keepScreenOn = keepOnCb.checked;
        if (bridge() && bridge().setKeepScreenOn) bridge().setKeepScreenOn(state.keepScreenOn);
      });
    }

    const expireCb = el('toggle-auto-expire-bin');
    if (expireCb) {
      expireCb.addEventListener('change', () => {
        state.autoExpireBin = expireCb.checked;
        if (bridge() && bridge().setAutoExpireBin) bridge().setAutoExpireBin(state.autoExpireBin);
      });
    }

    const searchInput = el('results-search-input');
    const searchClear = el('results-search-clear');
    if (searchInput) {
      searchInput.addEventListener('input', () => {
        state.searchQuery = searchInput.value;
        if (searchClear) searchClear.classList.toggle('hidden', !state.searchQuery);
        clearTimeout(searchDebounceTimer);
        searchDebounceTimer = setTimeout(() => loadGroups(true), 160);
      });
    }
    if (searchClear && searchInput) {
      searchClear.addEventListener('click', () => {
        searchInput.value = '';
        state.searchQuery = '';
        searchClear.classList.add('hidden');
        loadGroups(true);
      });
    }

    const folderFilterSel = el('results-folder-filter');
    if (folderFilterSel) {
      folderFilterSel.addEventListener('change', (e) => {
        state.folderFilter = e.target.value;
        loadGroups(true);
      });
    }

    const prevCopyBtn = el('preview-prev-copy');
    const nextCopyBtn = el('preview-next-copy');
    if (prevCopyBtn) prevCopyBtn.addEventListener('click', () => stepPreviewCopy(-1));
    if (nextCopyBtn) nextCopyBtn.addEventListener('click', () => stepPreviewCopy(1));

    document.querySelectorAll('[data-auto]').forEach((btn) => {
      btn.addEventListener('click', () => {
        const mode = btn.getAttribute('data-auto');
        if (mode === 'keep_folder') {
          if (bridge()) bridge().pickFolder('keep_folder');
        } else {
          applyAutoSelect(mode, '');
        }
      });
    });

    el('btn-load-more').addEventListener('click', () => loadGroups(false));
    el('btn-empty-bin').addEventListener('click', confirmEmptyBin);

    document.querySelectorAll('[data-theme-choice]').forEach((btn) => {
      btn.addEventListener('click', () => {
        const mode = btn.getAttribute('data-theme-choice');
        applyTheme(mode);
        if (bridge()) bridge().setThemeMode(mode);
      });
    });

    el('btn-add-excluded').addEventListener('click', () => {
      if (bridge()) bridge().pickFolder('exclude');
    });

    el('btn-clear-cache').addEventListener('click', () => {
      if (!bridge()) return;
      const cleared = bridge().clearHashCache();
      state.cacheCount = 0;
      renderSettingsView();
      showToast('Cleared ' + cleared);
    });

    el('confirm-cancel').addEventListener('click', closeConfirm);
    el('confirm-ok').addEventListener('click', () => {
      const cb = state.confirmCallback;
      closeConfirm();
      if (cb) cb();
    });
    el('confirm-modal').addEventListener('click', (e) => {
      if (e.target === el('confirm-modal')) closeConfirm();
    });

    el('preview-close').addEventListener('click', closePreview);
    el('preview-modal').addEventListener('click', (e) => {
      if (e.target === el('preview-modal')) closePreview();
    });
    el('preview-favorite-btn').addEventListener('click', () => {
      if (state.previewTarget) toggleFavoriteForFile(state.previewTarget.file);
    });
    el('preview-open-external').addEventListener('click', () => {
      if (state.previewTarget && bridge()) {
        bridge().openFile(state.previewTarget.file.path, state.previewTarget.file.mimeType);
      }
    });
    el('preview-toggle-select').addEventListener('click', () => {
      if (!state.previewTarget) return;
      const { group, file } = state.previewTarget;
      const next = !state.selectedPaths.has(file.path);
      toggleFileSelection(group, file, next, null);
      el('preview-toggle-select').textContent = state.selectedPaths.has(file.path) ? 'Keep' : 'Select';
    });

    if ('IntersectionObserver' in window) {
      const observer = new IntersectionObserver((entries) => {
        if (entries.some((e) => e.isIntersecting) && state.activeTab === 'results' && state.hasMoreGroups) {
          loadGroups(false);
        }
      }, { root: el('main-content'), rootMargin: '160px' });
      observer.observe(el('load-more-sentinel'));
    }
  }

  window.DuplicateFinderApp = {
    onNativeEvent: function (eventName, payload) {
      if (eventName === 'permissionChanged') {
        const granted = Boolean(payload && payload.hasPermission);
        state.hasPermission = granted;
        if (granted && bridge()) state.volumes = safeParse(bridge().getVolumes(), []);
        renderVisibility();
        renderScanView();
      } else if (eventName === 'scanProgress') {
        const prevState = state.progress.state;
        state.progress = payload || state.progress;
        if (state.progress.state === 'completed' && (state.progress.groupCount || 0) > 0) {
          state.hasResults = true;
        }
        renderScanView();
        if (prevState !== 'completed' && state.progress.state === 'completed') {
          if (bridge()) {
            const init = safeParse(bridge().getInitialState(), null);
            if (init) state.cacheCount = init.cacheCount || 0;
          }
          if (state.activeTab === 'results') loadGroups(true);
        }
      } else if (eventName === 'folderPicked') {
        if (!payload || payload.error || !payload.path) {
          showToast((payload && payload.error) || 'Folder unavailable');
          return;
        }
        if (payload.purpose === 'scan') {
          if (!state.selectedFolders.includes(payload.path)) {
            state.selectedFolders.push(payload.path);
            if (bridge()) bridge().setSelectedFolders(JSON.stringify(state.selectedFolders));
          }
          renderScanView();
        } else if (payload.purpose === 'exclude') {
          if (bridge()) state.excludedFolders = safeParse(bridge().addExcludedFolder(payload.path), []);
          renderSettingsView();
          showToast('Excluded');
        } else if (payload.purpose === 'keep_folder') {
          applyAutoSelect('keep_folder', payload.path);
        }
      }
    },
    handleBack: function () {
      if (!el('preview-modal').classList.contains('hidden')) {
        closePreview();
        return true;
      }
      if (!el('confirm-modal').classList.contains('hidden')) {
        closeConfirm();
        return true;
      }
      if (state.activeTab !== 'scan') {
        setTab('scan');
        return true;
      }
      return false;
    },
    reloadFromBridge: function () {
      hydrateFromBridge();
    }
  };

  function hydrateFromBridge() {
    if (bridge()) {
      const init = safeParse(bridge().getInitialState(), {});
      state.hasPermission = Boolean(init.hasPermission);
      state.themeMode = init.themeMode || 'system';
      state.volumes = init.volumes || [];
      state.excludedFolders = init.excludedFolders || [];
      state.selectedFolders = init.selectedFolders || [];
      state.favoriteFolders = init.favoriteFolders || [];
      state.quickFolders = init.quickFolders || [];
      state.minFileSizeBytes = Number(init.minFileSizeBytes) || 0;
      state.scanCategories = Array.isArray(init.scanCategories) ? init.scanCategories : [];
      state.includeHiddenFolders = init.includeHiddenFolders !== undefined ? Boolean(init.includeHiddenFolders) : true;
      state.autoExpireBin = Boolean(init.autoExpireBin);
      state.keepScreenOn = Boolean(init.keepScreenOn);
      state.hasResults = Boolean(init.hasResults);
      state.progress = init.progress || state.progress;
      state.cacheCount = init.cacheCount || 0;
      syncFavoritesFromBridge();
      const binData = safeParse(bridge().getRecycleBinItems(), { totalBytes: 0, items: [] });
      state.binItems = binData.items || [];
      state.binTotalBytes = binData.totalBytes || 0;
    }

    applyTheme(state.themeMode);
    renderVisibility();
    renderScanView();
    renderSettingsView();
    renderSelectionBar();
  }

  function boot() {
    bindEvents();
    renderFilterTabs();
    hydrateFromBridge();
  }

  document.addEventListener('DOMContentLoaded', boot);
})();
