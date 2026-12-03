<script setup>
defineProps({
  title: { type: String, required: true },
  columns: { type: Array, required: true },
  rows: { type: Array, required: true },
  rowKey: { type: String, required: true },
  empty: { type: String, default: '当前筛选下没有记录' },
})
defineEmits(['open'])

const states = {
  ACTIVE: '在用', INACTIVE: '停用', DISABLED: '禁用', DRAFT: '草稿',
  SUBMITTED: '待审核', APPROVED: '已通过', REJECTED: '已驳回',
  CANCELLED: '已取消', CALCULATED: '待预审', PRE_REVIEWED: '已预审',
  PUBLICIZED: '已公示', FINALIZED: '已归档', SUPERSEDED: '已替代', STALE: '来源过期',
  INVESTIGATING: '调查中', CORRECTION_PENDING: '待更正',
  RECALC_PENDING: '待复算', RESOLVED: '已结案', PENDING_REVIEW: '待复核',
  NONE: '无更正', SUCCEEDED: '已完成', RUNNING: '执行中', FAILED: '失败',
  PARTICIPATING: '参评', NOT_PARTICIPATING: '未参评',
}
</script>

<template>
  <div class="table-frame" role="region" :aria-label="title" tabindex="0">
    <table>
      <thead><tr>
        <th v-for="[key, label] in columns" :key="key" scope="col">{{ label }}</th>
        <th scope="col">操作</th>
      </tr></thead>
      <tbody>
        <tr v-for="item in rows" :key="item[rowKey]">
          <template v-for="([key], index) in columns" :key="key">
            <th v-if="index === 0" scope="row">{{ item[key] ?? '—' }}</th>
            <td v-else>
              <span v-if="typeof item[key] === 'boolean'">{{ item[key] ? '是' : '否' }}</span>
              <span v-else-if="states[item[key]]" class="tag">{{ states[item[key]] }}</span>
              <span v-else>{{ item[key] ?? '—' }}</span>
            </td>
          </template>
          <td><button class="text-button" type="button" @click="$emit('open', item)">查看</button></td>
        </tr>
        <tr v-if="!rows.length"><td :colspan="columns.length + 1" class="empty-cell">{{ empty }}</td></tr>
      </tbody>
    </table>
  </div>
</template>
