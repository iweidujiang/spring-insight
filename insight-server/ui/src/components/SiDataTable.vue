<script setup lang="ts" generic="T extends object">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import type { SiColumn } from './siTable'
import { useDensity } from '../composables/useDensity'

type KeyedRow = T & { __siKey: string; __siIndex: number }

const props = withDefaults(
  defineProps<{
    rows: readonly T[]
    columns: readonly SiColumn<T>[]
    rowKey?: string | ((row: T, index: number) => string | number)
    clickable?: boolean
    stripe?: boolean
    emptyText?: string
    rowClass?: (row: T, index: number) => string | undefined
    rowStyle?: (row: T, index: number) => Record<string, string> | undefined
    /** 开启后只渲染可视区附近行，适合上千条 */
    virtual?: boolean
    /** 虚拟列表可视高度（px）；不传则约等于视口剩余高度 */
    maxHeight?: number
    /** 虚拟行估高（px） */
    estimatedRowHeight?: number
  }>(),
  {
    clickable: false,
    stripe: false,
    emptyText: '没有记录',
    virtual: false,
    estimatedRowHeight: 44
  }
)

const emit = defineEmits<{
  rowClick: [row: T]
}>()

const { density } = useDensity()
const tableSize = computed(() => (density.value === 'comfortable' ? 'default' : 'small'))

const OVERSCAN = 8
const scrollerRef = ref<HTMLElement | null>(null)
const scrollTop = ref(0)
const viewportHeight = ref(480)

function keyOf(row: T, index: number): string | number {
  const rowKey = props.rowKey
  if (typeof rowKey === 'function') return rowKey(row, index)
  if (typeof rowKey === 'string') {
    const value = (row as Record<string, unknown>)[rowKey]
    if (value == null || value === '') return index
    return String(value)
  }
  return index
}

/** 带稳定 key / 下标，供 el-table row-key（其回调无 index） */
const keyedRows = computed(() =>
  props.rows.map((row, index) => {
    const keyed = { ...(row as object), __siKey: String(keyOf(row, index)), __siIndex: index } as KeyedRow
    return keyed
  })
)

const rowHeight = computed(() => {
  const base = Math.max(28, Math.round(props.estimatedRowHeight || 44))
  return density.value === 'comfortable' ? Math.max(base + 14, 58) : base
})

const useVirtual = computed(() => props.virtual && keyedRows.value.length > 0)

const resolvedMaxHeight = computed(() => {
  if (typeof props.maxHeight === 'number' && props.maxHeight > 0) {
    return Math.round(props.maxHeight)
  }
  return Math.max(280, viewportHeight.value)
})

const virtualWindow = computed(() => {
  const total = keyedRows.value.length
  const h = rowHeight.value
  const viewH = resolvedMaxHeight.value
  const top = Math.max(0, scrollTop.value)
  const start = Math.max(0, Math.floor(top / h) - OVERSCAN)
  const visibleCount = Math.ceil(viewH / h) + OVERSCAN * 2
  const end = Math.min(total, start + visibleCount)
  return {
    start,
    end,
    padTop: start * h,
    padBottom: Math.max(0, (total - end) * h),
    totalHeight: total * h
  }
})

const visibleRows = computed(() => {
  if (!useVirtual.value) return keyedRows.value
  return keyedRows.value.slice(virtualWindow.value.start, virtualWindow.value.end)
})

function originalOf(keyed: KeyedRow): T {
  return (props.rows[keyed.__siIndex] ?? keyed) as T
}

function textOf(row: T, column: SiColumn<T>): string {
  if (column.value) {
    const value = column.value(row)
    if (value == null || value === '') return '—'
    return String(value)
  }
  const raw = (row as Record<string, unknown>)[column.key]
  if (raw == null || raw === '') return '—'
  return String(raw)
}

function cellClass(row: T, column: SiColumn<T>): string[] {
  const extra = typeof column.cellClass === 'function' ? column.cellClass(row) : column.cellClass
  return [
    column.numeric ? 'si-data-table__num' : '',
    column.truncate ? 'si-data-table__truncate' : '',
    typeof extra === 'string' ? extra : extra || ''
  ]
}

/** 静态 cellClass 挂到 td；函数型挂到单元格内层 */
function columnClassName(column: SiColumn<T>): string {
  const parts = [
    column.numeric ? 'si-data-table__num' : '',
    column.truncate ? 'si-data-table__truncate' : '',
    typeof column.cellClass === 'string' ? column.cellClass : ''
  ]
  return parts.filter(Boolean).join(' ')
}

function cellTitle(row: T, column: SiColumn<T>): string | undefined {
  const title = column.title?.(row)
  return title ? title : undefined
}

function onRowClick(keyed: KeyedRow) {
  if (!props.clickable) return
  emit('rowClick', originalOf(keyed))
}

function onCellClick(event: MouseEvent, column: SiColumn<T>) {
  if (column.stopRowClick) event.stopPropagation()
}

