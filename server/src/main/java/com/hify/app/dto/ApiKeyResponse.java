package com.hify.app.dto;

import java.time.OffsetDateTime;

/**
 * API Key 视图。
 *
 * <p>{@code token} <b>只在创建接口的响应里有值</b>，列表接口恒为 null——明文不落库，创建之后
 * 任何人（含 Admin、含直连数据库）都无法再取回。按 api-standards.md §4「null 字段照常输出」，
 * 列表响应里它会以 {@code "token": null} 出现，前端据此提示「创建时已展示，无法再次查看」。
 */
public record ApiKeyResponse(Long id, String name, String tokenPrefix, String token,
                             OffsetDateTime createTime) {
}
