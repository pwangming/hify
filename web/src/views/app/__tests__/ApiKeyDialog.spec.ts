import { describe, it, expect, beforeEach, vi } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import { listApiKeys, createApiKey, deleteApiKey } from '@/api/app'
import type { App } from '@/types/app'
import ApiKeyDialog from '@/views/app/components/ApiKeyDialog.vue'

vi.mock('@/api/app', () => ({
  listApiKeys: vi.fn(),
  createApiKey: vi.fn(),
  deleteApiKey: vi.fn(),
}))

globalThis.ResizeObserver = class {
  observe() {}
  unobserve() {}
  disconnect() {}
} as unknown as typeof ResizeObserver

const WF: App = {
  id: '8',
  name: '工单流',
  description: null,
  type: 'workflow',
  modelId: null,
  modelName: null,
  modelUsable: false,
  config: { systemPrompt: null, agentEnabled: false },
  datasetIds: [],
  toolIds: [],
  ownerId: '7',
  status: 'enabled',
  appKey: '0123456789abcdef0123456789abcdef',
  createTime: '2026-08-13T10:00:00+08:00',
  updateTime: '2026-08-13T10:00:00+08:00',
}

const EXISTING = {
  id: '99',
  name: '生产环境',
  tokenPrefix: 'hfy_abcdefgh',
  token: null,
  createTime: '2026-08-13T10:00:00+08:00',
}

function mountDialog(canModify = true) {
  return mount(ApiKeyDialog, {
    props: { modelValue: true, app: WF, canModify },
    global: { plugins: [ElementPlus] },
    attachTo: document.body,
  })
}

describe('ApiKeyDialog', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(listApiKeys).mockResolvedValue([EXISTING])
    // jsdom 的 navigator.clipboard 只有 getter，Object.assign 会抛——必须 defineProperty
    Object.defineProperty(navigator, 'clipboard', {
      value: { writeText: vi.fn().mockResolvedValue(undefined) },
      configurable: true,
    })
  })

  it('打开时加载列表，只显示前缀不显示明文', async () => {
    const wrapper = mountDialog()
    await flushPromises()

    expect(listApiKeys).toHaveBeenCalledWith('8')
    const text = wrapper.text()
    expect(text).toContain('hfy_abcdefgh')
    expect(text).toContain('生产环境')
  })

  it('展示对外调用地址，含 appKey', async () => {
    const wrapper = mountDialog()
    await flushPromises()

    expect(wrapper.text()).toContain('/v1/apps/0123456789abcdef0123456789abcdef/workflows/run')
  })

  it('新建后展示明文 token，且可复制', async () => {
    vi.mocked(createApiKey).mockResolvedValue({
      id: '100',
      name: '新键',
      tokenPrefix: 'hfy_zzzzzzzz',
      token: 'hfy_zzzzzzzzTHEFULLTOKEN',
      createTime: '2026-08-13T11:00:00+08:00',
    })
    const wrapper = mountDialog()
    await flushPromises()

    await wrapper.find('[data-test="key-name"]').setValue('新键')
    await wrapper.find('[data-test="key-create"]').trigger('click')
    await flushPromises()

    expect(createApiKey).toHaveBeenCalledWith('8', '新键')
    expect(wrapper.text()).toContain('hfy_zzzzzzzzTHEFULLTOKEN')
    expect(wrapper.text()).toContain('只显示这一次')

    await wrapper.find('[data-test="key-copy"]').trigger('click')
    expect(navigator.clipboard.writeText).toHaveBeenCalledWith('hfy_zzzzzzzzTHEFULLTOKEN')
  })

  // 此前这条断言的是「点了不发请求」——那把「静默无反应」这个 bug 固化成了契约：
  // 用户点了按钮什么都没发生、也看不出为什么（2026-08-13 真机复现）。
  // 正确的契约是：名称为空时按钮**禁用**，用户一眼看出要先填名字。
  it('名称为空时新建按钮禁用', async () => {
    const wrapper = mountDialog()
    await flushPromises()

    expect(wrapper.find('[data-test="key-create"]').attributes('disabled')).toBeDefined()

    await wrapper.find('[data-test="key-name"]').setValue('填了名字')
    await flushPromises()
    expect(wrapper.find('[data-test="key-create"]').attributes('disabled')).toBeUndefined()
  })

  it('只填空白字符仍然禁用', async () => {
    const wrapper = mountDialog()
    await flushPromises()

    await wrapper.find('[data-test="key-name"]').setValue('   ')
    await flushPromises()
    expect(wrapper.find('[data-test="key-create"]').attributes('disabled')).toBeDefined()
  })

  it('无修改权限时不显示新建与删除', async () => {
    const wrapper = mountDialog(false)
    await flushPromises()

    expect(wrapper.find('[data-test="key-create"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="key-delete-99"]').exists()).toBe(false)
  })

  it('删除走二次确认后调接口并刷新列表', async () => {
    vi.mocked(deleteApiKey).mockResolvedValue(undefined)
    const wrapper = mountDialog()
    await flushPromises()

    // ElMessageBox 在 jsdom 里不便驱动，直接调组件暴露的处理函数验证「确认后」的行为
    await (wrapper.vm as unknown as { doDelete: (id: string) => Promise<void> }).doDelete('99')
    await flushPromises()

    expect(deleteApiKey).toHaveBeenCalledWith('8', '99')
    expect(listApiKeys).toHaveBeenCalledTimes(2)
  })
})
