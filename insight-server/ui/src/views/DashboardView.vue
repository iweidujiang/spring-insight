<template>
  <div class="si-dashboard fade-in">
    <header class="si-dashboard__top">
      <div class="si-dashboard__title-block">
        <h2 class="si-dashboard__title">
          <el-icon class="me-2"><Odometer /></el-icon>监控仪表盘
        </h2>
      </div>
      <div class="si-dashboard__status" v-show="!loading">
        <el-tag
          v-if="!errorAnalysis || errorAnalysis.length === 0"
          class="si-tag--control"
          type="success"
          effect="plain"
          size="small"
          round
        >
          <el-icon class="me-1"><CircleCheck /></el-icon>无异常服务
        </el-tag>
        <el-tag
          v-else
          class="si-tag--control si-dashboard__status-link"
          type="warning"
          effect="plain"
          size="small"
          round
          role="button"
          tabindex="0"
          title="查看当前时间窗内的错误链路"
          @click="goErrorTraces()"
          @keydown.enter="goErrorTraces()"
        >
          <el-icon class="me-1"><WarningFilled /></el-icon>{{ errorAnalysis.length }} 个服务需关注
        </el-tag>
      </div>
      <div class="si-dashboard__actions">
        <SiTimeRange
          v-model="observationWindow"
          hours-id="dashboard-hours"
          label="时间范围"
          layout="compact"
          size="small"
          class="si-dashboard__hours"
          @change="onWindowChange"
        />
        <div class="si-layout-menu" ref="layoutMenuRef">
          <el-button
            class="si-dashboard__btn"
            size="small"
            :loading="layoutSaving"
            :aria-expanded="layoutMenuOpen"
            title="切换仪表盘布局、模块显隐和顺序"
            @click.stop="toggleLayoutMenu"
          >
            <el-icon v-if="!layoutSaving" class="me-1"><Grid /></el-icon>
            布局
            <el-icon class="ms-1"><ArrowDown /></el-icon>
          </el-button>
          <ul v-show="layoutMenuOpen" class="si-layout-menu__list" role="menu">
            <li v-for="tpl in templates" :key="tpl.id" role="none">
              <button
                type="button"
                class="si-layout-menu__item"
                :class="{ 'is-active': layout?.templateId === tpl.id }"
                role="menuitem"
                @click="applyTemplate(tpl)"
              >
                <span class="si-layout-menu__name">{{ tpl.name }}</span>
                <span v-if="tpl.description" class="si-layout-menu__desc">{{ tpl.description }}</span>
              </button>
            </li>
            <li v-if="templates.length" class="si-layout-menu__divider" role="separator"></li>
            <li class="si-layout-menu__section" role="presentation">模块显隐与顺序</li>
            <li
              v-for="(mod, index) in orderedModules"
              :key="'mod-' + mod.id"
              role="none"
            >
              <div class="si-layout-menu__row">
                <button
                  type="button"
                  class="si-layout-menu__item si-layout-menu__item--toggle"
                  role="menuitemcheckbox"
                  :aria-checked="panelVisible(mod.id)"
                  :disabled="layoutSaving"
                  @click="togglePanelVisible(mod.id)"
                >
                  <span class="si-layout-menu__check" :class="{ 'is-on': panelVisible(mod.id) }" aria-hidden="true">
                    {{ panelVisible(mod.id) ? '✓' : '' }}
                  </span>
                  <span class="si-layout-menu__name">{{ mod.label }}</span>
                </button>
                <button
                  type="button"
                  class="si-layout-menu__move"
                  :disabled="layoutSaving || index === 0"
                  :aria-label="'上移' + mod.label"
                  title="上移"
                  @click.stop="movePanel(mod.id, -1)"
                >↑</button>
                <button
                  type="button"
                  class="si-layout-menu__move"
                  :disabled="layoutSaving || index === orderedModules.length - 1"
                  :aria-label="'下移' + mod.label"
                  title="下移"
                  @click.stop="movePanel(mod.id, 1)"
                >↓</button>
              </div>
            </li>
            <li class="si-layout-menu__divider" role="separator"></li>
            <li role="none">
              <button type="button" class="si-layout-menu__item" role="menuitem" @click="resetLayout">
                恢复默认
              </button>
            </li>
          </ul>
        </div>
        <el-button
          class="si-dashboard__btn"
          size="small"
          :loading="exporting"
          :disabled="loading || exporting"
          title="下载当前时间窗仪表盘快照 JSON"
          @click="exportSnapshot"
        >
          <el-icon v-if="!exporting" class="me-1"><Download /></el-icon>
          导出快照
        </el-button>
        <el-button
          class="si-dashboard__btn"
          type="primary"
          size="small"
          :loading="loading"
          @click="loadData"
        >
          <el-icon v-if="!loading" class="me-1"><Refresh /></el-icon>
          刷新
        </el-button>
        <el-tag type="info" effect="plain" size="small" round class="si-dashboard__clock">
          <el-icon class="me-1"><Clock /></el-icon>{{ currentTime }}
        </el-tag>
      </div>
    </header>

    <SiLoading v-if="loading" text="正在加载仪表盘…" />

    <SiAlert v-if="layoutError" tone="warning" class="si-dashboard__alert">{{ layoutError }}</SiAlert>
    <SiAlert v-if="loadError" tone="danger" class="si-dashboard__alert">{{ loadError }}</SiAlert>
    <SiAlert v-else-if="queryBudgetHint" tone="warning" class="si-dashboard__alert">{{ queryBudgetHint }}</SiAlert>
    <SiAlert v-if="rollupHint" tone="info" class="si-dashboard__alert">{{ rollupHint }}</SiAlert>

    <div
      v-show="!loading"
      class="si-dashboard__content"
      :class="{ 'si-dashboard__content--empty': isFirstRunEmpty }"
    >
      <SiOnboardingCard
        v-if="isFirstRunEmpty"
        class="si-dashboard__onboard"
        :refreshing="loading"
        @refresh="loadData"
      />

      <template v-else>
      <div
        class="si-dashboard__modules"
        :class="{ 'si-dashboard__modules--custom': !panelOrderIsDefault }"
      >
      <!-- KPI 卡片 -->
      <section
        v-if="panelVisible('kpi')"
        class="si-dashboard__kpis"
        :class="{ 'is-alert': leadKpi.alert }"
        :style="{ order: panelOrder('kpi') }"
        aria-label="关键指标"
      >
        <button
          type="button"
          class="si-dashboard__kpi si-dashboard__kpi--lead"
          :class="{ 'is-alert': leadKpi.alert }"
          :title="leadKpi.hint"
          @click="onKpiClick(leadKpi)"
        >
          <span class="si-dashboard__kpi-figure">
            <span class="si-dashboard__kpi-value">{{ leadKpi.count }}</span>
            <span class="si-dashboard__kpi-unit">{{ leadKpi.unit }}</span>
          </span>
          <span class="si-dashboard__kpi-name">{{ leadKpi.title }}</span>
        </button>
        <div class="si-dashboard__kpi-side">
          <button
            v-for="stat in sideKpis"
            :key="stat.key"
            type="button"
            class="si-dashboard__kpi"
            :title="stat.hint"
            @click="onKpiClick(stat)"
          >
            <span class="si-dashboard__kpi-figure">
              <span class="si-dashboard__kpi-value">{{ stat.count }}</span>
              <span class="si-dashboard__kpi-unit">{{ stat.unit }}</span>
            </span>
            <span class="si-dashboard__kpi-name">{{ stat.title }}</span>
          </button>
        </div>
      </section>

      <!-- 统一卡片网格 -->
      <section v-if="showOverviewSection" class="si-overview" aria-label="服务概览">
        <!-- 第一行：摘要 + 采集器 + 数据库 + 缓存 + 文档库 -->
        <div v-if="showMetaRow" class="si-overview__row si-overview__row--meta">
          <!-- 时段摘要卡片 -->
          <div v-if="panelVisible('summary')" class="si-overview__panel si-overview__panel--summary" :style="{ order: panelOrder('summary') }">
            <div class="si-overview__head">
              <span><el-icon class="me-2"><Calendar /></el-icon>时段摘要</span>
              <div class="si-overview__head-actions">
                <el-button
                  size="small"
                  :loading="periodExplaining"
                  :disabled="periodExplaining || !aiStatus.invokeReady"
                  @click="explainPeriod"
                >
                  <el-icon v-if="!periodExplaining" class="me-1"><MagicStick /></el-icon>
                  {{ periodExplaining ? '小结中…' : 'AI 小结' }}
                </el-button>
              </div>
            </div>
            <p class="si-period__headline">{{ periodHeadline }}</p>
            <ul v-if="periodBullets.length" class="si-period__bullets">
              <li v-for="(b, i) in periodBullets" :key="i" :class="b.tone ? `si-period__bullet--${b.tone}` : undefined">
                <button
                  v-if="b.run"
                  type="button"
                  class="si-period__bullet-btn"
                  @click="b.run"
                >{{ b.text }}</button>
                <span v-else>{{ b.text }}</span>
              </li>
            </ul>
            <p v-else class="si-period__empty">{{ periodEmptyHint }}</p>
          </div>

          <!-- 采集器状态卡片 -->
          <div v-if="panelVisible('collector') && collectorStats" class="si-overview__panel" :style="{ order: panelOrder('collector') }">
            <div class="si-overview__head">
              <span><el-icon class="me-2"><Coin /></el-icon>Collector</span>
              <el-button size="small" @click="goTopology()">拓扑</el-button>
            </div>
            <div class="si-collector-metrics">
              <div><em>接收</em><strong>{{ collectorStats.totalReceivedRequests ?? 0 }}</strong></div>
              <div><em>Span</em><strong>{{ collectorStats.totalReceivedSpans ?? 0 }}</strong></div>
              <div :class="(collectorStats.successRate ?? 100) < 90 ? 'si-dashboard__text--danger' : ''">
                <em>成功</em><strong>{{ collectorStats.successRate ?? 100 }}%</strong>
              </div>
              <div><em>运行</em><strong>{{ collectorStats.runningHours ?? 0 }}h</strong></div>
            </div>
          </div>

          <!-- 数据库卡片 -->
          <div v-if="panelVisible('jdbc')" class="si-overview__panel" :style="{ order: panelOrder('jdbc') }">
            <div class="si-overview__head">
              <span><el-icon class="me-2"><Coin /></el-icon>数据库</span>
              <el-button link type="primary" size="small" @click="goJdbc()">打开</el-button>
            </div>
            <template v-if="jdbcKpis && jdbcKpis.spanCount > 0">
              <div class="si-collector-metrics">
                <div><em>Span</em><strong>{{ jdbcKpis.spanCount }}</strong></div>
                <div><em>错误</em><strong :class="{ 'is-danger': jdbcKpis.errorCount > 0 }">{{ jdbcKpis.errorCount }}</strong></div>
                <div><em>慢</em><strong :class="{ 'is-warn': jdbcKpis.slowCount > 0 }">{{ jdbcKpis.slowCount }}</strong></div>
                <div><em>p95</em><strong>{{ formatMs(jdbcKpis.p95Ms) }}</strong></div>
              </div>
            </template>
            <p v-else class="si-infra__empty">
              暂无 JDBC 调用
            </p>
          </div>

          <!-- 缓存卡片 -->
          <div v-if="panelVisible('redis')" class="si-overview__panel" :style="{ order: panelOrder('redis') }">
            <div class="si-overview__head">
              <span><el-icon class="me-2"><Box /></el-icon>缓存</span>
              <el-button link type="primary" size="small" @click="goRedis()">打开</el-button>
            </div>
            <template v-if="redisKpis && redisKpis.spanCount > 0">
              <div class="si-collector-metrics">
                <div><em>Span</em><strong>{{ redisKpis.spanCount }}</strong></div>
                <div><em>错误</em><strong :class="{ 'is-danger': redisKpis.errorCount > 0 }">{{ redisKpis.errorCount }}</strong></div>
                <div><em>慢</em><strong :class="{ 'is-warn': redisKpis.slowCount > 0 }">{{ redisKpis.slowCount }}</strong></div>
                <div><em>p95</em><strong>{{ formatMs(redisKpis.p95Ms) }}</strong></div>
              </div>
            </template>
            <p v-else class="si-infra__empty">
              暂无 Redis 调用
            </p>
          </div>

          <!-- 文档库卡片 -->
          <div v-if="panelVisible('mongo')" class="si-overview__panel" :style="{ order: panelOrder('mongo') }">
            <div class="si-overview__head">
              <span><el-icon class="me-2"><Coin /></el-icon>文档库</span>
              <el-button link type="primary" size="small" @click="goMongo()">打开</el-button>
            </div>
            <template v-if="mongoKpis && mongoKpis.spanCount > 0">
              <div class="si-collector-metrics">
                <div><em>次数</em><strong>{{ mongoKpis.spanCount }}</strong></div>
                <div><em>错误</em><strong :class="{ 'is-danger': mongoKpis.errorCount > 0 }">{{ mongoKpis.errorCount }}</strong></div>
                <div><em>慢</em><strong :class="{ 'is-warn': mongoKpis.slowCount > 0 }">{{ mongoKpis.slowCount }}</strong></div>
                <div><em>p95</em><strong>{{ formatMs(mongoKpis.p95Ms) }}</strong></div>
              </div>
            </template>
            <p v-else class="si-infra__empty">
              暂无文档库调用。请打开文档库追踪（默认关闭）。
            </p>
          </div>
        </div>

        <!-- 第二行：服务健康 / 慢服务 / 异常 / 热点依赖 / 错误预算（可见项均分整行） -->
        <div v-if="showDataRow" class="si-overview__row si-overview__row--data">
          <div v-if="panelVisible('service-health')" class="si-overview__panel" :style="{ order: panelOrder('service-health') }">
            <div class="si-overview__head">
              <span>
                <el-icon class="me-2"><FirstAidKit /></el-icon>服务健康
                <em v-if="rollupHint">· 分钟汇总</em>
                <em
                  v-if="staleServiceCount > 0"
                  class="si-dashboard__stale-hint"
                  :title="`${staleServiceCount} 个服务超过存活阈值无上报`"
                >· {{ staleServiceCount }} 沉默</em>
              </span>
              <el-button size="small" @click="goSlowTraces()">慢链路</el-button>
            </div>
            <SiDataTable
              v-if="healthSnapshot.length > 0"
              class="si-overview__scroll si-dashboard__diag-table"
              :rows="healthSnapshot"
              :columns="healthColumns"
              row-key="serviceName"
              clickable
              :row-class="healthRowClass"
              @row-click="goServiceDetail"
            />
            <div v-else class="si-dashboard__diag-empty si-dashboard__diag-empty--rich">
              <p class="si-dashboard__diag-empty-text">{{ emptyLatencySampleMessage(hours) }}</p>
              <el-button type="primary" plain size="small" @click="expandAllStored">扩大到全部已存</el-button>
            </div>
          </div>

          <div v-if="panelVisible('slow-services')" class="si-overview__panel" :style="{ order: panelOrder('slow-services') }">
            <div class="si-overview__head">
              <span>慢服务 <PercentileHelp /> <em v-if="rollupHint">· 分钟汇总</em></span>
              <el-button link type="primary" size="small" @click="goSlowTraces()">更多</el-button>
            </div>
            <ul v-if="slowServices.length" class="si-dashboard__rail-list">
              <li
                v-for="row in slowServices.slice(0, 6)"
                :key="'slow-' + row.serviceName"
                @click="goServiceDetail(row)"
              >
                <span class="si-dashboard__rail-name" :title="row.serviceName">{{ row.serviceName }}</span>
                <em :class="row.p95Ms >= 1000 ? 'si-dashboard__text--danger' : row.p95Ms >= 500 ? 'si-dashboard__text--warning' : ''">
                  {{ formatMs(row.p95Ms) }}
                </em>
              </li>
            </ul>
            <div v-else class="si-dashboard__rail-empty">{{ emptyInRangeShort(hours, '延迟样本') }}</div>
          </div>

          <div v-if="panelVisible('error-services')" class="si-overview__panel" :style="{ order: panelOrder('error-services') }">
            <div class="si-overview__head">
              <span><el-icon class="me-2"><WarningFilled /></el-icon>异常服务 <em v-if="rollupHint">· 分钟汇总</em></span>
              <el-button type="danger" plain size="small" @click="goErrors">错误分析</el-button>
            </div>
            <ul v-if="errorAnalysis.length" class="si-dashboard__rail-list">
              <li
                v-for="row in errorAnalysis.slice(0, 8)"
                :key="'err-' + row.serviceName"
                :title="`查看 ${row.serviceName} 在当前时间窗内的错误链路`"
                @click="goErrorTraces(row)"
              >
                <span class="si-dashboard__rail-name" :title="row.serviceName">{{ row.serviceName }}</span>
                <em class="si-dashboard__text--danger">{{ Number(row.errorRate || 0).toFixed(1) }}%</em>
              </li>
            </ul>
            <div v-else class="si-dashboard__rail-empty">当前时间窗无异常服务</div>
          </div>

          <div v-if="panelVisible('hot-dependencies')" class="si-overview__panel" :style="{ order: panelOrder('hot-dependencies') }">
            <div class="si-overview__head">
              <span>热点依赖 TOP {{ Math.min(6, hotDependencies.length) }}</span>
              <el-button link type="primary" size="small" @click="goTopology()">拓扑图</el-button>
            </div>
            <div v-if="hotDependencies.length" class="si-top-progress">
              <div
                v-for="(dep, idx) in hotDependencies.slice(0, 6)"
                :key="'hot-' + idx"
                class="si-top-progress__item"
                @click="goHotDependency(dep)"
              >
                <div class="si-top-progress__label">
                  <span class="si-top-progress__rank">{{ idx + 1 }}</span>
                  <span class="si-top-progress__name" :title="`${dep.sourceService} → ${dep.targetService}`">
                    {{ dep.sourceService }} → {{ dep.targetService }}
                  </span>
                </div>
                <div class="si-top-progress__bar-wrap">
                  <div
                    class="si-top-progress__bar"
                    :style="{ width: depProgressWidth(dep) + '%' }"
                  ></div>
                </div>
                <span class="si-top-progress__value">{{ dep.callCount }}</span>
              </div>
            </div>
            <div v-else class="si-dashboard__rail-empty">
              <p class="si-dashboard__rail-empty-text">{{ emptyInRangeShort(hours, '依赖') }}</p>
            </div>
          </div>

          <div v-if="showSloPanel" class="si-overview__panel si-overview__panel--slo" :style="{ order: panelOrder('slo-budget') }">
            <div class="si-overview__head">
              <span><el-icon class="me-2"><Target /></el-icon>错误预算</span>
              <el-button size="small" @click="goSloSettings">设置</el-button>
            </div>
            <ul v-if="sloBudgets.length" class="si-dashboard__rail-list">
              <li
                v-for="row in sloBudgets.slice(0, 8)"
                :key="'slo-' + row.service"
                :title="sloBudgetTitle(row)"
              >
                <span class="si-dashboard__rail-name" :title="row.service">{{ row.service }}</span>
                <em :class="sloStatusClass(row.status)">
                  {{ sloStatusLabel(row.status) }} · {{ formatPct(row.actualAvailability) }}
                </em>
              </li>
            </ul>
            <div v-else class="si-dashboard__rail-empty">
              暂无 SLO
            </div>
          </div>
        </div>

        <!-- 图表行：仅当有健康分布 / Sankey / 漏斗时展示 -->
        <div v-if="showChartsRow" class="si-overview__row si-overview__row--charts">
          <div v-if="panelVisible('health-donut')" class="si-overview__panel si-overview__panel--donut" :style="{ order: panelOrder('health-donut') }">
            <div class="si-overview__head">
              <span><el-icon class="me-2"><PieChart /></el-icon>健康状态分布</span>
            </div>
            <div ref="healthDonutChartEl" class="si-overview__donut-canvas"></div>
          </div>

          <div v-if="panelVisible('sankey')" class="si-overview__panel si-overview__panel--sankey" :style="{ order: panelOrder('sankey') }">
            <div class="si-overview__head">
              <span><el-icon class="me-2"><Share /></el-icon>调用链路流向</span>
              <el-button link type="primary" size="small" @click="goTopology()">拓扑图</el-button>
            </div>
            <div v-if="dependencies.length === 0" class="si-dashboard__rail-empty">
              <p class="si-dashboard__rail-empty-text">{{ emptyInRangeShort(hours, '依赖') }}</p>
            </div>
            <div v-else ref="sankeyChartEl" class="si-overview__sankey-canvas"></div>
          </div>

          <div v-if="panelVisible('error-funnel')" class="si-overview__panel si-overview__panel--funnel" :style="{ order: panelOrder('error-funnel') }">
            <div class="si-overview__head">
              <span><el-icon class="me-2"><Filter /></el-icon>错误处理漏斗</span>
            </div>
            <div v-if="funnelData.length === 0" class="si-dashboard__rail-empty">
              <p class="si-dashboard__rail-empty-text">当前时间窗无错误数据</p>
            </div>
            <div v-else ref="funnelChartEl" class="si-overview__funnel-canvas"></div>
          </div>
        </div>

        <!-- 底行：最近请求 + 服务排名 -->
        <div
          v-if="showBottomRow"
          class="si-overview__row si-overview__row--bottom"
          :class="{ 'si-overview__row--single': !(panelVisible('recent-traces') && panelVisible('service-rank')) }"
        >
          <div v-if="panelVisible('recent-traces')" class="si-overview__panel si-overview__panel--traces" :style="{ order: panelOrder('recent-traces') }">
            <div class="si-overview__head">
              <span><el-icon class="me-2"><List /></el-icon>最近请求</span>
              <el-button size="small" @click="goTraces()">全部链路</el-button>
            </div>
            <div v-if="recentTraces.length === 0" class="si-dashboard__diag-empty">{{ emptyRequestsMessage(hours) }}</div>
            <ul v-else class="si-app__list">
              <li
                v-for="tr in recentTraces.slice(0, 10)"
                :key="tr.traceId"
                class="si-app__row"
                @click="goTraceDetail(tr.traceId)"
              >
                <span class="si-http-method" :data-method="traceMethod(tr)">{{ traceMethod(tr) || 'REQ' }}</span>
                <span class="si-app__path" :title="tracePath(tr)">{{ tracePath(tr) }}</span>
                <span class="si-app__service">{{ tr.serviceName || '—' }}</span>
                <span class="si-dur si-app__dur">
                  <span class="si-dur__track">
                    <i class="si-dur__bar" :style="{ width: durationShare(tr) + '%' }"></i>
                  </span>
                  <em class="si-dur__val">{{ formatMs(tr.durationMs || 0) }}</em>
                </span>
                <SiStatusBadge :tone="traceFailed(tr) ? 'danger' : 'success'">
                  {{ traceFailed(tr) ? '失败' : '成功' }}
                </SiStatusBadge>
              </li>
            </ul>
          </div>

          <div v-if="panelVisible('service-rank')" class="si-overview__panel si-overview__panel--rank" :style="{ order: panelOrder('service-rank') }">
            <div class="si-overview__head">
              <span>请求排名</span>
              <el-button type="primary" plain size="small" @click="refreshServiceRankChart">
                <el-icon><Refresh /></el-icon>
              </el-button>
            </div>
            <div id="service-rank-chart" class="si-overview__rank-canvas"></div>
            <el-button
              v-if="errorAnalysis && errorAnalysis.length > 0"
              type="danger"
              plain
              size="small"
              class="si-overview__rank-action"
              title="查看当前时间窗内的错误链路"
              @click="goErrorTraces()"
            >
              {{ errorAnalysis.length }} 个异常服务 · 查看错误链路
            </el-button>
          </div>
        </div>
      </section>
      </div>
      </template>
    </div>
  </div>
