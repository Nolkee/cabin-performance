<script setup>
import { computed, nextTick, onMounted, ref, watch } from 'vue'
import DataTable from './DataTable.vue'
import { categoryNames, formFields, labels, roles, sections, statusOptions, writeRoles } from './workspace.js'

const token = ref(sessionStorage.getItem('cabin-session') || '')
const user = ref(null)
const username = ref('')
const password = ref('')
const loginError = ref('')
const busy = ref(false)
const feedback = ref('')
const error = ref('')
const sectionKey = ref('dashboard')
const periods = ref([])
const organizations = ref([])
const dateChoice = ref('2025-03')
const base = ref('')
const team = ref('')
const qualification = ref('')
const status = ref('')
const categoryFilter = ref('')
const employeeFilter = ref('')
const updatedVersion = ref('')
const resultVersion = ref('')
const selectedVersion = ref('')
const availableVersions = ref([])
const pageIndex = ref(1)
const total = ref(0)
const items = ref([])
const summary = ref(null)
const trend = ref([])
const loading = ref(false)
const navOpen = ref(false)
const selection = ref(null)
const detailError = ref('')
const sourceItems = ref([])
const form = ref(null)
const values = ref({})
const importMode = ref('PREVIEW')
const upload = ref(null)
const importReport = ref(null)
const dialog = ref(null)
const lastTask = ref(null)
const pageSize = 20
let loadSerial = 0

const role = computed(() => user.value?.role_code)
const roleName = computed(() => roles[role.value] || '')
const navigation = computed(() => sections.filter(item => !item.roles || item.roles.includes(role.value)))
const groups = computed(() => [...new Set(navigation.value.map(item => item.group))])
const section = computed(() => sections.find(item => item.key === sectionKey.value))
const canAdd = computed(() => writeRoles[sectionKey.value]?.includes(role.value))
const dateScoped = computed(() => ['dashboard','results','result-versions','attendance','events','publications'].includes(sectionKey.value))
const formalOnly = computed(() => sectionKey.value === 'dashboard')
const cycle = computed(() => /-(H1|H2|Y)$/.test(dateChoice.value))
const canImport = computed(() => ['attendance','events','assignments'].includes(sectionKey.value) && ['TEAM_ASSISTANT','DEPT_REVIEWER'].includes(role.value)
  || sectionKey.value === 'employees' && ['DEPT_REVIEWER','SYSTEM_ADMIN'].includes(role.value))
const canExport = computed(() => ['employees','assignments','events','results'].includes(sectionKey.value))
const showScope = computed(() => ['dashboard','results','employees','attendance','events'].includes(sectionKey.value) && role.value !== 'EMPLOYEE')
const showEmployee = computed(() => ['results','assignments','attendance','events','appeals'].includes(sectionKey.value) && role.value !== 'EMPLOYEE')
const showStatus = computed(() => ['employees','assignments','events','publications','appeals'].includes(sectionKey.value))
const showCategory = computed(() => sectionKey.value === 'events')
const showVersionPicker = computed(() => sectionKey.value === 'results' && ['TEAM_ASSISTANT','TEAM_LEADER','DEPT_REVIEWER','AUDITOR'].includes(role.value))
const teamOptions = computed(() => organizations.value.filter(item => item.org_type === 'TEAM' && (!base.value || item.parent_id === base.value)
  && (user.value?.scope_type !== 'TEAM' || item.org_id === user.value.scope_id)))
const baseOptions = computed(() => {
  const actorTeam = organizations.value.find(item => item.org_id === user.value?.scope_id)
  return organizations.value.filter(item => item.org_type === 'BASE' && (user.value?.scope_type !== 'TEAM' || item.org_id === actorTeam?.parent_id))
})
const pageCount = computed(() => Math.max(1, Math.ceil(total.value / pageSize)))

function forget() {
  user.value = null
  token.value = ''
  sessionStorage.removeItem('cabin-session')
}