function tableRowClassName({ row }: { row: KeyedRow }): string {
  const parts = [
    props.clickable ? 'si-data-table__row--clickable' : '',
    props.rowClass?.(originalOf(row), row.__siIndex) || ''
  ]
  return parts.filter(Boolean).join(' ')
}

function tableRowStyle({ row }: { row: KeyedRow }): Record<string, string> | undefined {
  return props.rowStyle?.(originalOf(row), row.__siIndex)
}

function virtualRowClass(row: KeyedRow): string {
  const parts = [tableRowClassName({ row })]
  if (props.stripe && row.__siIndex % 2 === 1) parts.push('is-striped')
  return parts.filter(Boolean).join(' ')
}

function virtualRowStyle(row: KeyedRow): Record<string, string> {
  const base = tableRowStyle({ row }) || {}
  return {
    ...base,
    height: `${rowHeight.value}px`
  }
}

function columnWidth(column: SiColumn<T>): string | undefined {
  return column.width
}

function onVirtualScroll(event: Event) {
  const el = event.target as HTMLElement | null
  if (!el) return
  scrollTop.value = el.scrollTop
}

function measureViewport() {
  if (typeof props.maxHeight === 'number' && props.maxHeight > 0) {
    viewportHeight.value = props.maxHeight
    return
  }
  const el = scrollerRef.value
  if (el) {
    const rect = el.getBoundingClientRect()
    const next = Math.floor(window.innerHeight - rect.top - 24)
    viewportHeight.value = Math.max(280, next)
  }
}

watch(
  () => props.rows.length,
  async () => {
    if (!useVirtual.value) return
    scrollTop.value = 0
    await nextTick()
    if (scrollerRef.value) scrollerRef.value.scrollTop = 0
    measureViewport()
  }
)

onMounted(() => {
  measureViewport()
  window.addEventListener('resize', measureViewport)
})

onBeforeUnmount(() => {
  window.removeEventListener('resize', measureViewport)
})
</script>

<template>
  <div
    class="si-data-table-wrap"
    :class="{ 'si-data-table-wrap--virtual': useVirtual }"
  >
    <div
      v-if="useVirtual"
      ref="scrollerRef"
      class="si-vtable"
      :style="{ maxHeight: resolvedMaxHeight + 'px' }"
      @scroll.passive="onVirtualScroll"
    >
      <table class="si-data-table si-vtable__table" :class="{ 'is-stripe': stripe }">
        <thead>
          <tr>
            <th
              v-for="column in columns"
              :key="column.key"
              :class="[
                column.numeric ? 'si-data-table__num' : '',
                column.headerClass || '',
                columnClassName(column)
              ]"
              :style="column.width ? { width: column.width, minWidth: column.width } : undefined"
            >
              {{ column.label }}
            </th>
          </tr>
        </thead>
        <tbody v-if="keyedRows.length">
          <tr v-if="virtualWindow.padTop" aria-hidden="true" class="si-vtable__spacer">
            <td :colspan="columns.length" :style="{ height: virtualWindow.padTop + 'px', padding: 0, border: 'none' }" />
          </tr>
          <tr
            v-for="row in visibleRows"
            :key="row.__siKey"
            :class="virtualRowClass(row)"
            :style="virtualRowStyle(row)"
            @click="onRowClick(row)"
          >
            <td
              v-for="column in columns"
              :key="column.key"
              :class="columnClassName(column)"
            >
              <div
                class="si-data-table__cell"
                :class="typeof column.cellClass === 'function' ? cellClass(originalOf(row), column) : undefined"
                :title="cellTitle(originalOf(row), column)"
                @click="onCellClick($event, column)"
              >
                <slot :name="`cell-${column.key}`" :row="originalOf(row)" :index="row.__siIndex">
                  {{ textOf(originalOf(row), column) }}
                </slot>
              </div>
            </td>
          </tr>
          <tr v-if="virtualWindow.padBottom" aria-hidden="true" class="si-vtable__spacer">
            <td :colspan="columns.length" :style="{ height: virtualWindow.padBottom + 'px', padding: 0, border: 'none' }" />
          </tr>
        </tbody>
      </table>
      <div v-if="!keyedRows.length" class="si-data-table__empty">
        <slot name="empty">{{ emptyText }}</slot>
      </div>
    </div>

    <el-table
      v-else
      class="si-data-table"
      :data="keyedRows"
      row-key="__siKey"
      :size="tableSize"
      :stripe="stripe"
      :show-header="true"
      :empty-text="emptyText"
      :row-class-name="tableRowClassName"
      :row-style="tableRowStyle"
      :highlight-current-row="false"
      style="width: 100%"
      @row-click="onRowClick"
    >
      <el-table-column
        v-for="column in columns"
        :key="column.key"
        :prop="column.key"
        :label="column.label"
        :width="columnWidth(column)"
        :align="column.numeric ? 'right' : 'left'"
        :header-align="column.numeric ? 'right' : 'left'"
        :class-name="columnClassName(column)"
        :label-class-name="[column.numeric ? 'si-data-table__num' : '', column.headerClass || ''].filter(Boolean).join(' ')"
        :show-overflow-tooltip="false"
      >
        <template #default="{ row }">
          <div
            class="si-data-table__cell"
            :class="typeof column.cellClass === 'function' ? cellClass(originalOf(row), column) : undefined"
            :title="cellTitle(originalOf(row), column)"
            @click="onCellClick($event, column)"
          >
            <slot :name="`cell-${column.key}`" :row="originalOf(row)" :index="row.__siIndex">
              {{ textOf(originalOf(row), column) }}
            </slot>
          </div>
        </template>
      </el-table-column>

      <template #empty>
        <div class="si-data-table__empty">
          <slot name="empty">{{ emptyText }}</slot>
        </div>
      </template>
    </el-table>
  </div>
