package com.hify.app.api;

import java.util.Optional;

/**
 * app 模块对外门面。签名只用 api/dto + JDK 类型。
 */
public interface AppFacade {

    /**
     * 取一个「可发起对话」的应用视图。可运行 = 应用存在 + type=chat + status=enabled + 已绑定 modelId。
     * 任一不满足返回 {@link Optional#empty()}；调用方据空抛自身错误码（conversation 抛 17001）。
     * 注意：本方法不校验模型是否可用（供应商启停由 conversation 经 ProviderFacade.getChatClient 校验，抛 12002）。
     */
    Optional<AppRuntimeView> findRunnableChatApp(Long appId);

    /**
     * 取一个「工作流应用」视图：应用存在（未删）且 type=workflow 才有值，<b>不过滤启停</b>——
     * enabled 原样透传，草稿编辑不看启停、触发运行由 workflow 侧拒绝 disabled。
     */
    Optional<WorkflowAppView> findWorkflowApp(Long appId);

    /**
     * 按对外公开标识（{@code appKey}）定位应用，返回内部自增 id；不存在或已软删返回
     * {@link Optional#empty()}。
     *
     * <p>用途：对外 API {@code /v1/apps/{appKey}/**} 的调用方（workflow 模块）在鉴权通过后，
     * 用它把路径里的随机标识换成内部 appId，再走既有的站内业务方法。
     * appKey 是公开标识不是密钥——身份由 Header 里的 API Key 证明，鉴权已在安全过滤器完成，
     * 本方法只做定位、不做任何权限判断。
     */
    Optional<Long> findAppIdByKey(String appKey);
}