async function api(path, { method = 'GET', body, key } = {}) {
  const headers = {}
  if (token.value) headers.Authorization = 'Bearer ' + token.value
  if (method !== 'GET' && path !== 'auth/login') headers['Idempotency-Key'] = key || crypto.randomUUID()
  if (body && !(body instanceof FormData)) headers['Content-Type'] = 'application/json'
  const response = await fetch('/api/v1/' + path, {
    method, headers, body: body instanceof FormData ? body : body ? JSON.stringify(body) : undefined,
  })
  if (response.status === 204) return null
  const isJson = response.headers.get('content-type')?.includes('application/json')
  const data = isJson ? await response.json() : await response.text()
  if (!response.ok && data?.status !== 'REJECTED') {
    if (response.status === 401 && path !== 'auth/login') forget()
    throw new Error(data?.message || '请求失败（' + response.status + '）')
  }
  return data
}

function scopedQuery(paged = true) {
  const query = new URLSearchParams()
  if (paged) {
    query.set('page', pageIndex.value)
    query.set('page_size', pageSize)
  }
  if (dateScoped.value) query.set(cycle.value ? 'cycle_id' : 'period_id', dateChoice.value)
  if (showScope.value && base.value) query.set('base_id', base.value)
  if (showScope.value && team.value) query.set('team_id', team.value)
  if (showScope.value && qualification.value) query.set('qualification', qualification.value)
  if (showEmployee.value && employeeFilter.value.trim()) query.set('employee_id', employeeFilter.value.trim())
  if (showStatus.value && status.value) query.set('status', status.value)
  if (showCategory.value && categoryFilter.value) query.set('category', categoryFilter.value)
  if (sectionKey.value === 'results' && resultVersion.value) query.set('version_id', resultVersion.value)
  return query
}

async function load() {
  if (!user.value) return
  const serial = ++loadSerial
  const key = sectionKey.value
  loading.value = true
  error.value = ''
  try {
    const endpoint = key === 'results' && cycle.value ? 'results/aggregate' : key
    const response = await api(endpoint + '?' + scopedQuery(key !== 'dashboard'))
    if (serial !== loadSerial) return
    if (key === 'dashboard') {
      summary.value = response
      if (!cycle.value) loadTrend(serial)
    } else {
      items.value = response.items.map(item => {
        if (key === 'rules') return { ...item, rule_key: item.rule_id + '@' + item.rule_version }
        if (key === 'result-versions') return { ...item, period_label: item.period_id || item.cycle_id }
        return item
      })
      total.value = response.total
      selectedVersion.value = response.version_id || ''
      if (key === 'results' && showVersionPicker.value) loadVersions(serial)
    }
  } catch (failure) {
    if (serial === loadSerial) {
      summary.value = null
      items.value = []
      total.value = 0
      trend.value = []
      error.value = failure.message
    }
  } finally {
    if (serial === loadSerial) loading.value = false
  }
}

async function loadTrend(serial) {
  const horizon = periods.value.filter(month => month.period_id <= dateChoice.value).slice(-6)
  const query = scopedQuery(false)
  if (!horizon.length) return
  const values = await Promise.all(horizon.map(async month => {
    const parameters = new URLSearchParams(query)
    parameters.set('period_id', month.period_id)
    try {
      const result = await api('dashboard?' + parameters)
      return { period: month.period_id.slice(5), score: result.average_score, version: result.version_id }
    } catch {
      return { period: month.period_id.slice(5), score: null }
    }
  }))
  if (serial === loadSerial) trend.value = values
}

async function loadVersions(serial) {
  try {
    const param = (cycle.value ? 'cycle_id=' : 'period_id=') + encodeURIComponent(dateChoice.value) + '&page_size=100'
    const response = await api('result-versions?' + param)
    if (serial === loadSerial) availableVersions.value = response.items || []
  } catch {
    if (serial === loadSerial) availableVersions.value = []
  }
}

function drillToEvents(category) {
  sectionKey.value = 'events'
  pageIndex.value = 1
  status.value = 'APPROVED'
  categoryFilter.value = category
  employeeFilter.value = ''
  feedback.value = ''
  if (cycle.value) dateChoice.value = periods.value.at(-1)?.period_id || '2025-03'
  load()
}

function drillToMonth(monthSuffix) {
  const match = periods.value.find(p => p.period_id.endsWith('-' + monthSuffix))
  if (match && match.period_id !== dateChoice.value) dateChoice.value = match.period_id
}