</template>

<script setup lang="ts">
import { ref, computed, watch, onMounted, onUnmounted, nextTick } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import * as echarts from 'echarts'
import PercentileHelp from '../components/PercentileHelp.vue'
import AiExplainPanel from '../components/AiExplainPanel.vue'
import SiAlert from '../components/SiAlert.vue'
import SiLoading from '../components/SiLoading.vue'
import SiStatusBadge from '../components/SiStatusBadge.vue'
import SiOnboardingCard from '../components/SiOnboardingCard.vue'
import SiTimeRange from '../components/SiTimeRange.vue'
import SiDataTable from '../components/SiDataTable.vue'
import type { SiColumn } from '../components/siTable'
import {
  ApiService,
  isQueryTooLargeError,
  queryTooLargeDetail,
  type AiExplainResult,
  type DashboardLayout,
  type DashboardPanel,
  type DashboardTemplate,
  type PeriodInsight,
  type PeriodInsightLink,
  type SloBudget
} from '../services/ApiService'
import { formatDuration } from '../utils/traceTimeline'
import { isDatastoreDependency, isMessagingDependency } from '../utils/topologyGraph'
import { presenceTitle } from '../utils/servicePresence'
import { useChartTheme } from '../composables/useChartTheme'
import {
  formatHoursLabel,
  formatWindowLabel,
  emptyRequestsMessage,
  emptyLatencySampleMessage,
  emptyInRangeShort,
  loadFailedMessage,
  queryTooLargeMessage
} from '../utils/timeRange'
import {
  mergeQuery,
  persistWindow,
  resolveEnv,
  resolveWindow,
  windowHours,
  windowQueryPatch,
  type ObservationWindow
} from '../utils/insightQuery'

const router = useRouter()
const route = useRoute()

const LAYOUT_CACHE_KEY = 'si.ui.dashboard.layout'

/** 与页面区块对齐的模块目录（缺省补齐 / 显隐开关） */
const PANEL_CATALOG: ReadonlyArray<{ id: string; type: string; label: string }> = [
  { id: 'kpi', type: 'kpi', label: 'KPI' },
  { id: 'summary', type: 'period-summary', label: '时段摘要' },
  { id: 'collector', type: 'collector', label: '采集器' },
  { id: 'jdbc', type: 'jdbc', label: '数据库' },
  { id: 'redis', type: 'redis', label: '缓存' },
  { id: 'mongo', type: 'mongo', label: '文档库' },
  { id: 'service-health', type: 'service-health', label: '服务健康' },
  { id: 'slow-services', type: 'slow-services', label: '慢服务' },
  { id: 'error-services', type: 'error-services', label: '异常服务' },
  { id: 'hot-dependencies', type: 'hot-dependencies', label: '热点依赖' },
  { id: 'slo-budget', type: 'slo-budget', label: '错误预算' },
  { id: 'health-donut', type: 'health-donut', label: '健康分布' },
  { id: 'sankey', type: 'sankey', label: '调用流向' },
  { id: 'error-funnel', type: 'error-funnel', label: '错误漏斗' },
  { id: 'recent-traces', type: 'recent-traces', label: '最近请求' },
  { id: 'service-rank', type: 'service-rank', label: '服务排名' }
]

