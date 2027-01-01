<script setup>
import { computed } from 'vue'
import { t } from '../i18n.js'

const props = defineProps({ statistics: { type: Object, required: true }, gains: { type: Array, default: () => [] } })

const tiles = computed(() => {
  const s = props.statistics
  return [
    ['stats.net', `${s.net} EUR`, t('stats.sales', { count: s.sales })],
    ['stats.gains', `${s.gains} EUR`, ''],
    ['stats.losses', `${s.losses} EUR`, ''],
    ['stats.dividends', `${s.dividends} EUR`, t('stats.payments', { count: s.dividendCount })],
    ['stats.dividendTax', `${s.dividendTax} EUR`, ''],
    ['stats.interest', `${s.interest} EUR`, '']
  ]
})

// Numbers are used only to size bars; every figure shown is the server's own text.
const securities = computed(() => {
  const rows = [...props.gains].sort((a, b) => Number(b.gainEur) - Number(a.gainEur))
  const max = Math.max(0, ...rows.map((g) => Math.abs(Number(g.gainEur))))
  return rows.map((g) => ({ ...g, width: max ? (Math.abs(Number(g.gainEur)) / max) * 100 : 0, loss: Number(g.gainEur) < 0 }))
})
const countries = computed(() => {
  const rows = props.statistics.dividendsByCountry
  const max = Math.max(0, ...rows.map((c) => Number(c.value)))
  return rows.map((c) => ({ ...c, width: max ? (Number(c.value) / max) * 100 : 0 }))
})
</script>

<template>
  <div class="stats">
    <h3>{{ t('stats.heading') }}</h3>
    <p v-if="statistics.leftOut.length" class="banner warn">{{ t('stats.leftOut', { list: statistics.leftOut.join(', ') }) }}</p>
    <div class="tiles">
      <div v-for="[label, value, note] in tiles" :key="label" class="tile">
        <span class="muted small">{{ t(label) }}</span>
        <strong>{{ value }}</strong>
        <span class="muted small">{{ note }}</span>
      </div>
    </div>

    <template v-if="securities.length">
      <h4>{{ t('stats.perSecurity') }}</h4>
      <p class="legend small"><span class="key gain"></span>{{ t('stats.gain') }} <span class="key loss"></span>{{ t('stats.loss') }}</p>
      <div class="chart boxed">
        <div v-for="g in securities" :key="g.instrument" class="bar-row diverging" :title="`${g.symbol} ${g.instrument}: ${g.gainEur} EUR`">
          <span class="bar-label">{{ g.symbol || g.instrument }}</span>
          <span class="half left"><span v-if="g.loss" class="bar loss" :style="{ width: g.width + '%' }"></span></span>
          <span class="half"><span v-if="!g.loss" class="bar gain" :style="{ width: g.width + '%' }"></span></span>
          <span class="bar-value">{{ g.gainEur }}</span>
        </div>
      </div>
    </template>

    <template v-if="countries.length">
      <h4>{{ t('stats.byCountry') }}</h4>
      <div class="chart boxed">
        <div v-for="c in countries" :key="c.label" class="bar-row" :title="`${c.label}: ${c.value} EUR`">
          <span class="bar-label">{{ c.label }}</span>
          <span class="half"><span class="bar gain" :style="{ width: c.width + '%' }"></span></span>
          <span class="bar-value">{{ c.value }}</span>
        </div>
      </div>
    </template>
  </div>
</template>
