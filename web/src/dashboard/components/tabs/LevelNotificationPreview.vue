<script setup lang="ts">
import { computed } from 'vue'
import type { LevelNoticePreview } from '../../types/leveling'

const props = defineProps<{ message: LevelNoticePreview; username?: string }>()
const embed = computed(() => props.message.embeds?.[0])
const accent = computed(() => `#${(embed.value?.color ?? 0).toString(16).padStart(6, '0')}`)

function parts(value: string) {
  return value.split(/(\\[^\n]|\*\*[^*\n]+\*\*|<@!?\d+>)/).filter(Boolean).map(part => {
    if (part.startsWith('\\')) return { text: part.slice(1) }
    if (part.startsWith('**')) return { text: part.slice(2, -2), strong: true }
    if (/^<@!?\d+>$/.test(part) && props.username) return { text: '@' + props.username }
    return { text: part }
  })
}

function imageUrl(image?: { url: string }) {
  return image?.url.startsWith('https://') ? image.url : undefined
}
</script>

<template>
  <div class="notice-sample">
    <p v-if="message.content">
      <template v-for="(part, index) in parts(message.content)" :key="index">
        <strong v-if="part.strong">{{ part.text }}</strong><template v-else>{{ part.text }}</template>
      </template>
    </p>
    <div v-if="embed" class="notice-embed" :style="{ borderInlineStartColor: accent }">
      <img v-if="imageUrl(embed.thumbnail)" class="notice-avatar" :src="imageUrl(embed.thumbnail)" alt="" referrerpolicy="no-referrer">
      <p v-if="embed.title" class="notice-title">{{ embed.title }}</p>
      <p v-if="embed.description">
        <template v-for="(part, index) in parts(embed.description)" :key="index">
          <strong v-if="part.strong">{{ part.text }}</strong><template v-else>{{ part.text }}</template>
        </template>
      </p>
      <dl v-if="embed.fields?.length">
        <template v-for="field in embed.fields" :key="field.name">
          <dt>{{ field.name }}</dt><dd>{{ field.value }}</dd>
        </template>
      </dl>
      <img v-if="imageUrl(embed.image)" class="notice-image" :src="imageUrl(embed.image)" alt="" referrerpolicy="no-referrer">
    </div>
  </div>
</template>

<style scoped>
.notice-sample { max-width: 42rem; white-space: pre-wrap; overflow-wrap: anywhere; }
.notice-sample p { margin: 0 0 .5rem; }
.notice-embed {
  display: flow-root;
  background: var(--nr-surface, #1d292b);
  border-inline-start: 4px solid var(--nr-accent);
  border-radius: .4rem;
  padding: .85rem 1rem;
}
.notice-title, dt { font-weight: 700; }
.notice-avatar { float: inline-end; width: 4rem; height: 4rem; margin-inline-start: .75rem; border-radius: .35rem; }
.notice-image { display: block; max-width: 100%; max-height: 20rem; border-radius: .35rem; object-fit: contain; }
.notice-sample dt { margin-top: .65rem; }
.notice-sample dd { margin: .15rem 0 0; }
</style>