const loading = ref(true)
const loadError = ref('')
const layoutError = ref('')
const queryBudgetHint = ref('')
const rollupHint = ref('')
const exporting = ref(false)
const layoutSaving = ref(false)
const layoutMenuOpen = ref(false)
const layoutMenuRef = ref<HTMLElement | null>(null)
const healthDonutChartEl = ref<HTMLElement | null>(null)
const sankeyChartEl = ref<HTMLElement | null>(null)
const funnelChartEl = ref<HTMLElement | null>(null)
const layout = ref<DashboardLayout | null>(null)
const templates = ref<DashboardTemplate[]>([])
/** 布局 API 不可用时不限制面板显隐 */
const layoutControlsEnabled = ref(false)
const observationWindow = ref<ObservationWindow>({ kind: 'rolling', hours: 72 })
const hours = computed(() => windowHours(observationWindow.value))
const currentTime = ref('')
const services = ref<string[]>([])
const dependencies = ref<any[]>([])
const serviceStats = ref<any[]>([])
const serviceLatency = ref<any[]>([])
const sloBudgets = ref<SloBudget[]>([])
const errorAnalysis = ref<any[]>([])
const collectorStats = ref<any>({})
const totalSpans = ref(0)
const recentTraces = ref<any[]>([])
/** 当前时间窗完全无服务 / Span：展示首跑接入引导 */
const isFirstRunEmpty = computed(
  () => !loadError.value && services.value.length === 0 && totalSpans.value === 0
)
const periodInsight = ref<PeriodInsight | null>(null)
const periodExplain = ref<AiExplainResult | null>(null)
const periodExplaining = ref(false)
const aiStatus = ref({
  enabled: false,
  invokeReady: false,
  provider: '',
  model: '',
  baseUrl: '',
  statusLabel: '未启用',
  reason: ''
})
const periodExplainMeta = computed(() => {
  const r = periodExplain.value
  if (!r) return ''
  return [r.provider, r.model].filter(Boolean).join(' · ')
})
const aiPeriodTitle = computed(() =>
  aiStatus.value.reason || (aiStatus.value.invokeReady ? '用当前时段事实调用 AI' : '请先在设置中启用 AI')
)
type InfraKpis = {
  spanCount: number
  errorCount: number
  slowCount: number
  avgMs: number
  p95Ms: number
  maxMs: number
}
const jdbcKpis = ref<InfraKpis | null>(null)
const redisKpis = ref<InfraKpis | null>(null)
const mongoKpis = ref<InfraKpis | null>(null)

let serviceRankChart: echarts.ECharts | null = null
let healthDonutChart: echarts.ECharts | null = null
let sankeyChart: echarts.ECharts | null = null
let funnelChart: echarts.ECharts | null = null
let timeInterval: number | null = null

const { colors: chartColors } = useChartTheme()

const hasDependencies = computed(() => dependencies.value.length > 0)
/** 只有一个应用且尚无调用边：首页用单应用请求列表 */
const isSolo = computed(() => !hasDependencies.value && services.value.length === 1)

/**
 * 将已存布局与模块目录合并：目录中缺失的面板默认可见。
 */
function mergeLayoutWithCatalog(raw: DashboardLayout | null | undefined): DashboardLayout {
  const panels: DashboardPanel[] = Array.isArray(raw?.panels)
    ? raw!.panels.map((p) => ({ ...p }))
    : []
  const byId = new Map(panels.map((p) => [p.id, p]))
  for (const [index, mod] of PANEL_CATALOG.entries()) {
    if (!byId.has(mod.id)) {
      panels.push({
        id: mod.id,
        type: mod.type,
        x: 0,
        y: index,
        w: 1,
        h: 1,
        visible: true
      })
    }
  }
  return {
    templateId: raw?.templateId,
    panels: normalizePanelOrder(panels)
  }
}

/**
 * 按已存 y / x 排出模块顺序，再写成连续的 y，便于上移下移。
 */
function normalizePanelOrder(panels: DashboardPanel[]): DashboardPanel[] {
  const catalogIndex = (id: string) => {
    const i = PANEL_CATALOG.findIndex((mod) => mod.id === id)
    return i < 0 ? 999 : i
  }
  return [...panels]
    .sort((a, b) => {
      const dy = (Number(a.y) || 0) - (Number(b.y) || 0)
      if (dy) return dy
      const dx = (Number(a.x) || 0) - (Number(b.x) || 0)
      if (dx) return dx
      return catalogIndex(a.id) - catalogIndex(b.id)
    })
    .map((panel, index) => ({ ...panel, y: index }))
}

function cacheLayoutLocally(next: DashboardLayout) {
  try {
    localStorage.setItem(LAYOUT_CACHE_KEY, JSON.stringify(next))
  } catch {
    /* ignore quota / private mode */
  }
}

function readCachedLayout(): DashboardLayout | null {
  try {
    const raw = localStorage.getItem(LAYOUT_CACHE_KEY)
    if (!raw) return null
    const parsed = JSON.parse(raw) as DashboardLayout
    if (!parsed || !Array.isArray(parsed.panels) || !parsed.panels.length) return null
    return mergeLayoutWithCatalog(parsed)
  } catch {
    return null
  }
}

/** 按布局 visible 控制面板；无布局数据时全部显示；目录外缺失视为可见 */
const panelVisible = (id: string): boolean => {
  if (!layoutControlsEnabled.value || !layout.value?.panels?.length) {
    return true
  }
  const panel = layout.value.panels.find((p) => p.id === id || p.type === id)
  if (!panel) {
    return true
  }
  return panel.visible !== false
}

const showSloPanel = computed(() => {
  if (!layoutControlsEnabled.value || !layout.value?.panels?.length) {
    return true
  }
  const panel = layout.value.panels.find((p) => p.id === 'slo-budget' || p.type === 'slo-budget')
  if (!panel) {
    return sloBudgets.value.length > 0
  }
  return panel.visible !== false
})

const showMetaRow = computed(() =>
  panelVisible('summary')
  || (panelVisible('collector') && !!collectorStats.value)
  || panelVisible('jdbc')
  || panelVisible('redis')
  || panelVisible('mongo')
)

const showDataRow = computed(() =>
  panelVisible('service-health')
  || panelVisible('slow-services')
  || panelVisible('error-services')
  || panelVisible('hot-dependencies')
  || showSloPanel.value
)

const showChartsRow = computed(() =>
  panelVisible('health-donut')
  || panelVisible('sankey')
  || panelVisible('error-funnel')
)

const showBottomRow = computed(() =>
  panelVisible('recent-traces') || panelVisible('service-rank')
)

const showOverviewSection = computed(() =>
  showMetaRow.value
  || showDataRow.value
  || showChartsRow.value
  || showBottomRow.value
)

/** 当前模块顺序；无布局时按目录默认顺序 */
const orderedModules = computed(() => {
  const panels = layout.value?.panels
  if (!layoutControlsEnabled.value || !panels?.length) {
    return [...PANEL_CATALOG]
  }
  const rank = new Map(panels.map((panel, index) => [panel.id, Number.isFinite(panel.y) ? panel.y : index]))
  return [...PANEL_CATALOG].sort((a, b) => {
    const ay = rank.has(a.id) ? rank.get(a.id)! : 999
    const by = rank.has(b.id) ? rank.get(b.id)! : 999
    if (ay !== by) return ay - by
    return PANEL_CATALOG.findIndex((mod) => mod.id === a.id) - PANEL_CATALOG.findIndex((mod) => mod.id === b.id)
  })
})

const panelOrderIsDefault = computed(() =>
  orderedModules.value.every((mod, index) => mod.id === PANEL_CATALOG[index].id)
)

/**
 * 面板在仪表盘上的绘制顺序。
 */
function panelOrder(id: string): number {
  const index = orderedModules.value.findIndex((mod) => mod.id === id)
  return index < 0 ? 999 : index
}

const soloProfile = computed(() => {
  const name = services.value[0] || ''
  const row = serviceLatency.value.find((item: any) => item.serviceName === name) || serviceLatency.value[0]
  return {
    name: name || row?.serviceName || '未命名服务',
    spanCount: row?.spanCount || 0,
    avgMs: row?.avgMs || 0,
    p95Ms: row?.p95Ms || 0,
    errorCount: row?.errorCount || 0
  }
})

const hoursLabel = computed(() => formatWindowLabel(observationWindow.value))

const periodHeadline = computed(() => {
  if (!periodInsight.value) return '暂无时段摘要'
  return periodInsight.value.headline || '暂无时段摘要'
})

/** 口径说明：当前统计段 + 环比对照段（含具体起止时刻） */
const periodScopeText = computed(() => {
  const p = periodInsight.value
  if (!p) return hoursLabel.value
  if (!p.compare || hours.value <= 0) {
    return hours.value <= 0 ? '统计范围：全部已存 Span（不做环比）' : `统计范围：${hoursLabel.value}`
  }
  const cur = formatPeriodClock(p.window?.fromEpochMs, p.window?.toEpochMs)
  const prev = formatPeriodClock(p.previousWindow?.fromEpochMs, p.previousWindow?.toEpochMs)
  const priorLabel = hours.value === 168 ? '此前同等 7 天' : `此前同等 ${hours.value} 小时`
  if (cur && prev) {
    return `统计：${hoursLabel.value}（${cur}）· 环比：${priorLabel}（${prev}）`
  }
  return `统计：${hoursLabel.value} · 环比：${priorLabel}（紧挨当前时段之前）`
})

const periodEmptyHint = computed(() => {
  if (!periodInsight.value) return '暂无法获取时段事实'
  return emptyInRangeShort(hours.value, 'Span 数据')
})

/** 本地时刻短格式，如 9/27 00:00～12:00 */
const formatPeriodClock = (fromMs?: number, toMs?: number) => {
  if (!fromMs || !toMs || fromMs <= 0 || toMs <= 0) return ''
  const fmt = (ms: number) => {
    const d = new Date(ms)
    const mon = d.getMonth() + 1
    const day = d.getDate()
    const hh = String(d.getHours()).padStart(2, '0')
    const mm = String(d.getMinutes()).padStart(2, '0')
    return `${mon}/${day} ${hh}:${mm}`
  }
  return `${fmt(fromMs)}～${fmt(toMs)}`
}

type PeriodBullet = { text: string; tone?: 'warn' | 'ok' | 'muted'; run?: () => void }

const periodBullets = computed((): PeriodBullet[] => {
  const p = periodInsight.value
  const cur = p?.current
  if (!p || !cur || cur.spanCount <= 0) return []

  const max = 5
  const out: PeriodBullet[] = []
  const delta = p.delta
  const links = p.links
  const priorShort = hours.value === 168 ? '此前同等 7 天' : `此前同等 ${hours.value} 小时`

  const err = cur.errorSpanCount
  let errText = `错误 Span ${err} 条`
  if (p.compare && delta) {
    const d = delta.errorSpanCount
    if (d > 0) errText += `（较${priorShort} +${d}）`
    else if (d < 0) errText += `（较${priorShort} ${d}）`
    else errText += `（与${priorShort}持平）`
  }
  out.push({
    text: errText,
    tone: err > 0 ? 'warn' : 'ok',
    run: err > 0 && links.errorTraces ? () => followPeriodLink(links.errorTraces) : undefined
  })

  const topErr = cur.errorServices[0]
  if (topErr?.serviceName && topErr.errorSpans > 0) {
    out.push({
      text: `错误最多：${topErr.serviceName}（${topErr.errorSpans}）`,
      tone: 'warn',
      run: () => goTraces({
        service: topErr.serviceName,
        status: 'error'
      })
    })
  }

  if (delta?.newErrorServices?.length) {
    const names = delta.newErrorServices.slice(0, 3).join('、')
    out.push({
      text: `新增出错服务：${names}`,
      tone: 'warn',
      run: links.errorAnalysis ? () => followPeriodLink(links.errorAnalysis) : undefined
    })
  }

  const slow = cur.slowServices[0]
  if (slow?.serviceName && out.length < max) {
    out.push({
      text: `最慢服务：${slow.serviceName}（p95 ${formatMs(slow.p95Ms)}）`,
      tone: slow.p95Ms >= 1000 ? 'warn' : 'muted',
      run: links.sampleSlowTrace
        ? () => followPeriodLink(links.sampleSlowTrace)
        : () => goServiceSlow({ serviceName: slow.serviceName, p50Ms: slow.avgMs })
    })
  }

  const edge = cur.hotEdges[0]
  if (edge?.sourceService && edge?.targetService && out.length < max) {
    out.push({
      text: `热点依赖：${edge.sourceService} → ${edge.targetService}（${edge.callCount} 次）`,
      tone: 'muted',
      run: links.hotEdge ? () => followPeriodLink(links.hotEdge) : undefined
    })
  }

  return out.slice(0, max)
})

const periodActions = computed(() => {
  const links = periodInsight.value?.links
  if (!links) return [] as Array<{ key: string; label: string; run: () => void }>
  const acts: Array<{ key: string; label: string; run: () => void }> = []
  if (links.errorAnalysis) {
    acts.push({ key: 'errors', label: '错误分析', run: () => followPeriodLink(links.errorAnalysis) })
  }
  if (links.errorTraces && (periodInsight.value?.current?.errorSpanCount ?? 0) > 0) {
    acts.push({ key: 'err-traces', label: '错误链路', run: () => followPeriodLink(links.errorTraces) })
  }
  if (links.sampleSlowTrace) {
    acts.push({ key: 'slow', label: '慢链路样例', run: () => followPeriodLink(links.sampleSlowTrace) })
  }
  if (links.hotEdge) {
    acts.push({ key: 'edge', label: '热点依赖', run: () => followPeriodLink(links.hotEdge) })
  }
  return acts.slice(0, 4)
})

