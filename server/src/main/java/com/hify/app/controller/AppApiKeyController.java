package com.hify.app.controller;

import com.hify.app.dto.ApiKeyResponse;
import com.hify.app.dto.CreateApiKeyRequest;
import com.hify.app.service.AppApiKeyService;
import com.hify.common.Result;
import com.hify.infra.security.CurrentUserHolder;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 应用对外 API Key 的<b>站内</b>管理接口（成员族 {@code /api/v1/app/apps/{appId}/api-keys}）。
 * 增删要 owner 或 Admin，判定在 service（团队共享制，从属对象随父资源）。
 *
 * <p>注意区分：本 controller 是<b>管理 Key 的站内接口</b>（走 JWT）；用 Key 去调的
 * <b>对外接口</b>在 workflow 模块的 {@code ExternalWorkflowController}（走 API Key）。
 *
 * <p>协议层：@Valid 校验 → 取当前用户 → 调 service → 包 Result；无业务逻辑、无 try-catch、无事务。
 */
@RestController
@RequestMapping("/api/v1/app/apps/{appId}/api-keys")
public class AppApiKeyController {

    private final AppApiKeyService apiKeyService;

    public AppApiKeyController(AppApiKeyService apiKeyService) {
        this.apiKeyService = apiKeyService;
    }

    @GetMapping
    public Result<List<ApiKeyResponse>> list(@PathVariable Long appId) {
        return Result.ok(apiKeyService.list(appId, CurrentUserHolder.current()));
    }

    /** 唯一能拿到明文 token 的地方——响应里的 {@code token} 之后再也取不回来。 */
    @PostMapping
    public Result<ApiKeyResponse> create(@PathVariable Long appId,
                                         @Valid @RequestBody CreateApiKeyRequest request) {
        return Result.ok(apiKeyService.create(appId, request.name(), CurrentUserHolder.current()));
    }

    @DeleteMapping("/{keyId}")
    public Result<Void> delete(@PathVariable Long appId, @PathVariable Long keyId) {
        apiKeyService.delete(appId, keyId, CurrentUserHolder.current());
        return Result.ok(null);
    }
}
