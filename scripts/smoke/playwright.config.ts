import { defineConfig } from '@playwright/test'

/**
 * 对着已启动的监测中心跑。默认 http://localhost:9966，可用 SI_BASE_URL 覆盖。
 */
const baseURL = process.env.SI_BASE_URL || 'http://localhost:9966'

export default defineConfig({
  testDir: '.',
  testMatch: '**/*.spec.ts',
  timeout: 60_000,
  expect: { timeout: 20_000 },
  fullyParallel: false,
  retries: 0,
  reporter: 'list',
  use: {
    baseURL,
    headless: true,
    viewport: { width: 1440, height: 900 }
  },
  projects: [{ name: 'chromium', use: { browserName: 'chromium' } }]
})