async function start() {
  const [months, org] = await Promise.all([api('periods?page_size=100'), api('organizations?page_size=100')])
  periods.value = months.items
  organizations.value = org.items
  if (!periods.value.some(item => item.period_id === dateChoice.value)) dateChoice.value = periods.value.at(0)?.period_id || dateChoice.value
  await load()
}

async function login() {
  loginError.value = ''
  busy.value = true
  try {
    const session = await api('auth/login', { method: 'POST', body: { username: username.value, password: password.value } })
    token.value = session.access_token
    sessionStorage.setItem('cabin-session', token.value)
    user.value = session.user ?? await api('auth/me')
    password.value = ''
    await start()
  } catch (failure) {
    loginError.value = failure.message
    if (!user.value) forget()
  } finally {
    busy.value = false
  }
}

async function logout() {
  try {
    await api('auth/logout', { method: 'POST' })
  } finally {
    forget()
    changeSection('dashboard')
  }
}

function changeSection(key) {
  if (sectionKey.value === key && user.value) return
  sectionKey.value = key
  navOpen.value = false
  pageIndex.value = 1
  items.value = []
  total.value = 0
  status.value = ''
  categoryFilter.value = ''
  employeeFilter.value = ''
  resultVersion.value = ''
  selectedVersion.value = ''
  availableVersions.value = []
  if (cycle.value && ['attendance','events','publications'].includes(key)) dateChoice.value = '2025-03'
  feedback.value = ''
  load()
}

function refresh() {
  pageIndex.value = 1
  load()
}

function paginate(delta) {
  pageIndex.value = Math.max(1, Math.min(pageCount.value, pageIndex.value + delta))
  load()
}

function localNow() {
  return new Date(Date.now() + 8 * 60 * 60 * 1000).toISOString().slice(0, 16)
}

function initializeFields(fields, initial) {
  const entries = {}
  for (const field of fields) {
    const current = initial[field.name]
    entries[field.name] = current == null ? '' : field.type === 'datetime-local' ? String(current).slice(0, 16) : current
  }
  return entries
}

async function showDialog() {
  await nextTick()
  if (!dialog.value.open) dialog.value.showModal()
}

function setForm(title, fields, initial, execute) {
  detailError.value = ''
  importReport.value = null
  form.value = { title, fields, execute }
  values.value = initializeFields(fields, initial)
  showDialog()
}

function close() {
  dialog.value?.close()
}

function resetDialog() {
  selection.value = null
  form.value = null
  detailError.value = ''
  sourceItems.value = []
  upload.value = null
  importReport.value = null
}

async function openRecord(item) {
  selection.value = item
  form.value = null
  detailError.value = ''
  sourceItems.value = []
  await showDialog()
  if (sectionKey.value === 'results') {
    try {
      const result = await api('results/' + encodeURIComponent(item.result_id) + '/sources?page_size=100')
      if (selection.value?.result_id === item.result_id) sourceItems.value = result.items
    } catch (failure) {
      detailError.value = failure.message
    }
  }
}

function valuesForRequest() {
  const request = {}
  for (const field of form.value.fields) {
    const value = values.value[field.name]
    if (field.type === 'datetime-local' && value) request[field.name] = value + ':00+08:00'
    else if (field.type === 'number' && value !== '') request[field.name] = Number(value)
    else request[field.name] = value
  }
  return request
}

async function saveForm() {
  detailError.value = ''
  busy.value = true
  try {
    const outcome = await form.value.execute(valuesForRequest())
    if (outcome?.keepOpen) return
    feedback.value = outcome?.message || '操作已完成'
    close()
    await load()
  } catch (failure) {
    detailError.value = failure.message
  } finally {
    busy.value = false
  }
}

function createOrEdit(item = null) {
  const kind = sectionKey.value
  selection.value = null
  let fields = formFields[kind]
  if (kind === 'users') fields = fields.filter(field => item ? field.name !== 'password' : field.name !== 'status')
  const initial = item || { status: 'ACTIVE', qualification: 'CREW', position_code: 'CREW', rule_version: '1.0', source_type: 'NOTICE' }
  setForm((item ? '维护' : '新增') + section.value.name, fields, initial, incoming => {
    if (item) {
      incoming.expected_version = item.version
      if (kind === 'assignments') incoming.assignment_id = item.assignment_id
      return api(kind + '/' + encodeURIComponent(item[section.value.id]), { method: 'PUT', body: incoming })
    }
    return api(kind, { method: 'POST', body: incoming })
  })
}

