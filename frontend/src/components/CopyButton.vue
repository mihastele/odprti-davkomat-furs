<script setup>
import { ref } from 'vue'
import { copyText } from '../api.js'
import { t } from '../i18n.js'

const props = defineProps({ text: { type: String, required: true }, label: { type: String, required: true } })
const state = ref('')

async function copy() {
  state.value = (await copyText(props.text)) ? 'copy.done' : 'copy.failed'
  setTimeout(() => { state.value = '' }, 2000)
}
</script>

<template>
  <button class="secondary" type="button" @click="copy">{{ state ? t(state) : label }}</button>
</template>
