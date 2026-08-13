package com.hify.workflow.dto;

import java.time.OffsetDateTime;
import java.util.Map;

/**
 * 对外 API 的运行视图（{@code /v1/apps/{appKey}/workflows/**}）。
 *
 * <p><b>刻意不复用站内 {@link RunResponse}</b>（spec 2026-08-13-external-api-design.md 决策 9）：
 * 那个带 {@code nodeRuns}——逐节点执行日志，含内部节点 id、节点类型与每一步的中间输入输出。
 * 把它给第三方等于把画布结构和中间数据一并交出去。这里只留调用方真正需要的：跑成没跑成、
 * 结果是什么、失败原因、耗时。
 *
 * @param runId 运行的<b>对外随机标识</b>（32 位十六进制），不是自增主键
 *              （api-standards.md §4：对外 API 只出现随机标识）
 */
public record ExternalRunResponse(String runId, String status, Map<String, Object> outputs,
                                  String errorMessage, Long elapsedMs, OffsetDateTime createTime) {
}
