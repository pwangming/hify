/** 应用类型（对齐后端 app.type）。本轮仅 chat 可创建。 */
export type AppType = 'chat' | 'workflow'

/** 应用启停状态。 */
export type AppStatus = 'enabled' | 'disabled'

/** 对话型运行配置（对齐后端 AppConfig，jsonb）。 */
export interface AppConfig {
  systemPrompt: string | null
  agentEnabled?: boolean
}

/** 应用视图（对齐后端 AppResponse）。id/modelId/ownerId 为 string（Long 序列化防精度丢失）。 */
export interface App {
  id: string
  name: string
  description: string | null
  type: AppType
  modelId: string | null
  modelName: string | null
  modelUsable: boolean
  config: AppConfig
  /** 绑定的知识库 ids（K4 起）。 */
  datasetIds: string[]
  /** Agent 启用的工具 ids（T2 起）。 */
  toolIds: string[]
  ownerId: string
  status: AppStatus
  /** 对外 API 路径里的公开随机标识（/v1/apps/{appKey}/**）。不是密钥，可展示。 */
  appKey: string
  createTime: string
  updateTime: string
}

/**
 * 应用对外 API Key（对齐后端 ApiKeyResponse）。
 * token 只在「新建」响应里有值，列表恒为 null——明文不落库，创建之后再也取不回来。
 */
export interface ApiKey {
  id: string
  name: string
  tokenPrefix: string
  token: string | null
  createTime: string
}

/** 创建/编辑共用表单。type 本轮固定 chat（api 层补）。modelId 选填（C1 起支持模型选择器）。 */
export interface AppForm {
  name: string
  description: string
  modelId: string | null
  config: AppConfig
  /** 绑定的知识库 ids（K4 起）。 */
  datasetIds: string[]
  /** Agent 启用的工具 ids（T2 起）。 */
  toolIds: string[]
}

/** 页码分页结果（对齐后端 PageResult）。total/page/size 后端以 string 下发（long 也序列化为 string）。 */
export interface PageResult<T> {
  list: T[]
  total: string
  page: string
  size: string
}
