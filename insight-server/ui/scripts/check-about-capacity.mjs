#!/usr/bin/env node
/**
 * 回归检查：关于页需展示 health 中的 storedSpans / evictedSpans，
 * 且不再把打开页面的时间标成「构建时间」。
 * 接入示例里的 Agent 版本须跟推荐 Agent 走，读不到时写成未知，不得回退到过期快照号。
 *
 * 用法：node scripts/check-about-capacity.mjs
 * 不满足时打印 FAIL 并以非 0 退出。
 */

import { readFileSync } from 'node:fs'
import { dirname, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const __dirname = dirname(fileURLToPath(import.meta.url))
const file = process.argv[2]
  ? resolve(process.argv[2])
  : resolve(__dirname, '../src/views/AboutView.vue')
const src = readFileSync(file, 'utf8')

const failures = []
if (!src.includes('已存 Span')) failures.push('missing "已存 Span" label on About')
if (!src.includes('已淘汰 Span')) failures.push('missing "已淘汰 Span" label on About')
if (!src.includes('/api/v1/health')) failures.push('About no longer reads /api/v1/health')
if (src.includes('构建时间')) failures.push('About still labels page-open time as "构建时间"')
if (src.includes('0.8.0-SNAPSHOT')) {
  failures.push('About still falls back to stale 0.8.0-SNAPSHOT in the Maven snippet')
}
if (!src.includes("return v || 'unknown'")) {
  failures.push('About Maven snippet no longer uses the recommended Agent version or unknown')
}

if (failures.length > 0) {
  for (const f of failures) console.error(`FAIL: ${f}`)
  process.exit(1)
}
console.log('OK: About shows stored/evicted spans, no build-time label, and snippet version follows recommended Agent')
