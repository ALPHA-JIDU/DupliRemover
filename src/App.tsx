import { useEffect, useMemo, useRef, useState } from 'react';
import { Check, Copy, Download, FolderOpen, RotateCcw, ShieldCheck } from 'lucide-react';
import { BrowserPreviewBridge } from './browserBridge';
import {
  PROJECT_FILES,
  downloadAndroidProjectZip,
  getRawAsset,
  type ProjectFile,
} from './projectFiles';

const GROUP_ORDER: ProjectFile['group'][] = [
  'Kotlin Host & Core',
  'WebView UI Assets',
  'Manifest & Resources',
  'Unit Tests',
  'Build & CI',
];

function buildPreviewSrcDoc(): string {
  const html = getRawAsset('app/src/main/assets/index.html');
  const css = getRawAsset('app/src/main/assets/styles.css');
  const js = getRawAsset('app/src/main/assets/app.js');

  return html
    .replace(/<meta http-equiv="Content-Security-Policy"[^>]*>/i, '')
    .replace('<link rel="stylesheet" href="styles.css" />', `<style>${css}</style>`)
    .replace('<script src="app.js"></script>', `<script>${js}</script>`);
}

export default function App() {
  const [mode, setMode] = useState<'preview' | 'files'>('preview');
  const [selectedPath, setSelectedPath] = useState<string>('app/src/main/java/com/duplicatefinder/MainActivity.kt');
  const [copied, setCopied] = useState(false);
  const [downloading, setDownloading] = useState(false);
  const [summary, setSummary] = useState({ fileCount: 0, groupCount: 0, binCount: 0, savedCount: 0, hasPermission: true });

  const iframeRef = useRef<HTMLIFrameElement | null>(null);
  const folderInputRef = useRef<HTMLInputElement | null>(null);
  const filesInputRef = useRef<HTMLInputElement | null>(null);
  const bridgeRef = useRef<BrowserPreviewBridge | null>(null);

  const srcDoc = useMemo(() => buildPreviewSrcDoc(), []);

  useEffect(() => {
    const bridge = new BrowserPreviewBridge({
      onThemeChange: (themeMode) => {
        const root = document.documentElement;
        if (themeMode === 'dark') {
          root.classList.add('dark');
        } else if (themeMode === 'light') {
          root.classList.remove('dark');
        } else {
          const prefersDark = window.matchMedia('(prefers-color-scheme: dark)').matches;
          root.classList.toggle('dark', prefersDark);
        }
      },
      onRequestFilePick: () => {
        folderInputRef.current?.click();
      },
      onStateSummary: (next) => setSummary(next),
    });
    bridgeRef.current = bridge;
  }, []);

  const handleIframeLoad = () => {
    bridgeRef.current?.attach(iframeRef.current);
  };

  const handleFolderPicked = (e: React.ChangeEvent<HTMLInputElement>) => {
    if (e.target.files && e.target.files.length > 0) {
      bridgeRef.current?.loadRealFiles(e.target.files);
    }
    e.target.value = '';
  };

  const handleDownloadZip = async () => {
    setDownloading(true);
    try {
      await downloadAndroidProjectZip();
    } finally {
      setDownloading(false);
    }
  };

  const selectedFile = PROJECT_FILES.find((f) => f.path === selectedPath) ?? PROJECT_FILES[0];

  const handleCopyFile = async () => {
    if (!selectedFile) return;
    try {
      await navigator.clipboard.writeText(selectedFile.content);
      setCopied(true);
      setTimeout(() => setCopied(false), 1800);
    } catch {
      setCopied(false);
    }
  };

  const groupedFiles = useMemo(() => {
    return GROUP_ORDER.map((group) => ({
      group,
      files: PROJECT_FILES.filter((f) => f.group === group),
    })).filter((entry) => entry.files.length > 0);
  }, []);

  return (
    <div className="min-h-screen bg-[#f6f7f8] dark:bg-[#0e1116] text-[#14181f] dark:text-[#eef1f5] flex flex-col">
      {/* Hidden real local file/folder pickers for testing the WebView UI with zero fake data */}
      <input
        ref={folderInputRef}
        type="file"
        multiple
        webkitdirectory=""
        className="hidden"
        onChange={handleFolderPicked}
      />
      <input
        ref={filesInputRef}
        type="file"
        multiple
        className="hidden"
        onChange={handleFolderPicked}
      />

      {/* 3-Zone Top Bar */}
      <header className="h-14 border-b border-[#dde2e7] dark:border-[#272f3c] bg-white dark:bg-[#151921] px-6 flex items-center justify-between gap-8 shrink-0">
        <span className="text-lg font-bold tracking-tight whitespace-nowrap shrink-0">
          Duplicate Finder
        </span>

        <nav className="flex items-center gap-6 text-sm font-medium">
          <button
            type="button"
            onClick={() => setMode('preview')}
            className={`whitespace-nowrap shrink-0 py-1 border-b-2 transition-colors cursor-pointer ${
              mode === 'preview'
                ? 'border-[#165b56] dark:border-[#3ea69a] text-[#14181f] dark:text-[#eef1f5]'
                : 'border-transparent text-[#525d6b] dark:text-[#a2adb9] hover:text-[#14181f] dark:hover:text-[#eef1f5]'
            }`}
          >
            Live Preview
          </button>
          <button
            type="button"
            onClick={() => setMode('files')}
            className={`whitespace-nowrap shrink-0 py-1 border-b-2 transition-colors cursor-pointer ${
              mode === 'files'
                ? 'border-[#165b56] dark:border-[#3ea69a] text-[#14181f] dark:text-[#eef1f5]'
                : 'border-transparent text-[#525d6b] dark:text-[#a2adb9] hover:text-[#14181f] dark:hover:text-[#eef1f5]'
            }`}
          >
            Project Files
          </button>
        </nav>

        <button
          type="button"
          onClick={handleDownloadZip}
          disabled={downloading}
          className="inline-flex items-center gap-2 px-4 py-2 rounded-lg bg-[#165b56] dark:bg-[#3ea69a] text-white dark:text-[#071917] text-xs font-semibold hover:opacity-90 transition-opacity whitespace-nowrap shrink-0 cursor-pointer disabled:opacity-60"
        >
          <Download className="w-3.5 h-3.5" />
          <span>{downloading ? 'Packing…' : 'Download .zip'}</span>
        </button>
      </header>

      {mode === 'preview' ? (
        <main className="flex-1 max-w-6xl w-full mx-auto px-6 py-8 grid grid-cols-1 lg:grid-cols-12 gap-8 items-start">
          {/* Exact Android WebView UI running inside a phone viewport */}
          <div className="lg:col-span-5 flex justify-center">
            <div className="w-full max-w-[390px] h-[740px] rounded-[28px] overflow-hidden border border-[#cfd6de] dark:border-[#2d3645] bg-white dark:bg-[#0e1116] shadow-[0_20px_50px_-20px_rgba(15,23,42,0.28)]">
              <iframe
                ref={iframeRef}
                title="Duplicate Finder Android WebView UI"
                srcDoc={srcDoc}
                onLoad={handleIframeLoad}
                sandbox="allow-scripts allow-same-origin"
                className="w-full h-full border-0"
              />
            </div>
          </div>

          {/* Interactive controls & architecture summary */}
          <div className="lg:col-span-7 flex flex-col gap-6">
            <div>
              <h1 className="text-3xl font-bold tracking-tight text-balance">
                Native Android duplicate finder, ready for Android Studio &amp; GitHub Actions.
              </h1>
              <p className="mt-3 text-[15px] leading-relaxed text-[#525d6b] dark:text-[#a2adb9] max-w-xl">
                The phone frame on the left runs the exact plain HTML, CSS, and JavaScript shipped inside{' '}
                <code className="text-[13px] text-[#14181f] dark:text-[#eef1f5]">app/src/main/assets/</code>.
                Pick a real folder or files from your computer to test the 3-stage SHA-256 scan with zero mock data.
              </p>
            </div>

            <div className="bg-white dark:bg-[#151921] border border-[#dde2e7] dark:border-[#272f3c] rounded-2xl p-6 flex flex-col gap-4">
              <div className="flex flex-wrap items-center justify-between gap-3">
                <h2 className="text-base font-semibold">Test with real files</h2>
                <span className="text-xs text-[#525d6b] dark:text-[#a2adb9] tabular-nums">
                  {summary.fileCount} loaded · {summary.groupCount} groups · {summary.savedCount} saved · {summary.binCount} in bin
                </span>
              </div>
              <div className="flex flex-wrap gap-3">
                <button
                  type="button"
                  onClick={() => folderInputRef.current?.click()}
                  className="inline-flex items-center gap-2 min-h-[44px] px-4 py-2 rounded-xl bg-[#165b56] dark:bg-[#3ea69a] text-white dark:text-[#071917] text-sm font-semibold hover:opacity-90 cursor-pointer"
                >
                  <FolderOpen className="w-4 h-4" />
                  <span>Select folder</span>
                </button>
                <button
                  type="button"
                  onClick={() => filesInputRef.current?.click()}
                  className="inline-flex items-center gap-2 min-h-[44px] px-4 py-2 rounded-xl bg-[#edf0f2] dark:bg-[#1d232e] border border-[#dde2e7] dark:border-[#272f3c] text-sm font-semibold hover:opacity-90 cursor-pointer"
                >
                  <span>Select files</span>
                </button>
                <button
                  type="button"
                  onClick={() => bridgeRef.current?.setPermission(!summary.hasPermission)}
                  className="inline-flex items-center gap-2 min-h-[44px] px-4 py-2 rounded-xl bg-[#edf0f2] dark:bg-[#1d232e] border border-[#dde2e7] dark:border-[#272f3c] text-sm font-semibold hover:opacity-90 cursor-pointer"
                >
                  <ShieldCheck className="w-4 h-4" />
                  <span>{summary.hasPermission ? 'Preview permission gate' : 'Grant preview permission'}</span>
                </button>
                {summary.fileCount > 0 && (
                  <button
                    type="button"
                    onClick={() => bridgeRef.current?.clearLoadedFiles()}
                    className="inline-flex items-center gap-2 min-h-[44px] px-4 py-2 rounded-xl border border-[#dde2e7] dark:border-[#272f3c] text-sm font-medium text-[#525d6b] dark:text-[#a2adb9] hover:text-[#14181f] dark:hover:text-[#eef1f5] cursor-pointer"
                  >
                    <RotateCcw className="w-4 h-4" />
                    <span>Clear session</span>
                  </button>
                )}
              </div>
              <p className="text-xs text-[#687382] dark:text-[#84909f]">
                All hashing runs locally in your browser using the Web Crypto API. On Android, Kotlin runs the same 3-stage pipeline in a foreground service with a SQLite cache and same-volume recycle bin.
              </p>
            </div>

            <div className="bg-white dark:bg-[#151921] border border-[#dde2e7] dark:border-[#272f3c] rounded-2xl divide-y divide-[#dde2e7] dark:divide-[#272f3c]">
              <div className="px-5 py-3.5 flex items-center justify-between text-sm">
                <span className="text-[#525d6b] dark:text-[#a2adb9]">Target platform</span>
                <span className="font-semibold tabular-nums">Kotlin · minSdk 30 · targetSdk 35</span>
              </div>
              <div className="px-5 py-3.5 flex items-center justify-between text-sm">
                <span className="text-[#525d6b] dark:text-[#a2adb9]">Network access</span>
                <span className="font-semibold">No INTERNET permission · External URLs blocked</span>
              </div>
              <div className="px-5 py-3.5 flex items-center justify-between text-sm">
                <span className="text-[#525d6b] dark:text-[#a2adb9]">Scan modes</span>
                <span className="font-semibold">Size · Head/tail 64 KB · Full SHA-256 · All 3 stages</span>
              </div>
              <div className="px-5 py-3.5 flex items-center justify-between text-sm">
                <span className="text-[#525d6b] dark:text-[#a2adb9]">Safety enforcement</span>
                <span className="font-semibold">Keep-one rule + pre-delete re-hash in Kotlin</span>
              </div>
              <div className="px-5 py-3.5 flex items-center justify-between text-sm">
                <span className="text-[#525d6b] dark:text-[#a2adb9]">Android project files</span>
                <span className="font-semibold tabular-nums">{PROJECT_FILES.length} files included in .zip</span>
              </div>
            </div>
          </div>
        </main>
      ) : (
        <main className="flex-1 max-w-[1440px] w-full mx-auto grid grid-cols-1 lg:grid-cols-12 min-h-[calc(100vh-3.5rem)]">
          {/* File tree sidebar */}
          <aside className="lg:col-span-4 xl:col-span-3 border-b lg:border-b-0 lg:border-r border-[#dde2e7] dark:border-[#272f3c] bg-white dark:bg-[#151921] p-4 overflow-y-auto max-h-[40vh] lg:max-h-[calc(100vh-3.5rem)]">
            <div className="flex flex-col gap-5">
              {groupedFiles.map(({ group, files }) => (
                <div key={group}>
                  <h2 className="text-xs font-semibold text-[#525d6b] dark:text-[#a2adb9] px-2 mb-1.5">
                    {group}
                  </h2>
                  <ul className="flex flex-col gap-0.5">
                    {files.map((file) => {
                      const active = selectedFile?.path === file.path;
                      const shortName = file.path.split('/').pop() || file.path;
                      return (
                        <li key={file.path}>
                          <button
                            type="button"
                            onClick={() => setSelectedPath(file.path)}
                            className={`w-full text-left px-2.5 py-2 rounded-lg text-xs transition-colors cursor-pointer ${
                              active
                                ? 'bg-[#e3f0ee] dark:bg-[#173330] text-[#165b56] dark:text-[#3ea69a] font-semibold'
                                : 'text-[#14181f] dark:text-[#eef1f5] hover:bg-[#edf0f2] dark:hover:bg-[#1d232e]'
                            }`}
                          >
                            <div className="truncate">{shortName}</div>
                            <div className="truncate text-[11px] font-normal text-[#687382] dark:text-[#84909f]">
                              {file.path}
                            </div>
                          </button>
                        </li>
                      );
                    })}
                  </ul>
                </div>
              ))}
            </div>
          </aside>

          {/* Source viewer */}
          <section className="lg:col-span-8 xl:col-span-9 flex flex-col min-w-0 bg-[#f6f7f8] dark:bg-[#0e1116]">
            {selectedFile && (
              <>
                <div className="px-6 py-3 border-b border-[#dde2e7] dark:border-[#272f3c] bg-white dark:bg-[#151921] flex items-center justify-between gap-4">
                  <div className="min-w-0">
                    <div className="font-mono text-xs font-semibold truncate">{selectedFile.path}</div>
                    <div className="text-[11px] text-[#687382] dark:text-[#84909f] tabular-nums">
                      {selectedFile.content.split('\n').length} lines · {selectedFile.content.length.toLocaleString()} chars
                    </div>
                  </div>
                  <button
                    type="button"
                    onClick={handleCopyFile}
                    className="inline-flex items-center gap-1.5 min-h-[38px] px-3 py-1.5 rounded-lg border border-[#dde2e7] dark:border-[#272f3c] bg-[#f6f7f8] dark:bg-[#1d232e] text-xs font-semibold cursor-pointer whitespace-nowrap shrink-0"
                  >
                    {copied ? <Check className="w-3.5 h-3.5 text-[#165b56] dark:text-[#3ea69a]" /> : <Copy className="w-3.5 h-3.5" />}
                    <span>{copied ? 'Copied' : 'Copy'}</span>
                  </button>
                </div>
                <div className="flex-1 overflow-auto p-6">
                  <pre className="text-[12.5px] leading-relaxed font-mono text-[#14181f] dark:text-[#e6ebf2] whitespace-pre overflow-x-auto">
                    {selectedFile.content}
                  </pre>
                </div>
              </>
            )}
          </section>
        </main>
      )}
    </div>
  );
}
