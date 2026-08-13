package com.hify.app.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** 创建 API Key 入参。name 仅用于人辨认这把 key 的用途（如「生产环境」「张三的脚本」）。 */
public record CreateApiKeyRequest(
        @NotBlank(message = "名称不能为空")
        @Size(max = 50, message = "名称不能超过 50 个字符")
        String name) {
}