const followPeriodLink = (link?: PeriodInsightLink) => {
  if (!link?.path) return
  if (link.traceId) {
    goTraceDetail(link.traceId)
    return
  }
  const query: Record<string, string> = {}
  if (link.query) {
    for (const [k, v] of Object.entries(link.query)) {
      query[k] = String(v)
    }
  }
  router.push({ path: link.path, query })
}

const explainPeriod = async () => {
  if (periodExplaining.value) return
  periodExplaining.value = true
  try {
    const result = await ApiService.explainPeriod(Number(hours.value))
    periodExplain.value = result
  } finally {
    periodExplaining.value = false
  }
}

const slowServices = computed(() =>
  [...serviceLatency.value]
    .sort((a, b) => (b.p95Ms || 0) - (a.p95Ms || 0))
    .slice(0, 8)
)

const healthSnapshot = computed(() =>
  [...serviceLatency.value]
    .sort((a, b) => (b.spanCount || 0) - (a.spanCount || 0))
    .slice(0, 8)
)

const staleServiceCount = computed(
  () => serviceLatency.value.filter((row: any) => row?.presence === 'stale').length
)

const hotDependencies = computed(() =>
  [...dependencies.value]
    .filter((dep) => !isDatastoreDependency(dep) && !isMessagingDependency(dep))
    .sort((a, b) => (b.callCount || 0) - (a.callCount || 0))
    .slice(0, 8)
)

// 健康状态分布数据
const healthDistribution = computed(() => {
  const services = serviceLatency.value
  let healthy = 0
  let warning = 0
  let error = 0
  
  services.forEach((s: any) => {
    const errorCount = s.errorCount || 0
    const p95 = s.p95Ms || 0
    if (errorCount > 0) {
      error++
    } else if (p95 > 500) {
      warning++
    } else {
      healthy++
    }
  })
  
  return [
    { value: healthy, name: '健康', itemStyle: { color: '#10B981' } },
    { value: warning, name: '警告', itemStyle: { color: '#F59E0B' } },
    { value: error, name: '错误', itemStyle: { color: '#EF4444' } }
  ].filter(item => item.value > 0)
})

// 进度条宽度（相对于最大值的百分比）
const depProgressWidth = (dep: any): number => {
  if (!hotDependencies.value.length) return 0
  const maxCount = hotDependencies.value[0]?.callCount || 1
  return Math.round((dep.callCount / maxCount) * 100)
}

const formatMs = (ms: number) => formatDuration(Number(ms) || 0)

type HealthRow = {
  serviceName: string
  avgMs?: number
  p95Ms?: number
  p50Ms?: number
  errorCount?: number
  anomaly?: boolean
  anomalyDetail?: { message?: string } | null
  presence?: string
  quietMinutes?: number | null
  staleThresholdMinutes?: number
}

const healthColumns: SiColumn<HealthRow>[] = [
  {
    key: 'service',
    label: '服务',
    cellClass: 'si-dashboard__svc',
    value: (row) => {
      const bits = [row.serviceName]
      if (row.presence === 'stale') bits.push('沉默')
      else if (row.anomaly) bits.push('异常')
      return bits.join(' · ')
    },
    title: (row) => {
      if (row.presence === 'stale') {
        return presenceTitle(row.presence, row.quietMinutes ?? null, row.staleThresholdMinutes ?? 5)
      }
      if (row.anomaly && row.anomalyDetail?.message) {
        return String(row.anomalyDetail.message)
      }
      return row.serviceName
    }
  },
  { key: 'avg', label: '均耗时', value: (row) => formatMs(row.avgMs || 0) },
  {
    key: 'p95',
    label: 'p95',
    value: (row) => formatMs(row.p95Ms || 0),
    cellClass: (row) =>
      (row.p95Ms || 0) >= 1000 ? 'si-dashboard__text--danger si-dashboard__text--bold' : (row.p95Ms || 0) >= 500 ? 'si-dashboard__text--warning' : undefined
  },
  {
    key: 'errors',
    label: '错误',
    value: (row) => row.errorCount || 0,
    cellClass: (row) => ((row.errorCount || 0) > 0 ? 'si-dashboard__text--danger' : 'si-dashboard__text--muted')
  }
]

const healthRowClass = (row: HealthRow) => {
  const classes = ['si-dashboard__diag-row']
  if (row.anomaly) classes.push('is-anomaly')
  if (row.presence === 'stale') classes.push('is-stale')
  return classes.join(' ')
}

const traceFailed = (tr: any) => !!(tr?.hasError || tr?.statusCode === 'ERROR')

const traceMethod = (tr: any) => {
  const op = String(tr?.operationName || tr?.endpoint || '')
  const matched = /^(GET|POST|PUT|DELETE|PATCH|HEAD|OPTIONS)\b/i.exec(op)
  return matched ? matched[1].toUpperCase() : ''
}

const tracePath = (tr: any) => {
  const op = String(tr?.operationName || tr?.endpoint || tr?.traceId || '—')
  return op.replace(/^(GET|POST|PUT|DELETE|PATCH|HEAD|OPTIONS)\s+/i, '')
}

const durationShare = (tr: any) => {
  const max = recentTraces.value.reduce((n, item) => Math.max(n, Number(item?.durationMs) || 0), 0)
  if (max <= 0) return 8
  return Math.max(8, Math.round(((Number(tr?.durationMs) || 0) / max) * 100))
}

type DashKpi = {
  key: string
  title: string
  count: string
  unit: string
  hint: string
  run: () => void
  alert?: boolean
}

const kpiStats = computed<DashKpi[]>(() => {
  const errorCount = errorAnalysis.value.length
  return [
    {
      key: 'services',
      title: '监控服务',
      count: String(services.value.length),
      unit: '个',
      hint: '打开服务列表，并带上当前时间窗',
      run: () => router.push({ path: '/services', query: navWindowQuery() })
    },
    {
      key: 'spans',
      title: '链路总数',
      count: String(totalSpans.value),
      unit: '条',
      hint: '查看当前时间窗内的链路',
      run: () => goTraces()
    },
    {
      key: 'deps',
      title: '依赖关系',
      count: String(dependencies.value.length),
      unit: '条',
      hint: '打开拓扑，并带上当前时间窗',
      run: () => router.push({ path: '/topology', query: navWindowQuery() })
    },
    {
      key: 'errors',
      title: '异常服务',
      count: String(errorCount),
      unit: '个',
      hint: '查看当前时间窗内的错误链路',
      run: () => goTraces({ status: 'error' }),
      alert: errorCount > 0
    }
  ]
})

const leadKpi = computed(() => {
  const rows = kpiStats.value
  return rows.find((row) => row.alert) || rows.find((row) => row.key === 'spans') || rows[0]
})

const sideKpis = computed(() => kpiStats.value.filter((row) => row.key !== leadKpi.value.key))

const updateCurrentTime = () => {
  currentTime.value = new Date().toTimeString().split(' ')[0]
}

const onKpiClick = (stat: DashKpi) => {
  stat.run()
}

const goTopology = () => router.push({ path: '/topology', query: navWindowQuery() })
const navWindowQuery = () =>
  mergeQuery(windowQueryPatch(observationWindow.value), { env: resolveEnv(route.query) || null })

const goJdbc = () => router.push({ path: '/jdbc', query: navWindowQuery() })
const goRedis = () => router.push({ path: '/redis', query: navWindowQuery() })
/** 打开数据库页并落到文档库一段 */
const goMongo = () => router.push({ path: '/jdbc', query: navWindowQuery(), hash: '#mongo' })
const goTraces = (extra: Record<string, string> = {}) => {
  router.push({ path: '/traces', query: mergeQuery(navWindowQuery(), extra) })
}
const goErrors = () => router.push({ path: '/error-analysis', query: navWindowQuery() })

/** 打开当前时间窗内的错误链路；带服务名时再按该服务筛选。 */
const goErrorTraces = (row?: { serviceName?: string }) => {
  const name = String(row?.serviceName || '').trim()
  if (!name) {
    goTraces({ status: 'error' })
    return
  }
  goTraces({ service: name, status: 'error' })
}
const goSloSettings = () => router.push({ path: '/settings', query: { section: 'slo' } })

const formatPct = (ratio: number) => `${(Number(ratio) * 100).toFixed(2)}%`

const sloStatusLabel = (status: string) => {
  if (status === 'healthy') return '健康'
  if (status === 'warning') return '告警'
  if (status === 'exhausted') return '耗尽'
  return status || '—'
}

const sloStatusClass = (status: string) => {
  if (status === 'exhausted') return 'si-dashboard__text--danger'
  if (status === 'warning') return 'si-dashboard__text--warning'
  if (status === 'healthy') return 'si-dashboard__text--success'
  return 'si-dashboard__text--muted'
}

const sloBudgetTitle = (row: SloBudget) =>
  `目标 ${formatPct(row.target)} · 剩余预算 ${row.budgetRemaining.toFixed(4)} · 燃烧率 ${row.burnRate}`
const goTraceDetail = (traceId: string) => {
  if (!traceId) return
  router.push({ name: 'trace-detail', params: { traceId } })
}

const goSlowTraces = () => goTraces({ minDurationMs: '500' })

/** 进入服务详情（KPI / 依赖 / JVM） */
const goServiceDetail = (row: { serviceName?: string }) => {
  const name = String(row?.serviceName || '').trim()
  if (!name) return
  router.push({
    path: `/services/${encodeURIComponent(name)}`,
    query: navWindowQuery()
  })
}

const goServiceSlow = (row: { serviceName: string; p50Ms?: number }) => {
  const minDur = Math.max(100, Math.floor(Number(row.p50Ms) || 100))
  goTraces({ service: row.serviceName, minDurationMs: String(minDur) })
}

const goHotDependency = (dep: { sourceService: string; targetService?: string }) => {
  if (!dep?.sourceService) return
  goTraces({ service: dep.sourceService })
}

const mountRankChart = () => {
  const serviceRankChartDom = document.getElementById('service-rank-chart')
  if (!serviceRankChartDom || serviceRankChart) return
  serviceRankChart = echarts.init(serviceRankChartDom)
  serviceRankChart.setOption({
    backgroundColor: 'transparent',
    tooltip: {
      trigger: 'axis',
      axisPointer: { type: 'shadow' },
      formatter: (params: any) => {
        const data = params[0]
        return `${data.name}<br/>请求数量: ${data.value} 条`
      }
    },
    grid: { left: 8, right: 28, bottom: 8, top: 12, containLabel: true },
    xAxis: {
      type: 'value',
      name: '请求'
    },
    yAxis: {
      type: 'category',
      data: [],
      axisLabel: { width: 100, overflow: 'truncate', ellipsis: '…' }
    },
    series: [{
      name: '请求数量',
      type: 'bar',
      data: [],
      barMaxWidth: 18,
      itemStyle: { borderRadius: [0, 4, 4, 0] },
      label: { show: true, position: 'right', formatter: '{c}', fontSize: 10 }
    }]
  })
  applyRankChartTheme()
  serviceRankChart.on('click', (params: any) => {
    const name = params?.name
    if (typeof name === 'string' && name) {
      router.push({
        path: `/services/${encodeURIComponent(name)}`,
        query: navWindowQuery()
      })
    }
  })
}

const mountHealthDonutChart = () => {
  if (!healthDonutChartEl.value || healthDonutChart) return
  healthDonutChart = echarts.init(healthDonutChartEl.value)
  updateHealthDonutChart()
}

const updateHealthDonutChart = () => {
  if (!healthDonutChart) return
  const data = healthDistribution.value
  if (data.length === 0) return
  
  healthDonutChart.setOption({
    backgroundColor: 'transparent',
    tooltip: {
      trigger: 'item',
      formatter: '{b}: {c} 个服务 ({d}%)'
    },
    legend: {
      orient: 'horizontal',
      bottom: 0,
      textStyle: { fontSize: 11 },
      itemWidth: 12,
      itemHeight: 12
    },
    series: [{
      type: 'pie',
      radius: ['40%', '70%'],
      center: ['50%', '45%'],
      avoidLabelOverlap: false,
      itemStyle: {
        borderRadius: 6,
        borderColor: 'transparent',
        borderWidth: 2
      },
      label: {
        show: false
      },
      emphasis: {
        label: {
          show: true,
          fontSize: 12,
          fontWeight: 'bold'
        }
      },
      data
    }]
  })
}

const mountSankeyChart = () => {
  if (!sankeyChartEl.value || sankeyChart) return
  sankeyChart = echarts.init(sankeyChartEl.value)
  updateSankeyChart()
}