function calculate() {
  setForm('发起绩效核算', formFields.calculate, {
    period_id: dateChoice.value,
    scope_type: user.value.scope_type === 'TEAM' ? 'TEAM' : base.value ? 'BASE' : 'ALL',
    scope_id: user.value.scope_type === 'TEAM' ? user.value.scope_id : base.value || 'CO-SIM',
  }, async input => {
    const { period_id, monthly_version_ids, ...scope } = input
    const isCycle = /-(H1|H2|Y)$/.test(period_id)
    const request = isCycle ? { ...scope, cycle_id: period_id, monthly_version_ids: monthly_version_ids.split(/[\s,，]+/).filter(Boolean) }
      : { ...scope, period_id, rule_set_version: 'CABIN-1.1' }
    const result = await api('calculations/' + (isCycle ? 'aggregate' : 'monthly'), { method: 'POST', body: request })
    lastTask.value = result
    pollTask(result.task_id)
    return { message: '核算任务已提交' }
  })
}

async function pollTask(id) {
  for (let count = 0; count < 24 && lastTask.value?.task_id === id; count += 1) {
    await new Promise(resolve => setTimeout(resolve, 750))
    try {
      lastTask.value = await api('calculations/' + id)
      if (['SUCCEEDED','FAILED'].includes(lastTask.value.status)) {
        if (lastTask.value.status === 'SUCCEEDED') {
          updatedVersion.value = lastTask.value.version_id
          await load()
        }
        return
      }
    } catch (failure) {
      feedback.value = failure.message
      return
    }
  }
}

function actions(item) {
  if (!item) return []
  const kind = sectionKey.value
  const state = item.status
  const r = role.value
  const assistant = r === 'TEAM_ASSISTANT' || r === 'DEPT_REVIEWER'
  const leader = r === 'TEAM_LEADER' || r === 'DEPT_REVIEWER'
  const editable = ['DRAFT','REJECTED'].includes(state)
  const list = []
  const add = (name, callback) => list.push({ name, callback })
  const path = kind + '/' + encodeURIComponent(item[section.value.id])
  const send = (action, fields, initial = {}, extra = {}) => {
    add(action.label, () => setForm(action.label, fields, initial, input =>
      api(action.path || path + '/' + action.name, { method: 'POST', body: { ...input, expected_version: item.version, ...extra } })))
  }
  const review = (label, action, extra = {}) => send({ label, name: action }, formFields.review, { decision: 'APPROVE' }, extra)
  if (canAdd.value && ['employees','organizations','users'].includes(kind)) add('维护记录', () => createOrEdit(item))
  if (['events','assignments'].includes(kind)) {
    const extra = kind === 'events' ? { revision_id: item.revision_id } : {}
    if (assistant && editable) {
      add('编辑草稿', () => createOrEdit(item))
      send({ label: '提交审核', name: 'submit' }, formFields.note, {}, extra)
    }
    if (leader && state === 'SUBMITTED') review('审核', 'review', extra)
    const canCancel = kind === 'assignments' && state !== 'CANCELLED' && (leader
      || (r === 'TEAM_ASSISTANT' && state !== 'APPROVED' && item.created_by === user.value?.user_id))
    if (canCancel) send({ label: '取消派驻', name: 'cancel' }, formFields.note)
    if (kind === 'events' && assistant && state === 'APPROVED') {
      add('发起事件更正', () => setForm('更正奖惩事件', [...formFields.events, ...formFields.correction], item, input => {
        const { reason, appeal_id, ...replacement } = input
        return api(path + '/corrections', { method: 'POST', body: { reason, appeal_id, replacement, expected_version: item.version } })
      }))
    }
  }
  if (kind === 'attendance') {
    if (assistant && item.correction_status !== 'PENDING_REVIEW') {
      add('发起考勤更正', () => setForm('更正月度考勤', [...formFields.attendance, ...formFields.correction], item, input => {
        const { reason, appeal_id, ...replacement } = input
        return api(path + '/corrections', { method: 'POST', body: { reason, appeal_id, replacement, expected_version: item.version } })
      }))
    }
    if (leader && item.correction_status === 'PENDING_REVIEW') review('复核考勤更正', 'review')
  }
  if (kind === 'result-versions') {
    add('查看本版积分', () => {
      const period = item.period_id || item.cycle_id
      close()
      sectionKey.value = 'results'
      pageIndex.value = 1
      status.value = ''
      categoryFilter.value = ''
      employeeFilter.value = ''
      feedback.value = ''
      dateChoice.value = period
      resultVersion.value = item.version_id
      load()
    })
    if (r === 'TEAM_LEADER' && ['CALCULATED','PRE_REVIEWED'].includes(state) && item.period_id) {
      send({ label: '队伍预审', path: 'reviews/' + item.version_id + '/pre-review' }, formFields.review, { decision: 'APPROVE' })
    }
    if (r === 'DEPT_REVIEWER' && state === 'PRE_REVIEWED' && item.period_id) {
      send({ label: '部门终审', path: 'reviews/' + item.version_id + '/final-review' }, formFields.review, { decision: 'APPROVE' })
    }
    if (r === 'DEPT_REVIEWER' && state === 'APPROVED' && item.period_id) {
      send({ label: '发布 48 小时公示', path: 'publications' }, formFields.publish, { start_at: localNow() }, {
        period_id: item.period_id, scope_type: item.scope_type, scope_id: item.scope_id, version_id: item.version_id,
      })
    }
  }
  if (kind === 'publications' && r === 'EMPLOYEE' && state === 'PUBLICIZED') {
    send({ label: '提出本人申诉', path: 'appeals' }, formFields.appeal, {}, { publication_id: item.publication_id })
  }
  if (kind === 'publications' && r === 'DEPT_REVIEWER' && state === 'PUBLICIZED') send({ label: '归档公示', name: 'finalize' }, [])
  if (kind === 'appeals' && r === 'TEAM_LEADER' && state === 'SUBMITTED') send({ label: '记录调查', name: 'investigate' }, formFields.investigation)
  if (kind === 'appeals' && r === 'DEPT_REVIEWER' && state === 'INVESTIGATING') send({ label: '作出决定', name: 'decision' }, formFields.decision, { decision: 'ACCEPT' })
  return list
}

