package com.hify.workflow.controller;

import com.hify.common.Result;
import com.hify.infra.security.CurrentUserHolder;
import com.hify.workflow.dto.ExternalRunResponse;
import com.hify.workflow.dto.RunRequest;
import com.hify.workflow.service.ExternalWorkflowService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 应用对外 API——路由三族的第三族（api-standards.md §1），供第三方系统调用。
 *
 * <p><b>认证不是 JWT</b>：身份由 {@code Authorization: Bearer <App API Key>} 证明，在
 * {@code ApiKeyAuthenticationFilter} 里完成。所以这里 {@code CurrentUserHolder.current()}
 * 取到的是<b>过滤器合成的身份</b>（Key 创建者的 userId + 恒定的 member 角色），不是登录用户——
 * 别照着站内 controller 的直觉去理解它。
 *
 * <p>配额检查在下游 {@code WorkflowRunService.run} 内，顺序天然满足 api-standards.md §6
 * 「API Key(401) → 配额(429) → 业务」。
 *
 * <p>协议层：取路径参数 → 调本模块 service → 包 Result；无业务逻辑、无 try-catch、无事务。
 */
@RestController
@RequestMapping("/v1/apps/{appKey}/workflows")
public class ExternalWorkflowController {

    private final ExternalWorkflowService externalService;

    public ExternalWorkflowController(ExternalWorkflowService externalService) {
        this.externalService = externalService;
    }

    /** 同步触发一次运行，跑完返回结果。运行失败 status=failed，HTTP 仍 200（W1 拍板 #7）。 */
    @PostMapping("/run")
    public Result<ExternalRunResponse> run(@PathVariable String appKey,
                                           @RequestBody(required = false) RunRequest request) {
        Map<String, Object> inputs = request == null || request.inputs() == null
                ? Map.of() : request.inputs();
        return Result.ok(externalService.run(appKey, inputs, CurrentUserHolder.current()));
    }

    /** 按对外随机标识查运行结果。不属于本应用的 runId 返回 404。 */
    @GetMapping("/runs/{runId}")
    public Result<ExternalRunResponse> getRun(@PathVariable String appKey, @PathVariable String runId) {
        return Result.ok(externalService.getRun(appKey, runId));
    }
}