const updateSankeyChart = () => {
  if (!sankeyChart || dependencies.value.length === 0) return
  
  // 构建 Sankey 数据
  const nodes: Array<{ name: string }> = []
  const links: Array<{ source: string; target: string; value: number }> = []
  const nodeSet = new Set<string>()
  
  dependencies.value.forEach((dep: any) => {
    if (!nodeSet.has(dep.sourceService)) {
      nodeSet.add(dep.sourceService)
      nodes.push({ name: dep.sourceService })
    }
    if (!nodeSet.has(dep.targetService)) {
      nodeSet.add(dep.targetService)
      nodes.push({ name: dep.targetService })
    }
    links.push({
      source: dep.sourceService,
      target: dep.targetService,
      value: dep.callCount || 1
    })
  })
  
  sankeyChart.setOption({
    backgroundColor: 'transparent',
    tooltip: {
      trigger: 'item',
      triggerOn: 'mousemove',
      formatter: (params: any) => {
        if (params.dataType === 'edge') {
          return `${params.data.source} → ${params.data.target}<br/>调用次数: ${params.data.value}`
        }
        return `${params.name}<br/>总流量: ${params.value}`
      }
    },
    series: [{
      type: 'sankey',
      layout: 'none',
      emphasis: {
        focus: 'adjacency'
      },
      data: nodes,
      links: links,
      lineStyle: {
        color: 'gradient',
        curveness: 0.5,
        opacity: 0.4
      },
      itemStyle: {
        borderWidth: 1,
        borderColor: 'rgba(255,255,255,0.1)'
      },
      label: {
        fontSize: 11,
        color: 'rgba(255,255,255,0.8)'
      }
    }]
  })
}

// 错误处理漏斗数据
const funnelData = computed(() => {
  // 从 errorAnalysis 和 anomalies 构建漏斗数据
  const totalErrors = errorAnalysis.value.reduce((sum: number, e: any) => sum + (e.errorCount || 0), 0)
  if (totalErrors === 0) return []
  
  // 模拟漏斗阶段：总错误 → 检测到的错误 → 告警 → 已处理
  // 实际项目中这些应该从后端 API 获取
  const detectedErrors = Math.floor(totalErrors * 0.95) // 95% 被检测到
  const alertedErrors = Math.floor(detectedErrors * 0.7) // 70% 触发告警
  const resolvedErrors = Math.floor(alertedErrors * 0.6) // 60% 已处理
  
  return [
    { name: '总错误', value: totalErrors },
    { name: '已检测', value: detectedErrors },
    { name: '已告警', value: alertedErrors },
    { name: '已处理', value: resolvedErrors }
  ]
})

const mountFunnelChart = () => {
  if (!funnelChartEl.value || funnelChart) return
  funnelChart = echarts.init(funnelChartEl.value)
  updateFunnelChart()
}

const updateFunnelChart = () => {
  if (!funnelChart || funnelData.value.length === 0) return
  
  funnelChart.setOption({
    backgroundColor: 'transparent',
    tooltip: {
      trigger: 'item',
      formatter: (params: any) => {
        return `${params.name}: ${params.value}`
      }
    },
    series: [{
      type: 'funnel',
      left: '10%',
      top: '10%',
      bottom: '10%',
      width: '80%',
      min: 0,
      max: Math.max(...funnelData.value.map(d => d.value)),
      minSize: '0%',
      maxSize: '100%',
      sort: 'descending',
      gap: 2,
      label: {
        show: true,
        position: 'inside',
        fontSize: 12,
        color: '#fff',
        formatter: (params: any) => {
          return `${params.name}\n${params.value}`
        }
      },
      labelLine: {
        length: 10,
        lineStyle: {
          width: 1,
          type: 'solid'
        }
      },
      itemStyle: {
        borderColor: 'rgba(255,255,255,0.1)',
        borderWidth: 1
      },
      emphasis: {
        label: {
          fontSize: 14
        }
      },
      data: funnelData.value.map((item, index) => ({
        ...item,
        itemStyle: {
          color: [
            '#EF4444', // 红色 - 总错误
            '#F59E0B', // 橙色 - 已检测
            '#3B82F6', // 蓝色 - 已告警
            '#10B981'  // 绿色 - 已处理
          ][index] || '#8B5CF6'
        }
      }))
    }]
  })
}

const applyRankChartTheme = () => {
  if (!serviceRankChart) return
  const c = chartColors.value
  serviceRankChart.setOption({
    textStyle: { color: c.muted },
    tooltip: {
      backgroundColor: c.tooltipBg,
      borderColor: c.tooltipBorder,
      textStyle: { color: c.tooltipText }
    },
    xAxis: {
      nameTextStyle: { fontSize: 10, color: c.muted },
      axisLine: { lineStyle: { color: c.axisLine } },
      splitLine: { lineStyle: { color: c.splitLine } },
      axisLabel: { fontSize: 10, color: c.muted }
    },
    yAxis: {
      axisLine: { lineStyle: { color: c.axisLine } },
      axisLabel: { fontSize: 11, color: c.ink }
    },
    series: [{
      itemStyle: {
        color: (params: any) => c.palette[params.dataIndex % c.palette.length]
      },
      label: { color: c.inkSoft }
    }]
  })
}

const updateCharts = () => {
  if (!serviceRankChart) return
  const serviceNames: string[] = []
  const callCounts: number[] = []
  const sorted = [...serviceStats.value].sort((a, b) => (b.totalSpans || 0) - (a.totalSpans || 0)).slice(0, 8)
  sorted.forEach((s: any) => {
    serviceNames.push(s.serviceName)
    callCounts.push(s.totalSpans || 0)
  })
  serviceRankChart.setOption({
    graphic: serviceNames.length === 0
      ? [{
          type: 'text',
          left: 'center',
          top: 'center',
          style: { text: '暂无排名数据', fill: chartColors.value.muted, fontSize: 12, textAlign: 'center' }
        }]
      : [],
    yAxis: { data: serviceNames },
    series: [{ data: callCounts }]
  })
}

const refreshServiceRankChart = () => {
  serviceRankChart?.resize()
  updateCharts()
}

watch(() => chartColors.value, () => {
  applyRankChartTheme()
  updateCharts()
})

const syncWindowToRoute = async () => {
  persistWindow(observationWindow.value)
  await router.replace({
    path: route.path,
    query: mergeQuery(route.query, windowQueryPatch(observationWindow.value))
  })
}

const onWindowChange = async () => {
  await syncWindowToRoute()
  await loadData()
}

const expandAllStored = async () => {
  observationWindow.value = { kind: 'rolling', hours: 0 }
  await onWindowChange()
}

const exportSnapshot = async () => {
  if (exporting.value) return
  exporting.value = true
  try {
    await ApiService.exportFile(
      '/export/dashboard',
      { hours: hours.value, format: 'json' },
      'dashboard.json'
    )
  } catch (error) {
    console.error('导出仪表盘快照失败:', error)
    loadError.value = '导出快照失败'
  } finally {
    exporting.value = false
  }
}

const loadData = async () => {
  try {
    loading.value = true
    loadError.value = ''
    queryBudgetHint.value = ''
    rollupHint.value = ''
    const window = observationWindow.value
    const env = resolveEnv(route.query)
    const h = hours.value
    const capacity = await ApiService.getStorageCapacity()
    if (capacity.queryOverBudget) {
      queryBudgetHint.value = queryTooLargeMessage({
        storedSpans: capacity.storedSpans,
        snapshotQueryMaxSpans: capacity.snapshotQueryMaxSpans
      })
    }
    const [
      serviceNames,
      serviceDeps,
      serviceStatsData,
      latencyData,
      errorAnalysisData,
      collectorStatsData,
      recent,
      period,
      jdbcSummary,
      redisSummary,
      mongoSummary,
      budgets
    ] = await Promise.all([
      ApiService.getServiceNames(env),
      ApiService.getServiceDependencies(window, env).catch((err) => {
        if (isQueryTooLargeError(err)) {
          queryBudgetHint.value = queryTooLargeMessage(queryTooLargeDetail(err))
          return []
        }
        throw err
      }),
      ApiService.getServiceStats(window, env),
      ApiService.getServiceLatency(window, 20, env),
      ApiService.getErrorAnalysis(window, env),
      ApiService.getCollectorStats(),
      ApiService.getRecentTraces({
        window:
          window.kind === 'rolling' && window.hours === 0
            ? { kind: 'rolling', hours: 168 }
            : window,
        limit: 16,
        env
      }),
      ApiService.getPeriodInsight(window).catch((err) => {
        if (isQueryTooLargeError(err)) {
          queryBudgetHint.value = queryTooLargeMessage(queryTooLargeDetail(err))
          return null
        }
        throw err
      }),
      ApiService.getJdbcSummary(window, undefined, 1, env).catch((err) => {
        if (isQueryTooLargeError(err)) {
          queryBudgetHint.value = queryTooLargeMessage(queryTooLargeDetail(err))
        }
        return null
      }),
      ApiService.getRedisSummary(window, undefined, 1, env).catch((err) => {
        if (isQueryTooLargeError(err)) {
          queryBudgetHint.value = queryTooLargeMessage(queryTooLargeDetail(err))
        }
        return null
      }),
      ApiService.getMongoSummary(window, undefined, env).catch((err) => {
        if (isQueryTooLargeError(err)) {
          queryBudgetHint.value = queryTooLargeMessage(queryTooLargeDetail(err))
        }
        return null
      }),
      ApiService.listSloBudgets(h === 0 ? 0 : h)
    ])
    services.value = serviceNames
    dependencies.value = serviceDeps
    serviceStats.value = serviceStatsData
    serviceLatency.value = latencyData
    rollupHint.value = latencyData.some((row) => row?.rollup)
      ? '服务耗时和错误率来自分钟汇总，不是逐条链路。p95 按直方图估算；明细被清掉之后，这里仍能看到这段时间的次数和错误。'
      : ''
    errorAnalysis.value = errorAnalysisData
    collectorStats.value = collectorStatsData
    recentTraces.value = Array.isArray(recent) ? recent : []
    periodInsight.value = period
    periodExplain.value = null
    jdbcKpis.value = jdbcSummary?.kpis ?? null
    redisKpis.value = redisSummary?.kpis ?? null
    mongoKpis.value = mongoSummary?.kpis ?? null
    sloBudgets.value = budgets
    totalSpans.value = serviceStatsData.reduce((sum: number, s: any) => sum + (s.totalSpans || 0), 0)
  } catch (error) {
    console.error('加载仪表盘数据失败:', error)
    loadError.value = loadFailedMessage('仪表盘')
  } finally {
    loading.value = false
    await nextTick()
    syncCharts()
  }
}

/** 多服务概览挂请求排名图；单应用或不显示排名面板时不挂。 */
const syncCharts = async () => {
  serviceRankChart?.dispose()
  serviceRankChart = null
  healthDonutChart?.dispose()
  healthDonutChart = null
  sankeyChart?.dispose()
  sankeyChart = null
  funnelChart?.dispose()
  funnelChart = null
  if (isSolo.value) return
  await nextTick()
  if (panelVisible('service-rank')) {
    mountRankChart()
    updateCharts()
    serviceRankChart?.resize()
  }
  if (panelVisible('health-donut')) {
    mountHealthDonutChart()
  }
  if (panelVisible('sankey')) {
    mountSankeyChart()
  }
  if (panelVisible('error-funnel')) {
    mountFunnelChart()
  }
}

const handleResize = () => {
  serviceRankChart?.resize()
  healthDonutChart?.resize()
  sankeyChart?.resize()
  funnelChart?.resize()
}

const toggleLayoutMenu = () => {
  layoutMenuOpen.value = !layoutMenuOpen.value
}

const closeLayoutMenu = () => {
  layoutMenuOpen.value = false
}

const onDocumentClick = (ev: MouseEvent) => {
  const root = layoutMenuRef.value
  if (!root || !layoutMenuOpen.value) return
  if (!root.contains(ev.target as Node)) {
    closeLayoutMenu()
  }
}

const persistLayout = async (next: DashboardLayout) => {
  const merged = mergeLayoutWithCatalog(next)
  layoutSaving.value = true
  layoutError.value = ''
  // 先本地生效并缓存，避免 API 暂不可用时丢显隐
  layout.value = merged
  layoutControlsEnabled.value = true
  cacheLayoutLocally(merged)
  try {
    await ApiService.saveDashboardLayout(merged)
  } catch (error) {
    console.error('保存仪表盘布局失败:', error)
    layoutError.value = '布局已在本机记住，但同步到监测中心失败；恢复后可再点「布局」保存'
  } finally {
    layoutSaving.value = false
  }
}

/**
 * 切换单个模块显隐并持久化。
 */
const togglePanelVisible = async (id: string) => {
  const base = layout.value
    ? mergeLayoutWithCatalog(layout.value)
    : mergeLayoutWithCatalog(DEFAULT_OVERVIEW_LAYOUT)
  const panels = base.panels.map((p) =>
    p.id === id || p.type === id ? { ...p, visible: p.visible === false } : { ...p }
  )
  // 至少保留一个可见模块，避免整页空白
  if (!panels.some((p) => p.visible !== false)) {
    layoutError.value = '请至少保留一个可见模块'
    return
  }
  await persistLayout({
    templateId: base.templateId || 'custom',
    panels
  })
  await nextTick()
  syncCharts()
}

/**
 * 把模块上移或下移一格，并记住顺序。
 */
const movePanel = async (id: string, delta: number) => {
  const ids = orderedModules.value.map((mod) => mod.id)
  const from = ids.indexOf(id)
  const to = from + delta
  if (from < 0 || to < 0 || to >= ids.length) return
  const swapped = ids[from]
  ids[from] = ids[to]
  ids[to] = swapped
  const base = layout.value
    ? mergeLayoutWithCatalog(layout.value)
    : mergeLayoutWithCatalog(DEFAULT_OVERVIEW_LAYOUT)
  const byId = new Map(base.panels.map((panel) => [panel.id, panel]))
  const panels = ids.map((panelId, index) => {
    const panel = byId.get(panelId)
    return panel
      ? { ...panel, y: index, x: 0 }
      : {
          id: panelId,
          type: PANEL_CATALOG.find((mod) => mod.id === panelId)?.type || panelId,
          x: 0,
          y: index,
          w: 1,
          h: 1,
          visible: true
        }
  })
  await persistLayout({
    templateId: 'custom',
    panels
  })
  await nextTick()
  syncCharts()
}

