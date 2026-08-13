package com.hify.app.dto;

import com.hify.app.api.dto.AppConfig;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * 应用视图。id/modelId/ownerId 为 Long（infra 全局序列化为 string）。
 * modelName 为展示用模型名（经 ProviderFacade 解析，不管启停都给名字；未选模型/解析不到为 null）。
 * modelUsable 表示该模型当前是否可用（enabled+chat+供应商enabled）；未选模型为 false。前端据此标「已停用」。
 * appKey 是对外 API 路径里的公开随机标识（{@code /v1/apps/{appKey}/**}）——不是密钥，前端拿它拼调用示例。
 */
public record AppResponse(
        Long id,
        String name,
        String description,
        String type,
        Long modelId,
        String modelName,
        boolean modelUsable,
        AppConfig config,
        List<Long> datasetIds,
        List<Long> toolIds,
        Long ownerId,
        String status,
        String appKey,
        OffsetDateTime createTime,
        OffsetDateTime updateTime) {
}
