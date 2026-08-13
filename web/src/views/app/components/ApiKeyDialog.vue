<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { listApiKeys, createApiKey, deleteApiKey } from '@/api/app'
import type { ApiKey, App } from '@/types/app'
import { formatDateTime } from '@/utils/datetime'

const props = defineProps<{
  modelValue: boolean
  app: App | null
  /** 团队共享制：仅 owner 与 Admin 可增删 Key（与后端 10004 双保险）。 */
  canModify: boolean
}>()
const emit = defineEmits<{ 'update:modelValue': [boolean] }>()

const visible = computed({
  get: () => props.modelValue,
  set: (v: boolean) => emit('update:modelValue', v),
})

const keys = ref<ApiKey[]>([])
const loading = ref(false)
const creating = ref(false)
const newName = ref('')
/** 名称为空时禁用新建按钮——此前是点了静默无反应，用户完全看不出为什么（2026-08-13 修）。 */
const canCreate = computed(() => newName.value.trim().length > 0)
/** 刚创建出来的明文 token——**关闭对话框即丢失**，后端不保存明文。 */
const plaintext = ref<string | null>(null)

/** 对外调用地址。appKey 是公开标识不是密钥，可以直接展示。 */
const runUrl = computed(() =>
  props.app ? `${location.origin}/v1/apps/${props.app.appKey}/workflows/run` : '',
)

async function load() {
  if (!props.app) return
  loading.value = true
  try {
    keys.value = await listApiKeys(props.app.id)
  } finally {
    loading.value = false
  }
}

watch(
  () => [props.modelValue, props.app?.id],
  ([open]) => {
    if (open) {
      plaintext.value = null
      newName.value = ''
      void load()
    }
  },
  { immediate: true },
)

async function onCreate() {
  if (!props.app || !newName.value.trim()) return
  creating.value = true
  try {
    const created = await createApiKey(props.app.id, newName.value.trim())
    plaintext.value = created.token
    newName.value = ''
    await load()
  } finally {
    creating.value = false
  }
}

async function copy(text: string) {
  await navigator.clipboard.writeText(text)
  ElMessage.success('已复制')
}

/** 确认之后的实际删除。独立成函数便于测试绕过 ElMessageBox（jsdom 里不便驱动）。 */
async function doDelete(keyId: string) {
  if (!props.app) return
  await deleteApiKey(props.app.id, keyId)
  ElMessage.success('已删除')
  await load()
}

async function onDelete(key: ApiKey) {
  try {
    await ElMessageBox.confirm(
      `删除后使用这把 Key 的第三方调用会立即失败（401），且无法恢复。确定删除「${key.name}」？`,
      '删除 API 密钥',
      { type: 'warning' },
    )
  } catch {
    return // 用户取消
  }
  await doDelete(key.id)
}

defineExpose({ doDelete })
</script>

<template>
  <el-dialog v-model="visible" title="API 密钥" width="640px" data-test="api-key-dialog">
    <el-alert type="info" :closable="false" class="api-key__hint">
      <template #title>第三方系统凭密钥触发这个工作流</template>
      <div class="api-key__url">
        POST <code>{{ runUrl }}</code>
      </div>
      <div class="api-key__url">
        请求头 <code>Authorization: Bearer &lt;密钥&gt;</code>
      </div>
    </el-alert>

    <el-alert
      v-if="plaintext"
      type="success"
      :closable="false"
      class="api-key__plaintext"
      data-test="key-plaintext"
    >
      <template #title>密钥已创建——只显示这一次，关闭后无法再次查看</template>
      <div class="api-key__token">
        <code>{{ plaintext }}</code>
        <el-button size="small" data-test="key-copy" @click="copy(plaintext)">复制</el-button>
      </div>
    </el-alert>

    <div v-if="canModify" class="api-key__create">
      <el-input
        v-model="newName"
        data-test="key-name"
        placeholder="密钥用途，如「生产环境」"
        maxlength="50"
        class="api-key__name"
        @keyup.enter="onCreate"
      />
      <el-button
        type="primary"
        :loading="creating"
        :disabled="!canCreate"
        data-test="key-create"
        @click="onCreate"
      >
        新建密钥
      </el-button>
    </div>

    <el-table v-loading="loading" :data="keys" data-test="key-table" empty-text="还没有密钥">
      <el-table-column prop="name" label="名称" />
      <el-table-column label="密钥">
        <template #default="{ row }">
          <code>{{ (row as ApiKey).tokenPrefix }}…</code>
        </template>
      </el-table-column>
      <el-table-column label="创建时间">
        <template #default="{ row }">{{ formatDateTime((row as ApiKey).createTime) }}</template>
      </el-table-column>
      <el-table-column v-if="canModify" label="操作" width="90">
        <template #default="{ row }">
          <el-button
            size="small"
            type="danger"
            :data-test="`key-delete-${(row as ApiKey).id}`"
            @click="onDelete(row as ApiKey)"
            >删除</el-button
          >
        </template>
      </el-table-column>
    </el-table>

    <template #footer>
      <el-button @click="visible = false">关闭</el-button>
    </template>
  </el-dialog>
</template>

<style scoped lang="scss">
.api-key__hint,
.api-key__plaintext {
  margin-bottom: 12px;
}

.api-key__url {
  margin-top: 4px;
  word-break: break-all;
}

.api-key__token {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 6px;
  word-break: break-all;
}

.api-key__create {
  display: flex;
  gap: 8px;
  margin-bottom: 12px;
}

.api-key__name {
  max-width: 280px;
}
</style>
