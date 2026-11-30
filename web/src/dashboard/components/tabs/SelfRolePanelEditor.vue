<script setup lang="ts">
import { computed, ref } from 'vue'
import { useDashboardI18n } from '../../composables/useDashboardI18n'
import type { RoleDashboard, RoleItem, RoleMode, RolePanel, RoleStyle } from '../../types/selfRole'

const props = defineProps<{ data: RoleDashboard; isNew: boolean; busy: boolean }>()
const panel = defineModel<RolePanel>({ required: true })
const emit = defineEmits<{ save: []; publish: []; toggle: []; remove: []; clone: [] }>()
const { t } = useDashboardI18n()
const key = (name: string) => t('self_role_' + name, '')
const pick = ref('')
const modes: RoleMode[] = ['TOGGLE', 'SINGLE', 'MULTIPLE', 'ADD_ONLY', 'REMOVE_ONLY']
const styles: RoleStyle[] = ['SECONDARY', 'PRIMARY', 'SUCCESS', 'DANGER']
const available = computed(() => props.data.roles.filter(role =>
  props.data.assignable.includes(role.id) && !panel.value.items.some(item => item.roleId === role.id)))
const roleName = (id: string) => props.data.roles.find(role => role.id === id)?.name || id
const label = (item: RoleItem) => [item.emoji, item.label || roleName(item.roleId)].filter(Boolean).join(' ')
const activeItems = computed(() => panel.value.items.filter(item => item.enabled))
const appearanceFields = [
  { field: 'image', limit: 1024, type: 'url' },
  { field: 'thumbnail', limit: 1024, type: 'url' },
  { field: 'footer', limit: 1000, type: 'text' },
  { field: 'placeholder', limit: 150, type: 'text' },
] as const

function addItem() {
  if (!pick.value || panel.value.items.length >= 25) return
  panel.value.items.push({ roleId: pick.value, label: '', emoji: '', style: 'SECONDARY', enabled: true, capacity: 0 })
  pick.value = ''
}

function move(from: number, to: number) {
  const [item] = panel.value.items.splice(from, 1)
  if (item) panel.value.items.splice(to, 0, item)
}
</script>