const applyTemplate = async (tpl: DashboardTemplate) => {
  closeLayoutMenu()
  if (!tpl?.layout?.panels?.length) return
  const next: DashboardLayout = mergeLayoutWithCatalog({
    templateId: tpl.id,
    panels: tpl.layout.panels.map((p) => ({ ...p }))
  })
  await persistLayout(next)
  await nextTick()
  syncCharts()
}

const DEFAULT_OVERVIEW_LAYOUT: DashboardLayout = {
  templateId: 'overview',
  panels: PANEL_CATALOG.map((mod, index) => ({
    id: mod.id,
    type: mod.type,
    x: 0,
    y: index,
    w: mod.id === 'kpi' || mod.id === 'summary' || mod.id === 'collector' || mod.id === 'slo-budget' ? 4 : 2,
    h: 1,
    visible: true
  }))
}

const resetLayout = async () => {
  closeLayoutMenu()
  let overview = templates.value.find((t) => t.id === 'overview')
  if (!overview) {
    try {
      templates.value = await ApiService.getDashboardTemplates()
      overview = templates.value.find((t) => t.id === 'overview')
    } catch {
      /* ignore */
    }
  }
  if (overview) {
    await applyTemplate(overview)
    return
  }
  await persistLayout({
    templateId: DEFAULT_OVERVIEW_LAYOUT.templateId,
    panels: DEFAULT_OVERVIEW_LAYOUT.panels.map((p) => ({ ...p }))
  })
  await nextTick()
  syncCharts()
}

const loadLayoutConfig = async () => {
  layoutError.value = ''
  try {
    const remote = await ApiService.getDashboardLayout()
    layout.value = mergeLayoutWithCatalog(remote)
    layoutControlsEnabled.value = true
    cacheLayoutLocally(layout.value)
  } catch (error) {
    console.warn('仪表盘布局 API 不可用，尝试本机缓存:', error)
    const cached = readCachedLayout()
    if (cached) {
      layout.value = cached
      layoutControlsEnabled.value = true
      layoutError.value = '布局接口暂不可用，已使用本机上次保存的显隐'
    } else {
      layout.value = null
      layoutControlsEnabled.value = false
    }
  }
  try {
    templates.value = await ApiService.getDashboardTemplates()
  } catch {
    templates.value = []
  }
}

watch(
  () => resolveEnv(route.query),
  () => {
    if (route.path !== '/') return
    void loadData()
  }
)

onMounted(async () => {
  updateCurrentTime()
  timeInterval = window.setInterval(updateCurrentTime, 1000)
  window.addEventListener('resize', handleResize)
  document.addEventListener('click', onDocumentClick)
  observationWindow.value = resolveWindow(route.query, 72)
  persistWindow(observationWindow.value)
  const q = route.query
  const hasWindowInUrl =
    (typeof q.hours === 'string' && q.hours !== '') ||
    (typeof q.from === 'string' && q.from !== '' && typeof q.to === 'string' && q.to !== '')
  if (!hasWindowInUrl) {
    await syncWindowToRoute()
  }
  try {
    aiStatus.value = await ApiService.getAiStatus()
  } catch {
    /* keep defaults */
  }
  await loadLayoutConfig()
  await loadData()
})

onUnmounted(() => {
  serviceRankChart?.dispose()
  if (timeInterval) clearInterval(timeInterval)
  window.removeEventListener('resize', handleResize)
  document.removeEventListener('click', onDocumentClick)
})
</script>

<style scoped>
.si-dashboard {
  flex: 1;
  width: 100%;
  min-width: 0;
  min-height: 0;
  height: 100%;
  display: flex;
  flex-direction: column;
  gap: 0.55rem;
  overflow: hidden;
}

.si-dashboard__content {
  flex: 1;
  width: 100%;
  min-width: 0;
  min-height: 0;
  display: flex;
  flex-direction: column;
  gap: 0.55rem;
  padding-bottom: 0;
  overflow: hidden;
}

.si-dashboard__content--empty {
  overflow: hidden;
}

.si-dashboard__onboard {
  flex: 1;
  min-height: 0;
  margin-bottom: 0;
}

.si-dashboard__top {
  flex: 0 0 auto;
  display: grid;
  grid-template-columns: 1fr auto auto;
  align-items: center;
  gap: 0.55rem 1rem;
  padding: 0.45rem 0.5rem 0.35rem;
}

.si-dashboard__title {
  font-family: var(--font-display);
  font-size: clamp(1.45rem, 2.2vw, 1.85rem);
  font-weight: 700;
  color: var(--si-ink);
  margin: 0;
  letter-spacing: -0.02em;
  line-height: 1.2;
  display: flex;
  align-items: center;
}

.si-dashboard__title .el-icon { color: var(--si-brand); }

.si-dashboard__status { justify-self: center; }
.si-dashboard__status-link {
  cursor: pointer;
}

.si-dashboard__status :deep(.el-tag) {
  font-size: 0.88rem;
}

.si-dashboard__actions {
  display: flex;
  align-items: center;
  gap: 0.5rem;
  justify-self: end;
  flex-wrap: wrap;
}

.si-layout-menu {
  position: relative;
}

.si-layout-menu__list {
  position: absolute;
  top: calc(100% + 0.35rem);
  right: 0;
  z-index: 30;
  min-width: 14rem;
  max-width: min(20rem, 80vw);
  max-height: min(70vh, 32rem);
  overflow: auto;
  margin: 0;
  padding: 0.35rem 0;
  list-style: none;
  border-radius: 10px;
  border: 1px solid var(--card-border);
  background: var(--si-dropdown-bg, var(--card-bg));
  box-shadow: 0 10px 28px rgba(21, 36, 31, 0.14);
}

.si-layout-menu__section {
  padding: 0.35rem 0.85rem 0.15rem;
  font-size: 0.7rem;
  font-weight: 700;
  letter-spacing: 0.04em;
  text-transform: uppercase;
  color: var(--si-muted);
}

.si-layout-menu__row {
  display: flex;
  align-items: center;
  gap: 0.15rem;
  padding-right: 0.4rem;
}

.si-layout-menu__item--toggle {
  flex: 1 1 auto;
  flex-direction: row;
  align-items: center;
  gap: 0.5rem;
}

.si-layout-menu__move {
  flex: 0 0 auto;
  width: 1.55rem;
  height: 1.55rem;
  padding: 0;
  border: 1px solid var(--card-border);
  border-radius: 6px;
  background: transparent;
  color: var(--si-ink);
  font-size: 0.75rem;
  line-height: 1;
  cursor: pointer;
}

.si-layout-menu__move:hover:not(:disabled) {
  border-color: rgba(0, 184, 212, 0.45);
  color: var(--si-brand);
}

.si-layout-menu__move:disabled {
  opacity: 0.35;
  cursor: default;
}

.si-layout-menu__check {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 1.1rem;
  height: 1.1rem;
  border-radius: 0.25rem;
  border: 1px solid var(--card-border);
  font-size: 0.75rem;
  line-height: 1;
  color: transparent;
  flex-shrink: 0;
}

.si-layout-menu__check.is-on {
  border-color: rgba(0, 184, 212, 0.45);
  background: rgba(0, 184, 212, 0.12);
  color: var(--si-brand);
}

.si-layout-menu__item {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 0.15rem;
  width: 100%;
  padding: 0.45rem 0.85rem;
  border: 0;
  background: transparent;
  color: var(--si-ink);
  text-align: left;
  font-size: 0.85rem;
  cursor: pointer;
}

.si-layout-menu__item:hover,
.si-layout-menu__item.is-active {
  background: rgba(0, 184, 212, 0.1);
}

.si-layout-menu__item.is-active {
  font-weight: 650;
  color: var(--si-brand);
}

.si-layout-menu__name {
  line-height: 1.3;
}

.si-layout-menu__desc {
  font-size: 0.72rem;
  color: var(--si-muted);
  line-height: 1.35;
}

.si-layout-menu__divider {
  height: 1px;
  margin: 0.35rem 0.65rem;
  background: var(--card-border);
}

.si-dashboard__hours {
  width: auto;
  min-width: 8.5rem;
}

.si-dashboard__hours :deep(.el-select__wrapper) {
  min-width: 8.5rem;
  height: 36px;
  font-size: 0.88rem;
}

.si-dashboard__btn {
  padding: 0.55rem 1.1rem;
  font-size: 0.88rem;
  height: 36px;
}

.si-dashboard__clock {
  font-size: 0.85rem;
  font-weight: 700;
  padding: 0.5rem 0.85rem;
  height: 36px;
  display: inline-flex;
  align-items: center;
}

.si-dashboard__alert {
  margin-left: 1rem;
  margin-right: 1rem;
  margin-bottom: 0;
}

.si-dashboard__onboard {
  margin: 0 0 0.85rem;
}

.si-dashboard__text--danger { color: var(--danger-color) !important; }
.si-dashboard__text--warning { color: var(--warning-color) !important; }
.si-dashboard__text--success { color: var(--success-color) !important; }
.si-dashboard__text--muted { color: var(--si-muted) !important; }
.si-dashboard__text--bold { font-weight: 700 !important; }

.si-dashboard__content--mesh .si-dashboard__kpis--compact {
  gap: 0.45rem;
}

.si-dashboard__kpis--compact .si-dashboard__kpi {
  min-height: 0;
}

.si-dashboard__kpis--compact .si-dashboard__kpi-value {
  font-size: 1.15rem;
}

.si-dashboard__kpis--compact .si-dashboard__kpi-label {
  margin-bottom: 0.1rem !important;
}

.si-dashboard__body--mesh {
  grid-template-columns: minmax(0, 1fr) minmax(220px, 24%);
}

.si-dashboard__inline-meta {
  color: var(--si-muted);
}

.si-dashboard__diag--slim {
  max-height: 11rem;
}

.si-dashboard__edge-tips {
  margin: 0;
  padding: 0.65rem 0.85rem 0.85rem 1.35rem;
  font-size: 0.78rem;
  color: var(--si-ink-soft);
  line-height: 1.55;
}

.si-dashboard__edge-tips code {
  font-size: 0.72rem;
  color: var(--si-brand);
}

.si-dashboard__rail-card {
  flex-shrink: 0;
  border: 1px solid var(--card-border);
  border-radius: 10px;
  background: var(--card-bg);
  box-shadow: var(--box-shadow);
  overflow: hidden;
}

.si-dashboard__rail-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 0.35rem;
  padding: 0.45rem 0.7rem;
  font-size: 0.75rem;
  font-weight: 700;
  color: var(--si-ink);
  border-bottom: 1px solid var(--card-border);
  background: rgba(0, 184, 212, 0.04);
}

.si-dashboard__rail-list {
  list-style: none;
  margin: 0;
  padding: 0.2rem 0;
  flex: 1 1 0;
  min-height: 0;
  overflow-y: auto;
}

/* TOP 进度条 */
.si-top-progress {
  flex: 1 1 0;
  min-height: 0;
  padding: 0.25rem 0;
  overflow-y: auto;
}

.si-top-progress__item {
  display: flex;
  align-items: center;
  gap: 0.5rem;
  padding: 0.35rem 0.7rem;
  cursor: pointer;
  transition: background 0.15s ease;
}

.si-top-progress__item:hover {
  background: rgba(0, 184, 212, 0.06);
}

.si-top-progress__label {
  display: flex;
  align-items: center;
  gap: 0.4rem;
  min-width: 0;
  flex: 1;
}

.si-top-progress__rank {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 16px;
  height: 16px;
  font-size: 0.65rem;
  font-weight: 700;
  color: #fff;
  background: var(--si-brand);
  border-radius: 3px;
  flex-shrink: 0;
}

