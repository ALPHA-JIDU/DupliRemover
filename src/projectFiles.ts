import JSZip from 'jszip';

export interface ProjectFile {
  path: string;
  content: string;
  group: 'Build & CI' | 'Manifest & Resources' | 'Kotlin Host & Core' | 'WebView UI Assets' | 'Unit Tests';
}

const rawModules = import.meta.glob(
  [
    '/.gitignore',
    '/build.gradle.kts',
    '/settings.gradle.kts',
    '/gradle.properties',
    '/gradle/wrapper/gradle-wrapper.properties',
    '/README.md',
    '/.github/workflows/build.yml',
    '/app/build.gradle.kts',
    '/app/proguard-rules.pro',
    '/app/src/main/AndroidManifest.xml',
    '/app/src/main/res/**/*',
    '/app/src/main/java/**/*',
    '/app/src/main/assets/**/*',
    '/app/src/test/java/**/*',
  ],
  { query: '?raw', import: 'default', eager: true }
) as Record<string, string>;

function classifyGroup(path: string): ProjectFile['group'] {
  if (path.startsWith('app/src/test/')) return 'Unit Tests';
  if (path.startsWith('app/src/main/assets/')) return 'WebView UI Assets';
  if (path.startsWith('app/src/main/java/')) return 'Kotlin Host & Core';
  if (path.startsWith('app/src/main/res/') || path === 'app/src/main/AndroidManifest.xml') {
    return 'Manifest & Resources';
  }
  return 'Build & CI';
}

export const PROJECT_FILES: ProjectFile[] = Object.entries(rawModules)
  .map(([rawPath, content]) => {
    const cleanPath = rawPath.replace(/^\//, '');
    return {
      path: cleanPath,
      content: String(content),
      group: classifyGroup(cleanPath),
    };
  })
  .sort((a, b) => a.path.localeCompare(b.path));

export function getRawAsset(path: string): string {
  return PROJECT_FILES.find((f) => f.path === path)?.content ?? '';
}

export async function downloadAndroidProjectZip(): Promise<void> {
  const zip = new JSZip();
  for (const file of PROJECT_FILES) {
    zip.file(file.path, file.content);
  }
  const blob = await zip.generateAsync({ type: 'blob' });
  const url = URL.createObjectURL(blob);
  const anchor = document.createElement('a');
  anchor.href = url;
  anchor.download = 'duplicate-finder-android.zip';
  document.body.appendChild(anchor);
  anchor.click();
  document.body.removeChild(anchor);
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}
