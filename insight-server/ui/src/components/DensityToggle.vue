<template>
  <button
    type="button"
    class="si-theme-toggle si-density-toggle"
    :title="tooltip"
    :aria-label="ariaLabel"
    :aria-pressed="density === 'comfortable'"
    @click="cycleDensity"
  >
    <span class="si-theme-toggle__icon">
      <el-icon :size="16">
        <Operation v-if="density === 'compact'" />
        <Menu v-else />
      </el-icon>
    </span>
  </button>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import { useDensity } from '../composables/useDensity'

const { density, cycleDensity } = useDensity()

const modeLabel: Record<string, string> = {
  compact: '紧凑',
  comfortable: '舒适'
}

const tooltip = computed(() => `当前：${modeLabel[density.value]}（点击切换信息密度）`)
const ariaLabel = computed(() => `切换信息密度，当前${modeLabel[density.value]}`)
</script>
