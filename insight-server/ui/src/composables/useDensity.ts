import { ref, watch } from 'vue'

export type DensityMode = 'compact' | 'comfortable'

const STORAGE_KEY = 'si.ui.density'

const density = ref<DensityMode>(loadStoredDensity())

function loadStoredDensity(): DensityMode {
  const stored = localStorage.getItem(STORAGE_KEY)
  if (stored === 'compact' || stored === 'comfortable') {
    return stored
  }
  return 'compact'
}

function applyDensity(mode: DensityMode) {
  document.documentElement.setAttribute('data-density', mode)
}

watch(
  density,
  (mode) => {
    applyDensity(mode)
    localStorage.setItem(STORAGE_KEY, mode)
  },
  { immediate: true }
)

export function useDensity() {
  function setDensity(mode: DensityMode) {
    density.value = mode
  }

  function cycleDensity() {
    density.value = density.value === 'compact' ? 'comfortable' : 'compact'
  }

  return {
    density,
    setDensity,
    cycleDensity
  }
}

export function initDensity() {
  applyDensity(density.value)
}