function beginImport() {
  importMode.value = 'PREVIEW'
  upload.value = null
  const kind = sectionKey.value
  setForm('导入 ' + section.value.name, [], {}, async () => {
    if (!upload.value) throw new Error('请选择 CSV 文件')
    const data = new FormData()
    data.append('file', upload.value)
    data.append('mode', importMode.value)
    importReport.value = await api('imports/' + kind, { method: 'POST', body: data })
    if (importReport.value.status === 'COMMITTED') await load()
    return { keepOpen: true }
  })
}

async function exportData() {
  feedback.value = ''
  try {
    const filters = Object.fromEntries(scopedQuery(false))
    if (sectionKey.value === 'results' && selectedVersion.value) filters.version_id = selectedVersion.value
    const task = await api('exports/' + sectionKey.value, { method: 'POST', body: { format: 'CSV', filters } })
    const csv = await api(task.download_url.slice('/api/v1/'.length))
    const url = URL.createObjectURL(new Blob([csv], { type: 'text/csv;charset=utf-8' }))
    const link = document.createElement('a')
    link.href = url
    link.download = sectionKey.value + '.csv'
    link.click()
    setTimeout(() => URL.revokeObjectURL(url), 1000)
    feedback.value = 'CSV 已导出'
  } catch (failure) {
    feedback.value = failure.message
  }
}

function displayValue(value) {
  if (value == null || value === '') return '—'
  if (typeof value === 'boolean') return value ? '是' : '否'
  if (typeof value === 'object') return JSON.stringify(value, null, 2)
  return String(value)
}

function trendHeight(score) {
  const scored = trend.value.map(month => Number(month.score)).filter((score, index) => trend.value[index].score !== null)
  if (score === null || !scored.length) return '0%'
  const maximum = Math.max(...scored)
  const minimum = Math.min(...scored) - 1
  return 25 + (Number(score) - minimum) / (maximum - minimum) * 65 + '%'
}

