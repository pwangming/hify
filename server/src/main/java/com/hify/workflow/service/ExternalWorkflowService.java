package com.hify.workflow.service;

import com.hify.app.api.AppFacade;
import com.hify.common.exception.BizException;
import com.hify.common.exception.CommonError;
import com.hify.infra.security.CurrentUser;
import com.hify.workflow.dto.ExternalRunResponse;
import com.hify.workflow.dto.RunResponse;
import com.hify.workflow.entity.WorkflowRun;
import com.hify.workflow.mapper.WorkflowRunMapper;
import org.springframework.stereotype.Service;

import java.util.Map;

/**
 * 对外 API 的工作流触发与查询（spec 2026-08-13-external-api-design.md §4.2）。
 *
 * <p>本类是<b>薄适配层</b>，只做三件事：把路径里的 {@code appKey} 换成内部 {@code appId}、
 * 转调既有的 {@link WorkflowRunService}、把站内视图裁剪成对外视图。
 * 配额检查、图校验、必填入参、状态机收尾全部由 {@code WorkflowRunService.run} 白拿——
 * 它一个字都没改，对外链路与站内链路的业务行为天然一致。
 *
 * <p><b>身份来自 API Key 过滤器合成的 {@link CurrentUser}</b>（创建者 id + member 角色），
 * 不是 JWT 用户。所以这里不做任何权限判断——鉴权已在安全管道完成，本类只做归属校验。
 *
 * <p>本类<b>无 {@code @Transactional}</b>：转调的 run() 里有 LLM 等外部 IO
 * （code-organization.md §4 条6）。
 */
@Service
public class ExternalWorkflowService {

    private final AppFacade appFacade;
    private final WorkflowRunService runService;
    private final WorkflowRunMapper runMapper;

    public ExternalWorkflowService(AppFacade appFacade, WorkflowRunService runService,
                                   WorkflowRunMapper runMapper) {
        this.appFacade = appFacade;
        this.runService = runService;
        this.runMapper = runMapper;
    }

    /** 同步触发一次运行。运行失败返回 status=failed 而非抛异常（failed 是合法终态，W1 拍板 #7）。 */
    public ExternalRunResponse run(String appKey, Map<String, Object> inputs, CurrentUser user) {
        Long appId = resolveAppId(appKey);
        RunResponse internal = runService.run(appId, inputs, user);
        return toExternal(internal, externalIdOf(internal.id()));
    }

    /**
     * 按对外标识查运行详情。
     *
     * <p><b>必须校验 run 归属该 app</b>：否则拿到任意一个 runId 就能配上自己的 appKey 读别人的
     * 运行结果。不属于时返回 404 而非 403——403 等于确认「这个 id 存在，只是不给你看」。
     */
    public ExternalRunResponse getRun(String appKey, String externalRunId) {
        Long appId = resolveAppId(appKey);
        WorkflowRun run = runMapper.selectByExternalId(externalRunId);
        if (run == null || !appId.equals(run.getAppId())) {
            throw new BizException(CommonError.NOT_FOUND, "运行记录不存在");
        }
        return toExternal(runService.getRun(run.getId()), run.getExternalId());
    }

    private Long resolveAppId(String appKey) {
        return appFacade.findAppIdByKey(appKey)
                .orElseThrow(() -> new BizException(CommonError.NOT_FOUND, "应用不存在"));
    }

    /**
     * 站内 {@link RunResponse} 不带 externalId（它是对外概念，不该污染站内 DTO），
     * 所以这里按主键回查一次拿它。一次主键查询，换站内零改动。
     */
    private String externalIdOf(Long runId) {
        WorkflowRun run = runMapper.selectById(runId);
        return run == null ? null : run.getExternalId();
    }

    /** 裁剪：丢掉 nodeRuns 与 inputs（调用方自己传的，无需回显），只留结果相关字段。 */
    private static ExternalRunResponse toExternal(RunResponse internal, String externalId) {
        return new ExternalRunResponse(externalId, internal.status(), internal.outputs(),
                internal.errorMessage(), internal.elapsedMs(), internal.createTime());
    }
}
