import { randomBytes } from 'node:crypto'
import { expect, request, test } from '@playwright/test'

const username = process.env.SI_UI_USERNAME || 'admin'
const password = process.env.SI_UI_PASSWORD ?? '1'
const ingestToken = process.env.SI_INGEST_TOKEN || ''

/**
 * 登录（若开启）→ 仪表盘 → 打开刚上报的一条链路。
 * 监测中心需已启动。登录关闭时跳过登录页。
 */
test('打开仪表盘并进入一条链路', async ({ page, baseURL }) => {
  const api = await request.newContext({ baseURL })
  const health = await api.get('/api/v1/health')
  expect(health.ok(), `监测中心未响应 ${baseURL} ，请先启动 insight-server`).toBeTruthy()

  const statusRes = await api.get('/api/v1/auth/status')
  expect(statusRes.ok()).toBeTruthy()
  const status = await statusRes.json()

  const traceId = randomBytes(16).toString('hex')
  const spanId = randomBytes(8).toString('hex')
  const now = Date.now()
  const headers: Record<string, string> = {}
  if (ingestToken) {
    headers['X-Insight-Token'] = ingestToken
  }
  const ingested = await api.post('/api/v1/spans/batch', {
    headers,
    data: {
      serviceName: 'insight-smoke',
      serviceInstance: 'smoke-local',
      batchId: `smoke-${traceId}`,
      spans: [
        {
          traceId,
          spanId,
          serviceName: 'insight-smoke',
          serviceInstance: 'smoke-local',
          operationName: 'GET /smoke/ping',
          spanKind: 'HTTP',
          startTime: now - 30,
          endTime: now,
          durationMs: 30,
          statusCode: 'OK',
          success: true
        }
      ]
    }
  })
  expect(
    ingested.ok(),
    `上报失败 ${ingested.status()} ${await ingested.text()}。若开启了上报令牌，请设置 SI_INGEST_TOKEN`
  ).toBeTruthy()

  await page.goto('/')
  if (status.uiAuthEnabled) {
    await expect(page.getByRole('heading', { name: '登录' })).toBeVisible()
    await page.getByPlaceholder('用户名').fill(username)
    await page.getByPlaceholder('密码').fill(password)
    await page.getByRole('button', { name: '登录', exact: true }).click()
  }
  await expect(page.getByRole('heading', { name: '监控仪表盘' })).toBeVisible()

  await page.goto(`/traces?hours=24&q=${traceId}`)
  const row = page.getByRole('row', { name: /\/smoke\/ping/ })
  await expect(row).toBeVisible()
  await row.click()

  await expect(page.getByRole('heading', { name: '链路详情' })).toBeVisible()
  await expect(page.locator('code.text-cyan')).toHaveText(traceId)
})