watch(dateChoice, refresh)
watch(resultVersion, refresh)
watch(base, () => { team.value = '' })
onMounted(async () => {
  if (!token.value) return
  try {
    user.value = await api('auth/me')
    await start()
  } catch (failure) {
    if (user.value) error.value = failure.message
    else forget()
  }
})
</script>

<template>
  <main v-if="!user" class="login-shell">
    <section class="login-intro" aria-label="云岚航空">
      <div class="brand"><span class="brand-mark" aria-hidden="true">✈</span><div><strong>云岚航空</strong><small>客舱协同</small></div></div>
      <div><p class="login-kicker">云岚航空 · 乘务运营</p><h1>客舱人员绩效<br>与协同管理系统</h1><p>考勤、奖惩、绩效审核与公示申诉统一办理。</p></div>
      <small>课程模拟环境 · CABIN-1.1</small>
    </section>
    <section class="login-panel">
      <form class="login-form" @submit.prevent="login">
        <h2>登录工作台</h2><p>使用已初始化的模拟账号登录。</p>
        <label>用户名<input v-model="username" autocomplete="username" required autofocus></label>
        <label>密码<input v-model="password" type="password" autocomplete="current-password" required></label>
        <p v-if="loginError" class="error" role="alert">{{ loginError }}</p>
        <button class="primary" :disabled="busy">{{ busy ? '登录中…' : '登录' }}</button>
      </form>
    </section>
  </main>
  <div v-else class="shell">
    <aside class="sidebar" :class="{ open: navOpen }" aria-label="导航">
      <div class="brand"><span class="brand-mark" aria-hidden="true">✈</span><div><strong>云岚航空</strong><small>客舱协同</small></div></div>
      <nav aria-label="业务模块">
        <div v-for="group in groups" :key="group" class="nav-group">
          <p>{{ group }}</p>
          <button v-for="entry in navigation.filter(item => item.group === group)" :key="entry.key"
            :aria-current="sectionKey === entry.key ? 'page' : undefined" @click="changeSection(entry.key)">
            <span aria-hidden="true">{{ entry.icon }}</span>{{ entry.name }}
          </button>
        </div>
      </nav>
      <div class="sidebar-foot">CABIN-1.1 <span>课程模拟环境</span></div>
    </aside>

    <div class="main-shell">
      <header class="topbar">
        <button class="secondary menu-button" type="button" :aria-expanded="navOpen" @click="navOpen = !navOpen">菜单</button>
        <p><span>乘务运营</span><span aria-hidden="true"> / </span>{{ section.name }}</p>
        <div class="profile"><span class="avatar" aria-hidden="true">{{ roleName.slice(0, 1) }}</span><div><strong>{{ roleName }}</strong><small>{{ user.username }}</small></div></div>
        <button class="text-button logout" @click="logout">退出</button>
      </header>

      <main class="content">
        <div class="heading">
          <div><h1>{{ section.name }}</h1>
            <p v-if="sectionKey === 'dashboard'">查看当前授权范围的正式绩效、等级分布与业务待办。</p>
            <p v-else-if="sectionKey === 'results'">按月份或周期查看排名与计分依据。</p>
            <p v-else-if="sectionKey === 'result-versions'">查询核算任务和版本，推进预审、终审及公示。</p>
          </div>
          <div class="actions">
            <button v-if="canExport" class="secondary" @click="exportData">导出 CSV</button>
            <button v-if="canImport" class="secondary" @click="beginImport">导入 CSV</button>
            <button v-if="canAdd" class="primary" @click="createOrEdit()">新增</button>
            <button v-if="sectionKey === 'result-versions' && ['TEAM_ASSISTANT','DEPT_REVIEWER'].includes(role)" class="primary" @click="calculate">发起核算</button>
          </div>
        </div>

        <form class="filters" @submit.prevent="refresh" v-if="dateScoped || showScope || showEmployee || showStatus">
          <label v-if="dateScoped">考核周期<select v-model="dateChoice">
            <option v-for="month in periods" :key="month.period_id" :value="month.period_id">{{ month.period_id }}</option>
            <template v-if="['dashboard','results','result-versions'].includes(sectionKey)">
              <option value="2025-H1">2025 上半年</option><option value="2025-H2">2025 下半年</option><option value="2025-Y">2025 年度</option>
            </template>
          </select></label>
          <template v-if="showScope">
            <label>基地<select v-model="base"><option value="">全部授权基地</option><option v-for="org in baseOptions" :key="org.org_id" :value="org.org_id">{{ org.org_name }}</option></select></label>
            <label>队别<select v-model="team"><option value="">全部授权队别</option><option v-for="org in teamOptions" :key="org.org_id" :value="org.org_id">{{ org.org_name }}</option></select></label>
            <label>资格<select v-model="qualification"><option value="">全部资格</option><option v-for="value in ['MANAGER','CABIN','CREW','PROBATION','TRAINEE']" :key="value">{{ value }}</option></select></label>
          </template>
          <label v-if="showEmployee">员工编号<input v-model="employeeFilter" placeholder="SIM-E0001"></label>
          <label v-if="showCategory">事件类别<select v-model="categoryFilter"><option value="">全部类别</option><option v-for="(label, code) in categoryNames" :key="code" :value="code">{{ label }}</option></select></label>
          <label v-if="showStatus">状态筛选<select v-model="status"><option value="">全部状态</option><option v-for="[code, label] in (statusOptions[sectionKey] || [])" :key="code" :value="code">{{ label }} ({{ code }})</option></select></label>
          <label v-if="showVersionPicker && availableVersions.length">结果版本<select v-model="resultVersion"><option value="">最新正式版本</option><option v-for="v in availableVersions" :key="v.version_id" :value="v.version_id">v{{ v.result_version }} · {{ v.scope_id }} · {{ v.status }}</option></select></label>
          <button class="secondary filter-button">查询</button>
        </form>

        <p v-if="error" class="error" role="alert">{{ error }}</p>
        <p v-if="feedback" class="notice" role="status">{{ feedback }}</p>
        <p v-if="lastTask && sectionKey === 'result-versions'" class="notice" role="status">
          核算任务 {{ lastTask.status }} · {{ lastTask.task_id }}<template v-if="lastTask.failure_message"> · {{ lastTask.failure_message }}</template>
          <span v-if="updatedVersion" class="muted">　运行版本 {{ updatedVersion }}</span>
        </p>

        <template v-if="sectionKey === 'dashboard' && summary">
          <div class="metrics">
            <article class="metric"><span>参评人数</span><strong>{{ summary.participant_count }} <small>人</small></strong></article>
            <article class="metric"><span>平均绩效</span><strong>{{ summary.average_score ?? '—' }} <small>分</small></strong></article>
            <article v-if="role !== 'EMPLOYEE'" class="metric"><span>待审核事件</span><strong>{{ summary.pending_events }} <small>条</small></strong></article>
            <article v-if="role !== 'EMPLOYEE'" class="metric"><span>待处理申诉</span><strong>{{ summary.pending_appeals }} <small>件</small></strong></article>
            <article v-if="role !== 'EMPLOYEE'" class="metric"><span>当前派驻</span><strong>{{ summary.assigned_employee_count }} <small>人</small></strong></article>
          </div>
          <div class="insights">
            <section class="panel">
              <div class="panel-heading"><h2>等级分布</h2><p>{{ dateChoice }} · 正式结果</p></div>
              <div class="grade-row clickable-row" v-for="(count, grade) in summary.grade_counts" :key="grade" @click="changeSection('results')" title="点击查看绩效明细">
                <strong>{{ grade }}</strong><div class="bar-track"><div class="bar" :class="'grade-' + grade" :style="{width: (count / Math.max(summary.participant_count, 1) * 100) + '%'}"></div></div><span>{{ count }} 人</span>
              </div>
            </section>
            <section v-if="!cycle" class="panel">
              <div class="panel-heading"><h2>月度均分趋势</h2><p>各月最新正式版本</p></div>
              <div class="trend"><div v-for="month in trend" :key="month.period" class="trend-column clickable-row" :title="'切换到 ' + month.period + ' 月 · ' + (month.version || '')" @click="drillToMonth(month.period)">
                <span>{{ month.score ?? '—' }}</span><div><i :style="{height: trendHeight(month.score)}"></i></div><small>{{ month.period }} 月</small>
              </div></div>
            </section>
            <section v-if="role !== 'EMPLOYEE'" class="panel">
              <div class="panel-heading"><h2>已计分事件（仅已审核）</h2><p>当前绩效版本 · 点击类别下钻明细</p></div>
              <div v-for="(count, name) in summary.event_category_counts" :key="name" class="category-row clickable-row" @click="drillToEvents(name)"><span>{{ categoryNames[name] ?? name }}</span><strong>{{ count }} 条</strong></div>
              <p v-if="!Object.keys(summary.event_category_counts).length" class="muted">当前版本无计分事件</p>
            </section>
          </div>
          <div class="report-footer"><span>结果版本 {{ summary.version_id }} · 刷新于 {{ summary.refreshed_at }}</span><button class="text-button" @click="changeSection('results')">查看绩效明细 →</button></div>
        </template>

        <section v-else-if="section.columns" class="panel list-panel" :aria-busy="loading">
          <div class="panel-heading table-heading"><h2>{{ section.name }}</h2><span class="muted">共 {{ total }} 条</span></div>
          <p v-if="selectedVersion && sectionKey === 'results'" class="version-line">结果版本 {{ selectedVersion }}</p>
          <DataTable :title="section.name" :columns="section.columns" :rows="items" :row-key="section.id" @open="openRecord" />
          <div class="pagination" aria-label="分页"><button class="secondary" :disabled="pageIndex <= 1" @click="paginate(-1)">上一页</button>
            <span>第 {{ pageIndex }} / {{ pageCount }} 页</span><button class="secondary" :disabled="pageIndex >= pageCount" @click="paginate(1)">下一页</button></div>
        </section>
        <p v-else-if="loading" role="status" class="notice">正在加载绩效数据…</p>
      </main>
    </div>

    <dialog ref="dialog" class="dialog" aria-labelledby="dialog-title" @close="resetDialog">
      <div class="dialog-head"><h2 id="dialog-title">{{ form?.title || section.name + '详情' }}</h2><button class="secondary" type="button" @click="close">关闭</button></div>
      <p v-if="detailError" role="alert" class="error">{{ detailError }}</p>
      <form v-if="form" class="record-form" @submit.prevent="saveForm">
        <template v-if="form.title.startsWith('导入 ')">
          <label>CSV 文件<input type="file" accept=".csv,text/csv" @change="upload = $event.target.files[0]" required></label>
          <label>导入方式<select v-model="importMode"><option value="PREVIEW">预览并校验</option><option value="COMMIT">提交导入</option></select></label>
          <div v-if="importReport" class="wide notice" role="status">批次 {{ importReport.status }} · {{ importReport.total_rows }} 行
            <ul v-if="importReport.errors?.length"><li v-for="issue in importReport.errors" :key="issue.row_number">第 {{ issue.row_number }} 行 · {{ issue.code }} · {{ issue.message }}</li></ul>
          </div>
        </template>
        <label v-for="field in form.fields" :key="field.name" :class="{ wide: field.type === 'textarea' }">{{ field.label }}
          <select v-if="field.type === 'select'" v-model="values[field.name]"><option value="">请选择</option><option v-for="option in field.options" :key="option">{{ option }}</option></select>
          <textarea v-else-if="field.type === 'textarea'" v-model="values[field.name]" rows="3"></textarea>
          <input v-else v-model="values[field.name]" :type="field.type">
        </label>
        <button class="primary wide" :disabled="busy">{{ busy ? '处理中…' : '确认' }}</button>
      </form>
      <template v-else-if="selection">
        <dl class="detail-grid">
          <div v-for="(value, key) in selection" :key="key"><dt>{{ labels[key] || key }}</dt><dd :class="{ formatted: typeof value === 'object' && value != null }">{{ displayValue(value) }}</dd></div>
        </dl>
        <section v-if="sectionKey === 'results'" class="sources"><h3>计分来源</h3>
          <ul><li v-for="source in sourceItems" :key="source.source_type + source.source_id"><strong>{{ source.points ?? '—' }}</strong><span>{{ source.explanation }}<small>{{ source.source_id }} · {{ source.source_revision }}</small></span></li></ul>
        </section>
        <div class="dialog-actions"><button v-for="action in actions(selection)" :key="action.name" class="secondary" @click="action.callback">{{ action.name }}</button></div>
      </template>
    </dialog>
  </div>
</template>
