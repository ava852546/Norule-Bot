<script setup lang="ts">
import { computed } from 'vue'
import { useDashboardI18n } from '../../composables/useDashboardI18n'
import type { RoleDashboard, RoleSettings } from '../../types/selfRole'

const props = defineProps<{ data: RoleDashboard; busy: boolean }>()
const settings = defineModel<RoleSettings>({ required: true })
const emit = defineEmits<{ save: [] }>()
const { t } = useDashboardI18n()
const key = (name: string) => t('self_role_' + name, '')
const offered = computed(() => new Set(props.data.panels.flatMap(panel => panel.items.map(item => item.roleId))))
const roleOptions = computed(() => props.data.roles.filter(role => offered.value.has(role.id)))
</script>

<template>
  <DashboardSection :title="key('rules')">
    <form @submit.prevent="emit('save')">
      <fieldset :disabled="busy">
        <div class="nr-form-grid is-three">
          <label class="nr-field"><span>{{ key('global_limit') }}</span><input v-model.number="settings.globalLimit" type="number" required min="0" max="250"></label>
          <label class="nr-field"><span>{{ key('retention') }}</span><input v-model.number="settings.retentionDays" type="number" required min="1" max="365"></label>
          <label class="nr-field"><span>{{ key('cooldown') }}</span><input v-model.number="settings.cooldownSeconds" type="number" required min="0" max="60"></label>
          <label><input v-model="settings.removeUnqualified" type="checkbox"> {{ key('auto_remove') }}</label>
        </div>
        <div class="nr-form-block">
          <div class="role-tools"><h3>{{ key('groups') }}</h3><button type="button" class="nr-button" :disabled="roleOptions.length < 2" @click="settings.groups.push({ id: '', max: 1, conflict: 'REPLACE', roleIds: [] })">{{ key('add_group') }}</button></div>
          <div v-for="(group, index) in settings.groups" :key="index" class="nr-form-block">
            <div class="nr-form-grid is-three">
              <label class="nr-field"><span>{{ key('group_id') }}</span><input v-model.trim="group.id" required pattern="[a-z0-9][a-z0-9_\-]{0,31}" maxlength="32"></label>
              <label class="nr-field"><span>{{ key('max') }}</span><input v-model.number="group.max" type="number" required min="1" :max="Math.max(1, group.roleIds.length - 1)"></label>
              <label class="nr-field"><span>{{ key('conflict') }}</span><select v-model="group.conflict"><option value="REPLACE">{{ key('replace') }}</option><option value="REJECT">{{ key('reject') }}</option></select></label>
              <label class="nr-field is-full"><span>{{ key('items') }}</span><select v-model="group.roleIds" required multiple><option v-for="role in roleOptions" :key="role.id" :value="role.id">{{ role.name }}</option><option v-for="id in group.roleIds.filter(id => !roleOptions.some(role => role.id === id))" :key="id" :value="id">{{ id }}</option></select></label>
            </div>
            <button type="button" class="nr-button" @click="settings.groups.splice(index, 1)">{{ key('remove') }}</button>
          </div>
        </div>
        <div class="nr-form-block">
          <div class="role-tools"><h3>{{ key('prerequisites') }}</h3><button type="button" class="nr-button" :disabled="!roleOptions.length" @click="settings.rules.push({ roleId: '', condition: 'ALL', requires: [] })">{{ key('add_rule') }}</button></div>
          <div v-for="(rule, index) in settings.rules" :key="index" class="nr-form-block">
            <div class="nr-form-grid is-three">
              <label class="nr-field"><span>{{ key('role') }}</span><select v-model="rule.roleId" required><option value="">{{ key('choose') }}</option><option v-for="role in roleOptions" :key="role.id" :value="role.id">{{ role.name }}</option><option v-if="rule.roleId && !roleOptions.some(role => role.id === rule.roleId)" :value="rule.roleId">{{ rule.roleId }}</option></select></label>
              <label class="nr-field"><span>{{ key('condition') }}</span><select v-model="rule.condition"><option value="ALL">{{ key('all') }}</option><option value="ANY">{{ key('any') }}</option><option value="NONE">{{ key('none') }}</option></select></label>
              <label class="nr-field"><span>{{ key('prerequisites') }}</span><select v-model="rule.requires" required multiple><option v-for="role in data.roles.filter(role => role.id !== rule.roleId)" :key="role.id" :value="role.id">{{ role.name }}</option><option v-for="id in rule.requires.filter(id => !data.roles.some(role => role.id === id))" :key="id" :value="id">{{ id }}</option></select></label>
            </div>
            <button type="button" class="nr-button" @click="settings.rules.splice(index, 1)">{{ key('remove') }}</button>
          </div>
        </div>
        <div class="role-tools"><button type="submit" class="nr-button is-primary">{{ key('save') }}</button></div>
      </fieldset>
    </form>
  </DashboardSection>
</template>

<style scoped>
fieldset { border: 0; margin: 0; min-width: 0; padding: 0; }
.role-tools { display: flex; align-items: center; gap: 1rem; margin-block: .8rem; }
.nr-form-grid + button { margin-top: .8rem; }
</style>
