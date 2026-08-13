package com.hify.app.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.hify.common.BaseEntity;

/**
 * 应用对外 API Key 表 {@code app_api_key} 映射实体。
 *
 * <p><b>token 明文永不落库</b>：只存 {@code tokenHash}（SHA-256 hex）与 {@code tokenPrefix}
 * （明文前 12 字符，供列表页展示）。明文只在创建接口的响应里出现一次，之后无法找回。
 *
 * <p>{@code creatorId} 是外部调用的身份主体——第三方凭这把 key 调用时，配额与用量记在创建者名下
 * （spec 2026-08-13-external-api-design.md 决策 5）。跨模块弱引用 {@code sys_user}，不建外键。
 */
@TableName("app_api_key")
public class AppApiKey extends BaseEntity {

    private Long appId;
    private String name;
    private String tokenHash;
    private String tokenPrefix;
    private Long creatorId;

    public Long getAppId() { return appId; }
    public void setAppId(Long appId) { this.appId = appId; }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getTokenHash() { return tokenHash; }
    public void setTokenHash(String tokenHash) { this.tokenHash = tokenHash; }

    public String getTokenPrefix() { return tokenPrefix; }
    public void setTokenPrefix(String tokenPrefix) { this.tokenPrefix = tokenPrefix; }

    public Long getCreatorId() { return creatorId; }
    public void setCreatorId(Long creatorId) { this.creatorId = creatorId; }
}
