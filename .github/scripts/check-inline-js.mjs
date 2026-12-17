// يتأكد إن كل سكربت جوّه index.html سليم قبل البناء، فأي غلطة كتابة توقف البيلد
// بدل ما توصل للتليفون. بيستخدم نفس تقسيم المتصفح: من <script> لأقرب </script>.
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { execFileSync } from 'node:child_process';

const file = process.argv[2] || 'index.html';
const html = fs.readFileSync(file, 'utf8');
const re = /<script(?:\s[^>]*)?>([\s\S]*?)<\/script>/gi;

const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'lumen-js-'));
let checked = 0;
let failed = 0;
let totalBytes = 0;

for (const m of html.matchAll(re)) {
  const src = m[1];
  if (!src.trim()) continue;
  checked++;
  totalBytes += src.length;
  const out = path.join(dir, `script-${checked}.js`);
  fs.writeFileSync(out, src);
  try {
    execFileSync(process.execPath, ['--check', out], { stdio: 'pipe' });
  } catch (e) {
    failed++;
    const detail = String((e.stderr && e.stderr.toString()) || e.message || e);
    console.error(`\n${file}: السكربت رقم ${checked} فيه غلطة (${src.length} حرف):`);
    console.error(detail.trim());
  }
}

fs.rmSync(dir, { recursive: true, force: true });

console.log(`${file}: ${checked} سكربت — ${failed ? failed + ' فيهم غلط' : 'كلهم سليمين'} (${Math.round(totalBytes / 1024)} كيلو)`);
if (!checked) {
  console.error(`${file}: مفيش أي سكربت اتقرأ — اتأكد إن الملف هو الصفحة الصح`);
  process.exit(1);
}
process.exit(failed ? 1 : 0);