</template>

<style scoped>
.si-data-table-wrap {
  width: 100%;
  overflow-x: auto;
  border-radius: 10px;
}

.si-data-table-wrap--virtual {
  overflow: hidden;
}

.si-vtable {
  width: 100%;
  overflow: auto;
  border-radius: 10px;
  background: var(--card-bg, transparent);
}

.si-vtable__table {
  width: 100%;
  border-collapse: separate;
  border-spacing: 0;
  table-layout: fixed;
}

.si-vtable__table thead th {
  position: sticky;
  top: 0;
  z-index: 2;
  background: var(--si-surface-2, #F8FAFC);
  font-weight: 600;
  text-align: left;
  padding: var(--si-table-cell-pad-y) var(--si-table-cell-pad-x);
  border-bottom: 1px solid var(--si-table-head-border);
  color: var(--si-ink-soft);
  font-size: var(--si-table-head-font);
}

.si-vtable__table tbody td {
  padding: var(--si-table-cell-pad-y) var(--si-table-cell-pad-x);
  border-bottom: 1px solid var(--si-table-cell-border);
  vertical-align: middle;
  color: var(--si-ink);
  background: transparent;
  box-sizing: border-box;
  font-size: var(--si-table-font);
}

.si-vtable__table tbody tr.is-striped > td {
  background: var(--si-table-stripe);
}

.si-vtable__table tbody tr:hover:not(.si-vtable__spacer) > td {
  background: var(--si-table-hover);
}

.si-vtable__table tbody tr:hover:not(.si-vtable__spacer) > td:first-child {
  box-shadow: inset 3px 0 0 var(--si-brand);
}

.si-data-table {
  --el-table-bg-color: transparent;
  --el-table-tr-bg-color: transparent;
  --el-table-header-bg-color: var(--si-surface-2, #F8FAFC);
  --el-table-row-hover-bg-color: var(--si-table-hover);
  --el-table-border-color: var(--si-table-cell-border);
  --el-table-text-color: var(--si-ink);
  --el-table-header-text-color: var(--si-ink-soft);
  border-radius: 10px;
}

.si-data-table :deep(.el-table__header th) {
  font-weight: 600;
  border-bottom: 1px solid var(--si-table-head-border) !important;
}

.si-data-table :deep(.el-table__header th),
.si-data-table :deep(.el-table__body td) {
  vertical-align: middle;
  box-sizing: border-box;
}

.si-data-table :deep(.el-table__body td) {
  border-bottom: 1px solid var(--si-table-cell-border) !important;
}

.si-data-table :deep(.el-table__body tr:hover > td:first-child) {
  box-shadow: inset 3px 0 0 var(--si-brand);
}

.si-data-table :deep(.el-table__body tr:hover > td.el-table__cell) {
  position: relative;
}

.si-data-table :deep(.el-table.el-table--striped .el-table__body tr.el-table__row--striped td.el-table__cell) {
  background: var(--si-table-stripe);
}

.si-data-table :deep(th.si-data-table__num),
.si-data-table :deep(td.si-data-table__num),
.si-data-table :deep(.si-data-table__num),
.si-vtable__table :deep(th.si-data-table__num),
.si-vtable__table th.si-data-table__num,
.si-vtable__table td.si-data-table__num {
  text-align: right;
  font-family: var(--font-numeric);
  font-variant-numeric: tabular-nums;
}

.si-data-table :deep(td.si-data-table__truncate),
.si-data-table :deep(.si-data-table__truncate),
.si-vtable__table td.si-data-table__truncate,
.si-vtable__table .si-data-table__truncate {
  max-width: 16rem;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: var(--si-table-font);
}

.si-data-table :deep(.si-data-table__row--clickable),
.si-vtable__table tr.si-data-table__row--clickable {
  cursor: pointer;
}

.si-data-table :deep(.el-table__row.table-danger > td.el-table__cell) {
  background-color: var(--si-table-danger-bg) !important;
  color: var(--si-table-danger-color);
}

.si-data-table :deep(.el-table__row.table-active > td.el-table__cell) {
  background-color: var(--si-active-brand) !important;
}

.si-data-table :deep(.el-table__row.table-warning > td.el-table__cell) {
  background-color: var(--si-table-warning-bg) !important;
  color: var(--si-table-warning-color);
}

.si-data-table__cell {
  min-width: 0;
}

.si-data-table__empty {
  text-align: center;
  color: var(--si-muted);
  padding: 1.5rem 1rem;
}
</style>
