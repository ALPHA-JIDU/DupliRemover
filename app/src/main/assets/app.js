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
      filesScanned: 0,
      candidatesFound: 0,
      hashedCount: 0,
      hashTotal: 0,
      percent: 0,
      groupCount: 0,
      totalWastedBytes: 0,
      cacheHits: 0,
      skippedCount: 0,
      errorMessage: null
    },
    filter: 'all',
    sortBy: 'wasted',
    loadedGroups: [],
    groupIndex: new Map(),
    categoryCounts: {},
    totalGroups: 0,
    totalWastedBytes: 0,
    hasMoreGroups: false,
    selectedPaths: new Set(),
    selectedBytesMap: new Map(),
    autoSelectTotalBytes: 0,
    binItems: [],
    binTotalBytes: 0,
    selectedBinIds: new Set(),
    cacheCount: 0,
    confirmCallback: null,
    previewTarget: null,
    toastTimer: null
  };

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
    }, 3200);
  }

  function starSvg(filled) {
    return '<svg width="20" height="20" viewBox="0 0 24 24" fill="' + (filled ? 'currentColor' : 'none') + '" stroke="currentColor" stroke-width="1.9" stroke-linejoin="round"><polygon points="12 2 15.09 8.26 22 9.27 17 14.14 18.18 21.02 12 17.77 5.82 21.02 7 14.14 2 9.27 8.91 8.26 12 2"/></svg>';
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
      el('topbar-meta').textContent = 'Permission needed';
    } else {
      permView.classList.add('hidden');
      Object.entries(views).forEach(([key, node]) => {
        node.classList.toggle('hidden', key !== state.activeTab);
      });
      el('topbar-title').textContent = titles[state.activeTab] || 'Duplicate Finder';
      if (state.activeTab === 'results' && state.totalGroups > 0) {
        el('topbar-meta').textContent = formatBytes(state.totalWastedBytes) + ' wasted';
      } else if (state.activeTab === 'saved') {
        const total = state.favoriteFiles.length + state.favoriteFolders.length;
        el('topbar-meta').textContent = total + ' saved';
      } else if (state.activeTab === 'bin') {
        el('topbar-meta').textContent = formatBytes(state.binTotalBytes);
      } else {
        el('topbar-meta').textContent = '';
      }
    }

    document.querySelectorAll('.nav-btn').forEach((btn) => {
      btn.classList.toggle('active', btn.getAttribute('data-tab') === state.activeTab);
    });
    const binCountEl = el('nav-bin-count');
    binCountEl.textContent = state.binItems.length > 0 ? '(' + state.binItems.length + ')' : '';
    const savedTotal = state.favoriteFiles.length + state.favoriteFolders.length;
    el('nav-saved-count').textContent = savedTotal > 0 ? '(' + savedTotal + ')' : '';
  }

  function startScanWithMode(scanMode) {
    if (!bridge()) return;
    state.selectedPaths.clear();
    state.selectedBytesMap.clear();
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
    state.autoSelectTotalBytes = 0;
    state.loadedGroups = [];
    state.groupIndex.clear();
    state.totalGroups = 0;
    state.hasResults = false;
    state.progress = Object.assign({}, state.progress, { state: 'idle', percent: 0, errorMessage: null });
    if (bridge() && bridge().clearScanResults) {
      bridge().clearScanResults();
    }
    setTab('scan');
    el('main-content').scrollTop = 0;
    showToast('Ready for a new scan. Choose any scan mode below.');
  }

  function renderScanView() {
    const volContainer = el('volumes-list');
    if (!state.volumes.length) {
      volContainer.innerHTML = '<div class="list-row"><span class="body-text-sm">No storage volumes detected.</span></div>';
    } else {
      volContainer.innerHTML = state.volumes.map((v) => {
        const used = Math.max(0, (v.totalBytes || 0) - (v.freeBytes || 0));
        const pct = v.totalBytes > 0 ? Math.min(100, Math.round((used / v.totalBytes) * 100)) : 0;
        const kind = v.isRemovable ? 'Removable SD card' : 'Internal storage';
        return (
          '<div class="list-row">' +
            '<div class="row-between">' +
              '<div>' +
                '<div class="body-strong">' + escapeHtml(v.label) + '</div>' +
                '<div class="meta-text">' + escapeHtml(kind) + ' · ' + escapeHtml(v.path) + '</div>' +
              '</div>' +
              '<div class="meta-strong tabular">' + formatBytes(v.freeBytes) + ' free</div>' +
            '</div>' +
            '<div class="volume-bar"><div class="volume-bar-fill" style="width:' + pct + '%"></div></div>' +
          '</div>'
        );
      }).join('');
    }

    el('scan-cache-meta').textContent = state.cacheCount > 0 ? state.cacheCount + ' cached hashes' : '';

    // Custom scan folders with favorite star toggle
    const listEl = el('selected-folders-list');
    const descEl = el('scan-scope-desc');
    if (state.selectedFolders.length === 0) {
      listEl.classList.add('hidden');
      descEl.textContent = 'All detected storage volumes will be scanned. Pick specific folders to narrow the scan.';
    } else {
      descEl.textContent = 'Scanning only the folders below:';
      listEl.classList.remove('hidden');
      listEl.innerHTML = state.selectedFolders.map((folder) => {
        const isFav = state.favoriteFolders.includes(folder);
        return (
          '<div class="folder-item">' +
            '<span class="folder-path">' + escapeHtml(folder) + '</span>' +
            '<div class="folder-actions">' +
              '<button class="icon-btn star-btn' + (isFav ? ' starred' : '') + '" type="button" data-fav-folder="' + escapeHtml(folder) + '" aria-label="' + (isFav ? 'Remove folder bookmark' : 'Bookmark folder') + '">' +
                starSvg(isFav) +
              '</button>' +
              '<button class="icon-btn" type="button" data-remove-scan-folder="' + escapeHtml(folder) + '" aria-label="Remove folder">' +
                '<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M18 6 6 18M6 6l12 12"/></svg>' +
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
            const nowFav = state.favoriteFolders.includes(path);
            showToast(nowFav ? 'Folder bookmarked to Saved.' : 'Folder bookmark removed.');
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

    const p = state.progress;
    const isRunning = p.state === 'scanning' || p.state === 'paused';
    const hasCompletedOrExisting = p.state === 'completed' || p.state === 'cancelled' || state.hasResults || state.totalGroups > 0;
    const progressCard = el('scan-progress-card');
    const summaryCard = el('scan-summary-card');
    const ctaWrap = el('scan-cta-wrap');

    progressCard.classList.toggle('hidden', !isRunning && p.state !== 'error');
    summaryCard.classList.toggle('hidden', !hasCompletedOrExisting || isRunning);
    // Unlock all 4 scan mode buttons whenever a scan is not actively running.
    ctaWrap.classList.toggle('hidden', isRunning);

    if (isRunning || p.state === 'error') {
      el('progress-stage-label').textContent = p.state === 'paused' ? 'Paused' : (p.stageLabel || 'Scanning');
      el('progress-mode-label').textContent = 'Mode: ' + (p.scanModeLabel || MODE_LABELS[p.scanMode] || 'All 3 stages');
      el('progress-percent').textContent = (p.percent || 0) + '%';
      el('progress-fill').style.width = Math.min(100, Math.max(0, p.percent || 0)) + '%';
      el('progress-track').setAttribute('aria-valuenow', String(p.percent || 0));
      el('progress-folder').textContent = p.currentFolder || '';
      el('progress-files').textContent = String(p.filesScanned || 0);
      el('progress-cache').textContent = String(p.cacheHits || 0);
      el('progress-skipped').textContent = String(p.skippedCount || 0);
      el('btn-pause-resume').textContent = p.state === 'paused' ? 'Resume' : 'Pause';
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
      el('summary-heading').textContent = p.state === 'cancelled' ? 'Scan stopped' : 'Scan complete';
      el('summary-mode-label').textContent = p.scanModeLabel || MODE_LABELS[p.scanMode] || '';
      el('summary-groups').textContent = String(p.groupCount || state.totalGroups || 0);
      el('summary-wasted').textContent = formatBytes(p.totalWastedBytes || state.totalWastedBytes || 0);
      el('summary-detail').textContent =
        'Scanned ' + (p.filesScanned || 0) + ' files · ' +
        (p.cacheHits || 0) + ' cache hits · ' +
        (p.skippedCount || 0) + ' skipped.';
    }
  }

  function renderFilterTabs() {
    const strip = el('filter-strip');
    strip.innerHTML = CATEGORIES.map((cat) => {
      const count = state.categoryCounts[cat.id];
      const suffix = typeof count === 'number' ? ' (' + count + ')' : '';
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

  function loadGroups(reset) {
    if (!bridge()) return;
    syncFavoritesFromBridge();
    const offset = reset ? 0 : state.loadedGroups.length;
    const raw = bridge().getGroupsPage(state.filter, state.sortBy, offset, BATCH_SIZE);
    const data = safeParse(raw, { totalGroups: 0, totalWastedBytes: 0, categoryCounts: {}, groups: [], hasMore: false });

    state.totalGroups = data.totalGroups || 0;
    state.totalWastedBytes = data.totalWastedBytes || 0;
    state.categoryCounts = data.categoryCounts || {};
    state.hasMoreGroups = Boolean(data.hasMore);
    state.hasResults = ((data.categoryCounts && data.categoryCounts.all) || 0) > 0;

    if (reset) {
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
    appendGroupCards(data.groups || []);
    el('results-empty').classList.toggle('hidden', state.totalGroups > 0);
    el('load-more-sentinel').classList.toggle('hidden', !state.hasMoreGroups);

    const canScanAnother = state.progress.state === 'completed' || state.progress.state === 'cancelled' || state.hasResults;
    el('btn-results-scan-another').classList.toggle('hidden', !canScanAnother);

    renderVisibility();
  }

  function renderResultsMeta() {
    if (state.totalGroups === 0) {
      el('results-summary-text').textContent = '0 duplicate groups';
    } else {
      el('results-summary-text').textContent =
        state.totalGroups + ' group' + (state.totalGroups === 1 ? '' : 's') +
        ' · ' + formatBytes(state.totalWastedBytes) + ' wasted';
    }
  }

  function fileStatusHtml(file, isSelected) {
    const fav = state.favoriteFileSet.has(file.path);
    const favTag = fav ? ' · <span class="file-state-fav">Bookmarked</span>' : '';
    const stateTag = isSelected
      ? ' · <span class="file-state-remove">To recycle bin</span>'
      : ' · <span class="file-state-kept">Keep</span>';
    return formatBytes(file.size) + ' · ' + escapeHtml(formatDate(file.lastModified)) + favTag + stateTag;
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
    showToast(res.isFavorite ? 'Bookmarked to Saved.' : 'Bookmark removed.');
    renderVisibility();
    if (state.activeTab === 'saved') refreshSavedView();
  }

  function updateRowFavoriteVisual(path, isFav) {
    el('groups-container').querySelectorAll('.file-row').forEach((row) => {
      if (row.dataset.path === path) {
        const star = row.querySelector('.star-btn');
        if (star) {
          star.classList.toggle('starred', isFav);
          star.innerHTML = starSvg(isFav);
          star.setAttribute('aria-label', isFav ? 'Remove bookmark' : 'Bookmark file');
        }
        const sub = row.querySelector('.file-sub');
        const info = state.groupIndex.get(path);
        if (sub && info) {
          sub.innerHTML = fileStatusHtml(info.file, state.selectedPaths.has(path));
        }
      }
    });
  }

  function updatePreviewStar(isFav) {
    const btn = el('preview-favorite-btn');
    btn.classList.toggle('starred', isFav);
    btn.innerHTML = starSvg(isFav);
    btn.setAttribute('aria-label', isFav ? 'Remove bookmark' : 'Bookmark file');
  }

  function appendGroupCards(groups) {
    const container = el('groups-container');
    const frag = document.createDocumentFragment();

    groups.forEach((group) => {
      const card = document.createElement('article');
      card.className = 'group-card';
      card.dataset.groupId = group.id;

      const leadName = (group.files && group.files[0]) ? group.files[0].name : 'Duplicate group';
      const modeText = group.matchModeLabel ? ' · ' + escapeHtml(group.matchModeLabel) : '';
      const header = document.createElement('div');
      header.className = 'group-header';
      header.innerHTML =
        '<div class="group-title">' + escapeHtml(leadName) + '</div>' +
        '<div class="group-meta tabular">' + group.files.length + ' copies · ' + formatBytes(group.size) + modeText + '</div>';
      card.appendChild(header);

      group.files.forEach((file) => {
        const isSelected = state.selectedPaths.has(file.path);
        const isFav = Boolean(file.isFavorite || state.favoriteFileSet.has(file.path));
        const row = document.createElement('div');
        row.className = 'file-row' + (isSelected ? ' selected' : '');
        row.dataset.path = file.path;

        const thumbHtml = (file.category === 'photos' || file.category === 'videos') && file.thumbUrl
          ? '<img src="' + escapeHtml(file.thumbUrl) + '" alt="" loading="lazy" />'
          : categorySvg(file.category);

        row.innerHTML =
          '<label class="check-hitbox" aria-label="Select ' + escapeHtml(file.name) + '">' +
            '<input type="checkbox" ' + (isSelected ? 'checked' : '') + ' />' +
          '</label>' +
          '<div class="thumb-box">' + thumbHtml + '</div>' +
          '<div class="file-info">' +
            '<div class="file-name">' + escapeHtml(file.name) + '</div>' +
            '<div class="file-path">' + escapeHtml(file.parentPath) + '</div>' +
            '<div class="file-sub tabular">' + fileStatusHtml(file, isSelected) + '</div>' +
          '</div>' +
          '<div class="row-actions">' +
            '<button class="icon-btn star-btn' + (isFav ? ' starred' : '') + '" type="button" data-fav-path="' + escapeHtml(file.path) + '" aria-label="' + (isFav ? 'Remove bookmark' : 'Bookmark file') + '">' +
              starSvg(isFav) +
            '</button>' +
            '<button class="icon-btn" type="button" data-preview-path="' + escapeHtml(file.path) + '" aria-label="Preview file">' +
              '<svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8"><path d="M2 12s3-7 10-7 10 7 10 7-3 7-10 7-10-7-10-7Z"/><circle cx="12" cy="12" r="3"/></svg>' +
            '</button>' +
          '</div>';

        const img = row.querySelector('img');
        if (img) {
          img.addEventListener('error', () => {
            const box = row.querySelector('.thumb-box');
            if (box) box.innerHTML = categorySvg(file.category);
          });
        }

        const checkbox = row.querySelector('input[type="checkbox"]');
        checkbox.addEventListener('change', () => {
          toggleFileSelection(group, file, checkbox.checked, checkbox);
        });

        row.querySelector('.file-info').addEventListener('click', () => openPreview(group, file));
        row.querySelector('[data-preview-path]').addEventListener('click', () => openPreview(group, file));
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

  function refreshSavedView() {
    syncFavoritesFromBridge();

    // Favorite folders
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
          '<div class="folder-path" style="flex:1;min-width:0">' + escapeHtml(folder) + '</div>' +
          '<div class="folder-actions">' +
            '<button class="text-btn" type="button" data-quick-scan="' + escapeHtml(folder) + '">Scan</button>' +
            '<button class="icon-btn star-btn starred" type="button" data-unfav-folder="' + escapeHtml(folder) + '" aria-label="Remove favorite folder">' +
              starSvg(true) +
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
          showToast('Folder selected. Choose a scan mode to start.');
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

    // Bookmarked files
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
          ? '<img src="' + escapeHtml(file.thumbUrl) + '" alt="" loading="lazy" />'
          : categorySvg(file.category);
        return (
          '<div class="list-row" style="display:flex;align-items:center;gap:10px" data-saved-path="' + escapeHtml(file.path) + '">' +
            '<div class="thumb-box">' + thumbHtml + '</div>' +
            '<div class="file-info">' +
              '<div class="file-name">' + escapeHtml(file.name) + '</div>' +
              '<div class="file-path">' + escapeHtml(file.parentPath) + '</div>' +
              '<div class="file-sub tabular">' + formatBytes(file.size) + ' · ' + escapeHtml(formatDate(file.lastModified)) + '</div>' +
            '</div>' +
            '<div class="row-actions">' +
              '<button class="icon-btn" type="button" data-open-saved="' + escapeHtml(file.path) + '" aria-label="Open file">' +
                '<svg width="19" height="19" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8"><path d="M18 13v6a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2h6"/><polyline points="15 3 21 3 21 9"/><line x1="10" y1="14" x2="21" y2="3"/></svg>' +
              '</button>' +
              '<button class="icon-btn star-btn starred" type="button" data-unfav-file="' + escapeHtml(file.path) + '" aria-label="Remove bookmark">' +
                starSvg(true) +
              '</button>' +
            '</div>' +
          '</div>'
        );
      }).join('');

      fileList.querySelectorAll('img').forEach((img) => {
        img.addEventListener('error', () => {
          const box = img.parentElement;
          if (box) box.innerHTML = categorySvg('others');
        });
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
            showToast('Bookmark removed.');
            refreshSavedView();
          }
        });
      });
    }

    renderVisibility();
  }

  function toggleFileSelection(group, file, shouldSelect, checkboxEl) {
    if (shouldSelect) {
      const selectedCountInGroup = group.files.filter((f) => state.selectedPaths.has(f.path)).length;
      if (selectedCountInGroup >= group.files.length - 1) {
        if (checkboxEl) checkboxEl.checked = false;
        showToast('At least one copy in every group must stay.');
        return;
      }
      state.selectedPaths.add(file.path);
      state.selectedBytesMap.set(file.path, file.size);
    } else {
      state.selectedPaths.delete(file.path);
      state.selectedBytesMap.delete(file.path);
    }
    updateRowSelectionVisual(file.path, shouldSelect);
    renderSelectionBar();
  }

  function updateRowSelectionVisual(path, isSelected) {
    const rows = el('groups-container').querySelectorAll('.file-row');
    rows.forEach((row) => {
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
    showToast((data.paths || []).length + ' file' + ((data.paths || []).length === 1 ? '' : 's') + ' selected (bookmarks kept safe).');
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
      el('selection-bytes').textContent = formatBytes(bytes) + ' to be freed';
      actionsEl.innerHTML = '<button id="btn-move-to-bin" class="btn btn-primary" type="button">Move to bin</button>';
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
        '<button id="btn-bin-restore" class="btn btn-secondary" type="button">Restore</button>' +
        '<button id="btn-bin-delete" class="btn btn-danger" type="button">Delete</button>';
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
    openConfirm(
      'Move ' + count + ' file' + (count === 1 ? '' : 's') + ' to recycle bin?',
      'This will free ' + formatBytes(bytes) + ' once emptied. Kotlin re-verifies full SHA-256 against the kept copy before moving each file.',
      'Move to bin',
      false,
      () => {
        if (!bridge()) return;
        const paths = Array.from(state.selectedPaths);
        const res = safeParse(bridge().moveToRecycleBin(JSON.stringify(paths)), null);
        state.selectedPaths.clear();
        state.selectedBytesMap.clear();
        state.autoSelectTotalBytes = 0;

        if (!res) {
          showToast('Could not complete the operation.');
          return;
        }
        const failBanner = el('results-failure-banner');
        const notes = [];
        if (res.preservedCopies && res.preservedCopies.length > 0) {
          notes.push('Kept ' + res.preservedCopies.length + ' extra cop' + (res.preservedCopies.length === 1 ? 'y' : 'ies') + ' so every group retains at least one file.');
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
        showToast('Moved ' + res.movedCount + ' file' + (res.movedCount === 1 ? '' : 's') + ' (' + formatBytes(res.freedBytes) + ') to recycle bin.');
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
      ? 'Recycle bin is empty'
      : state.binItems.length + ' item' + (state.binItems.length === 1 ? '' : 's') + ' · ' + formatBytes(state.binTotalBytes);
    el('btn-empty-bin').classList.toggle('hidden', state.binItems.length === 0);
    el('bin-empty').classList.toggle('hidden', state.binItems.length > 0);

    const listEl = el('bin-list');
    listEl.classList.toggle('hidden', state.binItems.length === 0);
    listEl.innerHTML = state.binItems.map((item) => {
      const checked = state.selectedBinIds.has(item.id);
      const thumbHtml = (item.category === 'photos' && item.thumbUrl)
        ? '<img src="' + escapeHtml(item.thumbUrl) + '" alt="" loading="lazy" />'
        : categorySvg(item.category);
      return (
        '<div class="bin-row' + (checked ? ' selected' : '') + '" data-bin-id="' + escapeHtml(item.id) + '">' +
          '<label class="check-hitbox" aria-label="Select ' + escapeHtml(item.fileName) + '">' +
            '<input type="checkbox" ' + (checked ? 'checked' : '') + ' />' +
          '</label>' +
          '<div class="thumb-box">' + thumbHtml + '</div>' +
          '<div class="file-info">' +
            '<div class="file-name">' + escapeHtml(item.fileName) + '</div>' +
            '<div class="file-path">' + escapeHtml(item.originalPath) + '</div>' +
            '<div class="file-sub tabular">' + formatBytes(item.size) + ' · ' + escapeHtml(formatDate(item.deletedAt)) + ' · Volume: ' + escapeHtml(item.volumeRoot) + '</div>' +
          '</div>' +
        '</div>'
      );
    }).join('');

    listEl.querySelectorAll('.bin-row').forEach((row) => {
      const id = row.getAttribute('data-bin-id');
      const img = row.querySelector('img');
      if (img) {
        const item = state.binItems.find((i) => i.id === id);
        img.addEventListener('error', () => {
          const box = row.querySelector('.thumb-box');
          if (box && item) box.innerHTML = categorySvg(item.category);
        });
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
        notes.push('Renamed ' + renamed.length + ' file' + (renamed.length === 1 ? '' : 's') + ' to avoid overwriting an existing file.');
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
      showToast('Restored ' + (res.restored ? res.restored.length : 0) + ' file' + ((res.restored && res.restored.length === 1) ? '' : 's') + '.');
    }
    refreshBin();
  }

  function confirmDeleteForeverSelected() {
    const count = state.selectedBinIds.size;
    if (count === 0) return;
    openConfirm(
      'Delete ' + count + ' file' + (count === 1 ? '' : 's') + ' forever?',
      'This permanently removes the selected files from the recycle bin and cannot be undone.',
      'Delete forever',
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
        if (res) showToast('Deleted ' + res.deletedCount + ' file' + (res.deletedCount === 1 ? '' : 's') + ' permanently.');
        refreshBin();
      }
    );
  }

  function confirmEmptyBin() {
    if (state.binItems.length === 0) return;
    openConfirm(
      'Empty recycle bin?',
      'All ' + state.binItems.length + ' items (' + formatBytes(state.binTotalBytes) + ') will be permanently deleted. This cannot be undone.',
      'Empty bin',
      true,
      () => {
        if (!bridge()) return;
        const res = safeParse(bridge().emptyRecycleBin(), null);
        state.selectedBinIds.clear();
        if (res && res.failures && res.failures.length > 0) {
          const banner = el('bin-feedback-banner');
          banner.textContent = 'Some files could not be deleted: ' + res.failures.map((f) => f.reason).join('; ');
          banner.classList.add('notice-danger');
          banner.classList.remove('hidden');
        } else {
          el('bin-feedback-banner').classList.add('hidden');
        }
        if (res) showToast('Deleted ' + res.deletedCount + ' item' + (res.deletedCount === 1 ? '' : 's') + '.');
        refreshBin();
      }
    );
  }

  function openPreview(group, file) {
    state.previewTarget = { group, file };
    el('preview-title').textContent = file.name;
    updatePreviewStar(state.favoriteFileSet.has(file.path));
    const body = el('preview-body');
    body.innerHTML = '';

    if (file.category === 'photos' && file.previewUrl) {
      const img = document.createElement('img');
      img.src = file.previewUrl;
      img.alt = file.name;
      img.addEventListener('error', () => {
        body.innerHTML = '<div class="body-text-sm">Preview unavailable for this image format.</div>';
      });
      body.appendChild(img);
    } else if (file.category === 'videos' && file.previewUrl) {
      const video = document.createElement('video');
      video.src = file.previewUrl;
      video.controls = true;
      video.playsInline = true;
      body.appendChild(video);
    } else if (file.category === 'audio' && file.previewUrl) {
      const audio = document.createElement('audio');
      audio.src = file.previewUrl;
      audio.controls = true;
      body.appendChild(audio);
    } else if (file.category === 'documents' && bridge() && /\.(txt|md|csv|json|xml|log)$/i.test(file.name)) {
      const pre = document.createElement('pre');
      pre.className = 'preview-text';
      pre.textContent = bridge().getTextPreview(file.path) || 'No text preview available.';
      body.appendChild(pre);
    } else {
      body.innerHTML = '<div style="display:flex;flex-direction:column;align-items:center;gap:8px;padding:16px">' +
        categorySvg(file.category) +
        '<span class="body-text-sm">Tap "Open with app" to view this file.</span>' +
        '</div>';
    }

    const hashPreview = group.hash ? group.hash.slice(0, 24) + (group.hash.length > 24 ? '…' : '') : 'N/A';
    el('preview-meta').innerHTML =
      '<div><strong>Path:</strong> ' + escapeHtml(file.path) + '</div>' +
      '<div class="tabular"><strong>Size:</strong> ' + formatBytes(file.size) + ' · <strong>Modified:</strong> ' + escapeHtml(formatDate(file.lastModified)) + '</div>' +
      '<div><strong>Match key:</strong> <span style="font-family:ui-monospace,monospace">' + escapeHtml(hashPreview) + '</span></div>';

    const selected = state.selectedPaths.has(file.path);
    el('preview-toggle-select').textContent = selected ? 'Keep this copy' : 'Select for bin';
    el('preview-modal').classList.remove('hidden');
  }

  function closePreview() {
    el('preview-modal').classList.add('hidden');
    el('preview-body').innerHTML = '';
    state.previewTarget = null;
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
          '<button class="icon-btn" type="button" data-remove-excluded="' + escapeHtml(folder) + '" aria-label="Remove excluded folder">' +
            '<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M18 6 6 18M6 6l12 12"/></svg>' +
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

    // Bind all 4 scan mode buttons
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
      showToast('Cleared ' + cleared + ' cached hash' + (cleared === 1 ? '' : 'es') + '.');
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
      el('preview-toggle-select').textContent = state.selectedPaths.has(file.path) ? 'Keep this copy' : 'Select for bin';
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
          showToast((payload && payload.error) || 'Could not use the selected folder.');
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
          showToast('Excluded folder added.');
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