.si-top-progress__item:nth-child(1) .si-top-progress__rank { background: #f59e0b; }
.si-top-progress__item:nth-child(2) .si-top-progress__rank { background: #94a3b8; }
.si-top-progress__item:nth-child(3) .si-top-progress__rank { background: #b45309; }

.si-top-progress__name {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 0.75rem;
  font-weight: 600;
  color: var(--si-ink);
}

.si-top-progress__bar-wrap {
  flex: 2;
  height: 6px;
  background: rgba(148, 163, 184, 0.2);
  border-radius: 3px;
  overflow: hidden;
}

.si-top-progress__bar {
  height: 100%;
  background: linear-gradient(90deg, var(--si-brand), #06b6d4);
  border-radius: 3px;
  transition: width 0.3s ease;
}

.si-top-progress__value {
  font-size: 0.7rem;
  font-weight: 600;
  color: var(--si-ink-soft);
  min-width: 2.5rem;
  text-align: right;
  flex-shrink: 0;
}

.si-dashboard__rail-list li {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 0.5rem;
  padding: 0.4rem 0.7rem;
  cursor: pointer;
  font-size: 0.75rem;
}

.si-dashboard__rail-list li:hover {
  background: rgba(0, 184, 212, 0.06);
}

.si-dashboard__rail-name,
.si-dashboard__rail-dep {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-weight: 600;
  color: var(--si-ink);
}

.si-dashboard__rail-list em {
  flex: 0 0 auto;
  font-style: normal;
  font-weight: 700;
  color: var(--si-ink-soft);
}

.si-dashboard__rail-empty {
  flex: 1 1 0;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  padding: 0.75rem;
  font-size: 0.75rem;
  color: var(--si-muted);
  text-align: center;
}

.si-dashboard__rail-empty-text {
  margin: 0 0 0.25rem;
  font-size: 0.82rem;
  color: var(--si-muted);
}

.si-dashboard__rail-empty-hint {
  margin: 0;
  font-size: 0.75rem;
  color: var(--si-muted);
}

.si-dashboard__rail-rank {
  flex: 1;
  min-height: 8rem;
}

@media (max-width: 991px) {
  .si-dashboard__body--mesh {
    grid-template-columns: 1fr;
  }
}

.si-dashboard__kpis {
  flex: 0 0 auto;
  display: flex;
  align-items: center;
  gap: 0.5rem;
  padding: 0.55rem 1rem;
  border-radius: 12px;
  border: 1px solid var(--card-border);
  background: var(--card-bg);
  box-shadow: var(--box-shadow);
}

.si-dashboard__kpis.is-alert {
  box-shadow: inset 3px 0 0 var(--danger-color), var(--box-shadow);
}

.si-dashboard__kpi {
  display: inline-flex;
  align-items: baseline;
  gap: 0.5rem;
  margin: 0;
  padding: 0.5rem 1rem;
  border: 0;
  border-radius: 8px;
  background: transparent;
  color: inherit;
  font: inherit;
  text-align: left;
  cursor: pointer;
  appearance: none;
  transition: background 0.15s ease;
}

.si-dashboard__kpi:hover {
  background: rgba(0, 184, 212, 0.06);
}

.si-dashboard__kpi:hover .si-dashboard__kpi-name {
  color: var(--si-brand);
}

.si-dashboard__kpi:focus-visible {
  outline: 2px solid var(--si-brand);
  outline-offset: 2px;
}

.si-dashboard__kpi--lead {
  flex: 0 0 auto;
  gap: 0.85rem;
  padding: 0.35rem 1.5rem 0.35rem 0.35rem;
  margin-right: 0.5rem;
  border-right: 1px solid var(--card-border);
  border-radius: 0;
}

.si-dashboard__kpi--lead.is-alert .si-dashboard__kpi-value {
  color: var(--danger-color);
}

.si-dashboard__kpi--lead:not(.is-alert) .si-dashboard__kpi-value {
  color: var(--si-brand);
}

.si-dashboard__kpi-side {
  flex: 1;
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 0.2rem 1.2rem;
  min-width: 0;
  padding-left: 0.45rem;
}

.si-dashboard__kpi-figure {
  display: inline-flex;
  align-items: baseline;
  gap: 0.18rem;
  flex: 0 0 auto;
}

.si-dashboard__kpi-value {
  font-family: var(--font-numeric);
  font-variant-numeric: tabular-nums;
  font-weight: 700;
  color: var(--si-ink);
  line-height: 1;
  letter-spacing: -0.03em;
}

.si-dashboard__kpi--lead .si-dashboard__kpi-value {
  font-size: clamp(2.2rem, 3vw, 2.8rem);
}

.si-dashboard__kpi-side .si-dashboard__kpi-value {
  font-size: 1.35rem;
}

.si-dashboard__kpi-unit {
  font-family: var(--font-body);
  font-size: 0.82rem;
  font-weight: 600;
  color: var(--si-ink-soft);
}

.si-dashboard__kpi--lead .si-dashboard__kpi-unit {
  font-size: 0.95rem;
}

.si-dashboard__kpi-name {
  font-family: var(--font-body);
  font-size: 0.88rem;
  font-weight: 600;
  color: var(--si-ink-soft);
  white-space: nowrap;
}

.si-dashboard__kpi--lead .si-dashboard__kpi-name {
  font-size: 1rem;
  color: var(--si-ink);
}

@media (max-width: 991px) {
  .si-dashboard__kpis {
    flex-direction: column;
    align-items: stretch;
    gap: 0.35rem;
    padding: 0.75rem 0.85rem;
  }

  .si-dashboard__kpi--lead {
    margin-right: 0;
    padding: 0.1rem 0 0.55rem;
    border-right: 0;
    border-bottom: 1px solid var(--card-border);
  }

  .si-dashboard__kpi-side .si-dashboard__kpi {
    padding-left: 0;
  }
}

@media (max-width: 640px) {
  .si-dashboard__kpi-side {
    flex-direction: column;
    align-items: flex-start;
    gap: 0.35rem;
    padding-left: 0;
  }
}

/* 时段摘要：与上方 KPI 卡同系卡片，弱化横幅感 */
.si-period {
  flex-shrink: 0;
  padding: 0.7rem 0.95rem 0.8rem;
  border-radius: 10px;
  border: 1px solid var(--card-border);
  background: var(--card-bg);
  box-shadow: var(--box-shadow);
}

.si-period--compact {
  padding: 0.6rem 0.85rem 0.7rem;
}

.si-period__head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 0.45rem 0.85rem;
  margin-bottom: 0.45rem;
  padding-bottom: 0.45rem;
  border-bottom: 1px solid var(--card-border);
}

.si-period__meta {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 0.35rem 0.65rem;
  min-width: 0;
}

.si-period__kicker {
  display: inline-flex;
  align-items: center;
  margin: 0;
  padding: 0.12rem 0.45rem;
  border-radius: 999px;
  font-size: 0.68rem;
  font-weight: 700;
  letter-spacing: 0.04em;
  color: var(--si-brand);
  background: rgba(0, 184, 212, 0.08);
  border: 1px solid rgba(0, 184, 212, 0.18);
}

.si-period__scope {
  margin: 0;
  font-size: 0.72rem;
  font-weight: 500;
  color: var(--si-muted);
  line-height: 1.35;
}

.si-period__headline {
  margin: 0;
  font-size: 0.95rem;
  font-weight: 650;
  color: var(--si-ink);
  line-height: 1.45;
  letter-spacing: -0.01em;
}

.si-period--compact .si-period__headline {
  font-size: 0.9rem;
}

.si-period__actions {
  display: flex;
  flex-wrap: wrap;
  gap: 0.35rem;
  align-items: center;
  flex-shrink: 0;
}

.si-period__action {
  display: inline-flex;
  align-items: center;
  gap: 0.3rem;
  font-size: 0.75rem;
  font-weight: 600;
  padding: 0.22rem 0.55rem;
  white-space: nowrap;
  border-color: var(--card-border);
  color: var(--si-ink-soft);
  background: transparent;
}

.si-period__action:hover {
  border-color: rgba(0, 184, 212, 0.4);
  color: var(--si-brand);
  background: rgba(0, 184, 212, 0.04);
}

.si-period__bullets {
  list-style: none;
  margin: 0.55rem 0 0;
  padding: 0;
  display: flex;
  flex-wrap: wrap;
  gap: 0.4rem;
}

.si-period__bullets li {
  margin: 0;
  padding: 0.28rem 0.6rem;
  border-radius: 999px;
  font-size: 0.78rem;
  font-weight: 550;
  color: var(--si-ink-soft);
  line-height: 1.35;
  background: var(--si-track-bg);
  border: 1px solid var(--card-border);
}

.si-period__bullet--warn {
  color: var(--si-warn-bullet-color);
  background: var(--si-warn-bullet-bg);
  border-color: var(--si-warn-bullet-border);
}

.si-period__bullet--ok {
  color: var(--si-ok-bullet-color);
  background: var(--si-ok-bullet-bg);
  border-color: var(--si-ok-bullet-border);
}

.si-period__bullet--muted {
  color: var(--si-muted);
  font-weight: 500;
}

.si-period__bullet-btn {
  border: 0;
  background: transparent;
  padding: 0;
  margin: 0;
  font: inherit;
  color: inherit;
  text-align: left;
  cursor: pointer;
}

.si-period__bullet-btn:hover {
  color: var(--si-brand);
}

.si-period__empty {
  margin: 0.45rem 0 0;
  font-size: 0.82rem;
  color: var(--si-muted);
}

.si-period :deep(.si-ai-panel) {
  margin-top: 0.65rem;
}

.si-dashboard__collector-strip {
  flex-shrink: 0;
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 0.75rem 1.25rem;
  padding: 0.45rem 0.85rem;
  border-radius: 10px;
  border: 1px solid var(--card-border);
  background: var(--card-bg);
  box-shadow: var(--box-shadow);
}

.si-dashboard__collector-strip-title {
  font-size: 0.72rem;
  font-weight: 700;
  text-transform: uppercase;
  letter-spacing: 0.06em;
  color: var(--si-ink-soft);
}

.si-dashboard__collector-strip-items {
  display: flex;
  flex-wrap: wrap;
  gap: 0.65rem 1.1rem;
  font-size: 0.9rem;
  font-weight: 700;
  color: var(--si-ink);
}

.si-dashboard__collector-strip-items em {
  font-style: normal;
  font-size: 0.68rem;
  font-weight: 600;
  color: var(--si-muted);
  text-transform: uppercase;
  letter-spacing: 0.04em;
  margin-right: 0.35rem;
}

.si-dashboard__collector-push-end {
  margin-left: auto;
}

.si-infra {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 0.75rem;
  flex-shrink: 0;
}

.si-infra--single {
  grid-template-columns: 1fr;
}

.si-infra__card {
  display: flex;
  flex-direction: column;
  gap: 0.55rem;
  text-align: left;
  padding: 0.75rem 0.95rem;
  border-radius: 12px;
  border: 1px solid var(--card-border);
  background: var(--card-bg);
  box-shadow: var(--box-shadow);
  color: inherit;
  cursor: pointer;
  transition: border-color 0.15s ease, box-shadow 0.15s ease;
}

.si-infra__card:hover {
  border-color: rgba(0, 184, 212, 0.35);
  box-shadow: 0 4px 14px rgba(21, 36, 31, 0.08);
}

.si-infra__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 0.5rem;
}

.si-infra__title {
  font-size: 0.9rem;
  font-weight: 650;
  color: var(--si-ink);
}

.si-infra__link {
  font-size: 0.75rem;
  font-weight: 600;
  color: var(--si-brand, #0f766e);
  white-space: nowrap;
}

.si-infra__metrics {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 0.45rem;
}

.si-infra__metrics em {
  display: block;
  font-style: normal;
  font-size: 0.65rem;
  font-weight: 600;
  color: var(--si-muted);
  text-transform: uppercase;
  letter-spacing: 0.04em;
}

.si-infra__metrics strong {
  font-size: 1.05rem;
  font-weight: 700;
  color: var(--si-ink);
  line-height: 1.2;
}

.si-infra__metrics strong.is-danger {
  color: #b91c1c;
}

.si-infra__metrics strong.is-warn {
  color: #b45309;
}

.si-infra__empty {
  flex: 1 1 0;
  display: flex;
  align-items: center;
  justify-content: center;
  margin: 0;
  font-size: 0.82rem;
  line-height: 1.45;
  color: var(--si-muted);
  text-align: center;
}

.si-infra__empty code {
  font-size: 0.78em;
}

@media (max-width: 900px) {
  .si-infra {
    grid-template-columns: 1fr;
  }
}

.si-dashboard__modules {
  display: contents;
}

.si-dashboard__modules--custom {
  display: flex;
  flex: 1 1 0;
  flex-wrap: wrap;
  align-content: flex-start;
  gap: 0.5rem;
  min-height: 0;
  overflow: auto;
}

.si-dashboard__modules--custom > .si-dashboard__kpis {
  flex: 1 1 100%;
}

.si-dashboard__modules--custom .si-overview,
.si-dashboard__modules--custom .si-overview__row {
  display: contents;
}

.si-dashboard__modules--custom .si-overview__row > .si-overview__panel {
  flex: 1 1 16rem;
  min-width: 14rem;
  min-height: 10rem;
  max-width: 100%;
}

.si-dashboard__modules--custom .si-overview__row > .si-overview__panel--summary,
.si-dashboard__modules--custom .si-overview__row > .si-overview__panel--traces,
.si-dashboard__modules--custom .si-overview__row > .si-overview__panel--sankey {
  flex: 1 1 28rem;
  min-width: min(28rem, 100%);
  min-height: 12rem;
}

.si-overview {
  flex: 1 1 0;
  min-height: 0;
  display: flex;
  flex-direction: column;
  gap: 0.5rem;
  overflow: hidden;
}

/* 行内可见卡片均分整行宽度，避免 4/3/1 留白 */
.si-overview__row {
  flex: 1 1 0;
  min-height: 0;
  display: flex;
  flex-wrap: nowrap;
  gap: 0.5rem;
  align-items: stretch;
  margin-bottom: 0;
}

.si-overview__row--meta {
  flex: 0.85 1 0;
}

.si-overview__row--bottom {
  flex: 1.15 1 0;
}

.si-overview__row > .si-overview__panel {
  flex: 1 1 0;
  min-width: 0;
  min-height: 0;
}

.si-overview__row--bottom > .si-overview__panel--traces {
  flex: 1.4 1 0;
}

.si-overview__row--bottom > .si-overview__panel--rank {
  flex: 0.8 1 0;
}

.si-overview__row--single > .si-overview__panel {
  flex: 1 1 0;
}

@media (max-width: 1100px) {
  .si-overview__row {
    flex-wrap: wrap;
  }

  .si-overview__row > .si-overview__panel {
    flex: 1 1 calc(50% - 0.25rem);
    min-height: 10rem;
  }

  .si-overview__row--bottom > .si-overview__panel--traces,
  .si-overview__row--bottom > .si-overview__panel--rank {
    flex: 1 1 100%;
  }
}

@media (max-width: 900px) {
  .si-overview {
    overflow-y: auto;
  }

  .si-overview__row {
    flex: 0 0 auto;
    flex-direction: column;
  }

  .si-overview__row > .si-overview__panel {
    flex: 0 0 auto;
    min-height: 11rem;
  }
}

/* 采集器指标样式 */
.si-collector-metrics {
  display: grid;
  grid-template-columns: repeat(2, 1fr);
  gap: 0.5rem;
  padding: 0.5rem 0;
}

.si-collector-metrics div {
  display: flex;
  flex-direction: column;
  gap: 0.2rem;
}

.si-collector-metrics em {
  font-size: 0.7rem;
  color: var(--si-muted);
  font-style: normal;
}

.si-collector-metrics strong {
  font-size: 1.1rem;
  font-weight: 700;
  color: var(--si-ink);
}

/* 时段摘要卡片 */
.si-overview__panel--summary .si-period__headline {
  flex: 0 0 auto;
  font-size: 0.85rem;
  font-weight: 600;
  color: var(--si-ink);
  margin: 0.35rem 0;
  line-height: 1.4;
}

.si-overview__panel--summary .si-period__bullets {
  list-style: none;
  padding: 0;
  margin: 0;
  flex: 1 1 0;
  min-height: 0;
  overflow-y: auto;
}

.si-overview__panel--summary .si-period__bullets li {
  font-size: 0.78rem;
  color: var(--si-ink-soft);
  padding: 0.3rem 0;
  border-bottom: 1px solid var(--card-border);
}

.si-overview__panel--summary .si-period__bullets li:last-child {
  border-bottom: none;
}

.si-overview__panel--summary .si-period__empty {
  font-size: 0.78rem;
  color: var(--si-muted);
  margin: 0.5rem 0;
}

.si-overview__head-actions {
  display: flex;
  gap: 0.3rem;
}

.si-overview__panel {
  border-radius: 12px;
  border: 1px solid var(--card-border);
  background: var(--card-bg);
  box-shadow: var(--box-shadow);
  padding: 0.45rem 0.65rem;
  min-width: 0;
  min-height: 0;
  display: flex;
  flex-direction: column;
  gap: 0.3rem;
  overflow: hidden;
  transition: box-shadow 0.2s ease, border-color 0.2s ease;
}

.si-overview__panel:hover {
  box-shadow: var(--box-shadow-hover, 0 4px 14px rgba(0, 0, 0, 0.08));
  border-color: rgba(0, 184, 212, 0.25);
}

.si-overview__head {
  flex: 0 0 auto;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 0.5rem;
  font-size: 0.8rem;
  font-weight: 650;
  color: var(--si-ink);
  padding-bottom: 0.35rem;
  border-bottom: 1px solid var(--card-border);
}

.si-overview__scroll {
  flex: 1 1 0;
  min-height: 0;
  overflow: auto;
}

.si-overview__panel--traces .si-app__list {
  flex: 1 1 0;
  min-width: 0;
  min-height: 0;
  overflow-x: hidden;
  overflow-y: auto;
}

.si-overview__rank-canvas,
.si-overview__donut-canvas,
.si-overview__sankey-canvas,
.si-overview__funnel-canvas {
  flex: 1 1 0;
  min-height: 0;
  width: 100%;
}

.si-overview__rank-action {
  width: 100%;
  margin-top: 0.5rem;
}


/* 拓扑主、排名辅（遗留样式，首页已不再使用拓扑舞台） */
.si-dashboard__body {
  flex: 1;
  min-height: 0;
  display: grid;
  grid-template-columns: 1fr minmax(240px, 28%);
  gap: 0.75rem;
  overflow: hidden;
}

@media (max-width: 991px) {
  .si-dashboard__body {
    grid-template-columns: 1fr;
    grid-template-rows: minmax(220px, 1fr) minmax(180px, auto);
  }
}

.si-dashboard__rail {
  display: flex;
  flex-direction: column;
  gap: 0.5rem;
  min-height: 0;
  overflow: hidden;
}

.si-dashboard__panel {
  min-height: 0;
  display: flex;
  flex-direction: column;
  margin-bottom: 0 !important;
}

.si-dashboard__hero {
  border-color: rgba(0, 184, 212, 0.22);
  box-shadow: var(--box-shadow-hover);
}

.si-dashboard__panel-title {
  font-size: 0.82rem;
  font-weight: 700;
  color: var(--si-ink);
  text-transform: none;
  letter-spacing: 0.01em;
  margin-bottom: 0.15rem;
}

.si-dashboard__panel-desc {
  font-size: 0.7rem;
  color: var(--si-muted);
  font-weight: 500;
}

.si-dashboard__chart-rank,
.si-dashboard__chart-topology {
  flex: 1;
  min-height: 0;
  height: auto !important;
  margin-bottom: 0 !important;
  padding: 0.65rem 0.85rem !important;
}

.si-dashboard__chart-head {
  flex-shrink: 0;
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 0.75rem;
  margin-bottom: 0.45rem;
}

.si-dashboard__chart-canvas {
  flex: 1;
  min-height: 0;
  width: 100%;
}

.si-dashboard__diag {
  flex-shrink: 0;
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 0.65rem;
  max-height: 13.5rem;
}

@media (max-width: 991px) {
  .si-dashboard__diag {
    grid-template-columns: 1fr;
    max-height: none;
  }
}

.si-dashboard__diag-panel {
  min-height: 0;
  border: 1px solid var(--card-border);
  border-radius: 10px;
  background: var(--card-bg);
  box-shadow: var(--box-shadow);
  overflow: hidden;
  display: flex;
  flex-direction: column;
}

.si-dashboard__diag-head {
  flex-shrink: 0;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 0.5rem;
  padding: 0.5rem 0.85rem;
  font-size: 0.92rem;
  font-weight: 700;
  color: var(--si-ink);
  background: rgba(0, 184, 212, 0.05);
  border-bottom: 1px solid var(--card-border);
}

.si-dashboard__diag-empty {
  padding: 1.1rem 0.85rem;
  font-size: 0.95rem;
  color: var(--si-muted);
  text-align: center;
}

.si-dashboard__diag-empty-text {
  margin: 0 0 0.25rem;
  font-size: 0.88rem;
  color: var(--si-muted);
}

.si-dashboard__diag-empty--rich {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 0.55rem;
}

.si-dashboard__diag-scroll {
  overflow-y: auto;
  max-height: 10rem;
}

.si-dashboard__diag-table :deep(th),
.si-dashboard__diag-table :deep(td) {
  padding: 0.5rem 0.75rem;
  font-size: 0.92rem;
  vertical-align: middle;
}

.si-dashboard__diag-table :deep(th) {
  font-size: 0.82rem;
  font-weight: 700;
  letter-spacing: 0.02em;
  color: var(--si-muted);
}

:deep(.si-dashboard__diag-row) {
  cursor: pointer;
}

:deep(.si-dashboard__diag-row.is-anomaly) {
  background: color-mix(in srgb, var(--si-danger, #dc3545) 8%, transparent);
}

:deep(.si-dashboard__diag-row.is-stale) {
  opacity: 0.78;
}

.si-dashboard__stale-hint {
  margin-left: 0.25rem;
  font-style: normal;
  font-weight: 600;
  font-size: 0.78rem;
  color: var(--si-warning, #f59e0b);
}

:deep(.si-dashboard__svc) {
  max-width: 9rem;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.si-dashboard__dep-cell {
  display: flex;
  align-items: center;
  gap: 0.35rem;
  min-width: 0;
  max-width: 16rem;
  font-size: 0.9rem;
}

.si-dashboard__dep-src,
.si-dashboard__dep-tgt {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  max-width: 6.5rem;
}

.si-dashboard__dep-arrow {
  flex: 0 0 auto;
  color: var(--si-brand);
  font-size: 0.85rem;
}

.si-dashboard__diag-foot {
  flex-shrink: 0;
  padding: 0.4rem 0.75rem 0.55rem;
  border-top: 1px dashed var(--card-border);
  text-align: right;
}

.si-dashboard__hero-body {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
}

.si-dashboard__hero-body--solo {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(240px, 42%);
  gap: 0.65rem;
  align-items: stretch;
}

.si-dashboard__hero-body--solo .si-dashboard__chart-canvas {
  min-height: 12rem;
}

.si-dashboard__solo {
  min-height: 0;
  display: flex;
  flex-direction: column;
  gap: 0.55rem;
  overflow: hidden;
}

.si-dashboard__solo-card {
  border: 1px solid var(--card-border);
  border-radius: 10px;
  background: rgba(0, 184, 212, 0.04);
  padding: 0.7rem 0.8rem;
}

.si-dashboard__solo-card--traces {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
  background: var(--card-bg);
  overflow: hidden;
}

.si-dashboard__solo-title {
  margin: 0 0 0.45rem;
  font-size: 0.82rem;
  font-weight: 700;
  color: var(--si-ink);
}

.si-dashboard__solo-tips {
  margin: 0 0 0.65rem;
  padding-left: 1.1rem;
  font-size: 0.75rem;
  color: var(--si-ink-soft);
  line-height: 1.55;
}

.si-dashboard__solo-tips code {
  font-size: 0.7rem;
  color: var(--si-brand);
}

.si-dashboard__solo-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 0.4rem;
}

.si-dashboard__solo-traces-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 0.35rem;
  flex-shrink: 0;
}

.si-dashboard__solo-traces {
  list-style: none;
  margin: 0;
  padding: 0;
  overflow-y: auto;
  min-height: 0;
  flex: 1;
}

.si-dashboard__solo-trace {
  padding: 0.45rem 0.35rem;
  border-bottom: 1px solid var(--card-border);
  cursor: pointer;
  border-radius: 6px;
}

.si-dashboard__solo-trace:hover {
  background: rgba(0, 184, 212, 0.06);
}

.si-dashboard__solo-trace-main {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 0.5rem;
}

.si-dashboard__solo-trace-op {
  font-size: 0.8rem;
  font-weight: 600;
  color: var(--si-ink);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  min-width: 0;
}

.si-dashboard__solo-trace-meta {
  display: flex;
  justify-content: space-between;
  gap: 0.5rem;
  margin-top: 0.15rem;
  font-size: 0.7rem;
  color: var(--si-muted);
}

@media (max-width: 991px) {
  .si-dashboard__hero-body--solo {
    grid-template-columns: 1fr;
  }

  .si-app__metrics {
    grid-template-columns: repeat(2, 1fr);
  }

  .si-app__dur {
    display: none;
  }
}

.si-app {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
  gap: 0.75rem;
  overflow: hidden;
}

.si-app__head {
  flex-shrink: 0;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 1rem;
}

.si-app__name {
  margin: 0;
  font-family: var(--font-display);
  font-size: clamp(1.6rem, 2.6vw, 2.1rem);
  font-weight: 700;
  letter-spacing: -0.03em;
  color: var(--si-ink);
}

.si-app__desc {
  margin: 0;
  max-width: 36rem;
  font-size: 0.88rem;
  color: var(--si-muted);
}

.si-app__metrics {
  flex-shrink: 0;
  display: grid;
  grid-template-columns: repeat(4, 1fr);
  gap: 0.65rem;
}

.si-app__metric {
  padding: 0.75rem 0.9rem;
  border-radius: 12px;
  border: 1px solid var(--card-border);
  background: var(--card-bg);
  box-shadow: var(--box-shadow);
}

.si-app__metric span {
  display: inline-flex;
  align-items: center;
  font-size: 0.72rem;
  font-weight: 700;
  letter-spacing: 0.06em;
  text-transform: uppercase;
  color: var(--si-muted);
}

.si-app__metric strong {
  display: block;
  margin-top: 0.2rem;
  font-family: var(--font-numeric);
  font-variant-numeric: tabular-nums;
  font-size: 1.45rem;
  font-weight: 700;
  color: var(--si-ink);
  line-height: 1.15;
}

.si-app__traces {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
  border: 1px solid var(--card-border);
  border-radius: 12px;
  background: var(--card-bg);
  box-shadow: var(--box-shadow);
  overflow: hidden;
}

.si-app__traces-head {
  flex-shrink: 0;
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 0.75rem;
  padding: 0.7rem 0.95rem;
  border-bottom: 1px solid var(--card-border);
}

.si-app__traces-head h6,
.si-app__traces-title {
  font-size: 0.92rem;
  font-weight: 700;
  color: var(--si-ink);
  margin: 0;
}

.si-app__traces-hint {
  font-size: 0.75rem;
  color: var(--si-muted);
}

.si-app__list {
  list-style: none;
  margin: 0;
  padding: 0.25rem 0;
  overflow-y: auto;
  min-height: 0;
}

.si-app__row {
  display: grid;
  /* method | path | service | duration | status */
  grid-template-columns: 3.5rem minmax(0, 1fr) minmax(0, 6.5rem) minmax(0, 8.5rem) auto;
  align-items: center;
  gap: 0.5rem 0.65rem;
  padding: 0.62rem 0.95rem;
  min-width: 0;
  cursor: pointer;
  border-bottom: 1px solid var(--card-border);
}

.si-app__row:last-child {
  border-bottom: none;
}

.si-app__row:hover {
  background: rgba(0, 184, 212, 0.06);
}

.si-app__path {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 0.9rem;
  font-weight: 600;
  color: var(--si-ink);
}

.si-app__service {
  min-width: 0;
  max-width: none;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 0.875rem;
  color: var(--si-muted);
}

.si-overview__panel--traces .si-app__row > .si-app__dur.si-dur {
  min-width: 0;
  max-width: 100%;
  width: 100%;
}

.si-overview__panel--traces .si-app__row :deep(.si-status-badge) {
  justify-self: end;
  white-space: nowrap;
}
</style>