<template>
  <DashboardSection :title="panel.name || key('new_panel')">
    <form @submit.prevent="emit('save')">
      <fieldset :disabled="busy">
        <div class="nr-form-grid is-three">
          <label class="nr-field"><span>{{ key('panel_id') }}</span><input v-model.trim="panel.id" :readonly="!isNew" required pattern="[a-z0-9][a-z0-9_\-]{0,31}" maxlength="32"></label>
          <label class="nr-field"><span>{{ key('name') }}</span><input v-model.trim="panel.name" required maxlength="80"></label>
          <label class="nr-field"><span>{{ key('channel') }}</span><select v-model="panel.channelId"><option value="">{{ key('choose') }}</option><option v-if="panel.channelId && !data.channels.some(channel => channel.id === panel.channelId)" :value="panel.channelId">{{ panel.channelId }}</option><option v-for="channel in data.channels" :key="channel.id" :value="channel.id">#{{ channel.name }}</option></select></label>
          <label class="nr-field"><span>{{ key('layout') }}</span><select v-model="panel.layout"><option value="BUTTONS">{{ key('buttons') }}</option><option value="SELECT">{{ key('select') }}</option></select></label>
          <label class="nr-field"><span>{{ key('mode') }}</span><select v-model="panel.mode" @change="panel.mode === 'SINGLE' && (panel.max = 1)"><option v-for="mode in modes" :key="mode" :value="mode">{{ key('mode_' + mode.toLowerCase()) }}</option></select></label>
          <label class="nr-field"><span>{{ key('color') }}</span><input v-model="panel.color" type="color"></label>
          <label class="nr-field"><span>{{ key('min') }}</span><input v-model.number="panel.min" type="number" required min="0" :max="panel.max"></label>
          <label class="nr-field"><span>{{ key('max') }}</span><input v-model.number="panel.max" type="number" required :min="Math.max(1, panel.min)" :max="panel.mode === 'SINGLE' ? 1 : 25"></label>
          <label class="nr-field"><span>{{ key('title') }}</span><input v-model.trim="panel.title" maxlength="256"></label>
          <label class="nr-field is-full"><span>{{ key('description') }}</span><textarea v-model="panel.description" maxlength="4000" /></label>
          <label v-for="entry in appearanceFields" :key="entry.field" class="nr-field"><span>{{ key(entry.field) }}</span><input v-model.trim="panel[entry.field]" :type="entry.type" :maxlength="entry.limit"></label>
        </div>

        <div class="nr-form-block">
          <h3>{{ key('items') }}</h3>
          <p class="role-note">{{ key('permission_note') }}</p>
          <div class="role-tools">
            <label class="nr-field"><span>{{ key('role') }}</span><select v-model="pick"><option value="">{{ key('choose') }}</option><option v-for="role in available" :key="role.id" :value="role.id">{{ role.name }}</option></select></label>
            <button type="button" class="nr-button" :disabled="!pick || panel.items.length >= 25" @click="addItem">{{ key('add_item') }}</button>
          </div>
          <div v-for="(item, index) in panel.items" :key="item.roleId" class="nr-form-block">
            <div class="role-tools">
              <strong>{{ roleName(item.roleId) }}</strong>
              <button type="button" class="nr-button" :disabled="index === 0" :aria-label="key('up')" @click="move(index, index - 1)">↑</button>
              <button type="button" class="nr-button" :disabled="index === panel.items.length - 1" :aria-label="key('down')" @click="move(index, index + 1)">↓</button>
              <button type="button" class="nr-button" @click="panel.items.splice(index, 1)">{{ key('remove') }}</button>
            </div>
            <div class="nr-form-grid is-three">
              <label class="nr-field"><span>{{ key('label') }}</span><input v-model.trim="item.label" maxlength="80"></label>
              <label class="nr-field"><span>{{ key('emoji') }}</span><input v-model.trim="item.emoji" maxlength="100"></label>
              <label class="nr-field"><span>{{ key('style') }}</span><select v-model="item.style"><option v-for="style in styles" :key="style" :value="style">{{ key('style_' + style.toLowerCase()) }}</option></select></label>
              <label class="nr-field"><span>{{ key('capacity') }}</span><input v-model.number="item.capacity" type="number" required min="0"></label>
              <label><input v-model="item.enabled" type="checkbox"> {{ key('enabled') }}</label>
            </div>
          </div>
        </div>

        <div class="nr-form-block">
          <h3>{{ key('preview') }}</h3>
          <div class="role-preview" :style="{ borderColor: panel.color }">
            <img v-if="panel.thumbnail.startsWith('https://')" class="role-thumbnail" :src="panel.thumbnail" alt="" referrerpolicy="no-referrer">
            <strong>{{ panel.title || panel.name }}</strong>
            <p v-if="panel.description">{{ panel.description }}</p>
            <img v-if="panel.image.startsWith('https://')" class="role-image" :src="panel.image" alt="" referrerpolicy="no-referrer">
            <small v-if="panel.footer">{{ panel.footer }}</small>
            <div v-if="panel.enabled && panel.layout === 'BUTTONS'" class="role-tools">
              <span v-for="item in activeItems" :key="item.roleId" class="role-preview-button" :data-style="item.style">{{ label(item) }}</span>
            </div>
            <label v-else-if="panel.enabled && activeItems.length" class="nr-field">
              <span>{{ panel.placeholder || key('choose') }}</span>
              <select><option v-for="item in activeItems" :key="item.roleId">{{ label(item) }}</option></select>
            </label>
          </div>
        </div>

        <div class="role-tools role-footer">
          <button type="submit" class="nr-button is-primary">{{ key('save') }}</button>
          <template v-if="!isNew">
            <button type="button" class="nr-button" :disabled="!panel.channelId || !activeItems.length" @click="emit('publish')">{{ key(panel.messageId ? 'refresh' : 'publish') }}</button>
            <button type="button" class="nr-button" @click="emit('toggle')">{{ key(panel.enabled ? 'disable' : 'enable') }}</button>
            <button type="button" class="nr-button" @click="emit('clone')">{{ key('clone') }}</button>
            <button type="button" class="nr-button is-danger" @click="emit('remove')">{{ key('delete') }}</button>
          </template>
        </div>
      </fieldset>
    </form>
  </DashboardSection>
</template>

<style scoped>
fieldset { border: 0; margin: 0; min-width: 0; padding: 0; }
.role-tools { display: flex; gap: .65rem; flex-wrap: wrap; align-items: end; margin-block: .85rem; }
.role-tools label { min-width: min(16rem, 100%); }
.role-note { margin-block: .6rem; color: var(--nr-muted); }
.role-preview { background: var(--nr-paper-raised); border-left: 4px solid; padding: 1rem; max-width: 37rem; overflow-wrap: anywhere; display: flow-root; }
.role-preview p { white-space: pre-wrap; margin-block: .5rem; }
.role-preview small { display: block; margin-top: .5rem; color: var(--nr-muted); }
.role-thumbnail { width: 4rem; height: 4rem; object-fit: cover; float: right; margin: 0 0 .5rem .5rem; }
.role-image { max-width: 100%; max-height: 16rem; object-fit: contain; }
.role-preview-button { background: #4e5058; color: white; padding: .42rem .65rem; border-radius: .25rem; }
.role-preview-button[data-style="PRIMARY"] { background: #4752c4; }
.role-preview-button[data-style="SUCCESS"] { background: #248046; }
.role-preview-button[data-style="DANGER"] { background: #a12828; }
.role-footer { margin-top: 1.4rem; }
</style>
