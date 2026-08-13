package com.hify.app.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hify.app.dto.ApiKeyResponse;
import com.hify.app.entity.App;
import com.hify.app.entity.AppApiKey;
import com.hify.app.mapper.AppApiKeyMapper;
import com.hify.app.mapper.AppMapper;
import com.hify.common.exception.BizException;
import com.hify.common.exception.CommonError;
import com.hify.infra.security.ApiKeyIdentity;
import com.hify.infra.security.CurrentUser;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

/**
 * 应用对外 API Key 的生成、校验与管理（spec 2026-08-13-external-api-design.md 决策 3/5/11）。
 *
 * <p><b>token 明文永不落库</b>：生成时返回一次，库里只存 SHA-256 hex 与前 12 字符。
 *
 * <p><b>为什么是 SHA-256 而不是 BCrypt</b>：BCrypt 故意慢（约 100ms）以对抗密码字典攻击，
 * 但 token 是 32 字节 {@link SecureRandom}（256 位熵），字典与彩虹表在数学上不可能命中，
 * 慢哈希的收益为零；而对外 API <b>每个请求</b>都要验一次，100ms 是纯延迟税。
 * 无盐也是必要的——确定性哈希才能建唯一索引做 O(1) 查找。
 */
@Service
public class AppApiKeyService {

    /** 固定前缀，便于日志识别与密钥泄露扫描（GitHub secret scanning 的通行做法）。 */
    private static final String TOKEN_PREFIX = "hfy_";
    /** 明文前缀展示长度：hfy_ + 8 字符，够人眼区分不同 key，又不足以被暴力还原。 */
    private static final int PREFIX_DISPLAY_LEN = 12;
    private static final int TOKEN_RANDOM_BYTES = 32;

    private final SecureRandom random = new SecureRandom();
    private final AppApiKeyMapper keyMapper;
    private final AppMapper appMapper;

    public AppApiKeyService(AppApiKeyMapper keyMapper, AppMapper appMapper) {
        this.keyMapper = keyMapper;
        this.appMapper = appMapper;
    }

    /** 创建：响应里的 {@code token} 是明文，<b>仅此一次</b>，之后无法找回。 */
    @Transactional
    public ApiKeyResponse create(Long appId, String name, CurrentUser current) {
        App app = loadAppOrThrow(appId);
        assertCanModify(app, current);

        byte[] raw = new byte[TOKEN_RANDOM_BYTES];
        random.nextBytes(raw);
        String token = TOKEN_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(raw);

        AppApiKey entity = new AppApiKey();
        entity.setAppId(appId);
        entity.setName(name);
        entity.setTokenHash(sha256Hex(token));
        entity.setTokenPrefix(token.substring(0, PREFIX_DISPLAY_LEN));
        entity.setCreatorId(current.userId());
        keyMapper.insert(entity);

        return new ApiKeyResponse(entity.getId(), name, entity.getTokenPrefix(), token, entity.getCreateTime());
    }

    /**
     * 某应用下的全部 Key，{@code token} 恒为 null（明文永远取不回来）。
     * 返回 DTO 而非实体：ArchUnit「协议层不碰数据访问」禁止 controller 依赖 entity，
     * 投影在 service 完成（code-organization.md §2「Entity ↔ DTO 转换写在 service 层」）。
     */
    public List<ApiKeyResponse> list(Long appId, CurrentUser current) {
        loadAppOrThrow(appId);   // 存在性校验；读操作全员放行（团队共享制）
        return keyMapper.selectList(new LambdaQueryWrapper<AppApiKey>()
                        .eq(AppApiKey::getAppId, appId)
                        .orderByDesc(AppApiKey::getId))
                .stream()
                .map(k -> new ApiKeyResponse(k.getId(), k.getName(), k.getTokenPrefix(), null, k.getCreateTime()))
                .toList();
    }

    /** 软删。删不存在的 key 也算成功（DELETE 幂等，api-standards §2.2）。 */
    @Transactional
    public void delete(Long appId, Long keyId, CurrentUser current) {
        App app = loadAppOrThrow(appId);
        assertCanModify(app, current);
        AppApiKey key = keyMapper.selectById(keyId);
        if (key == null || !appId.equals(key.getAppId())) {
            return;   // 不存在、或不属于这个应用——都当已删除处理，不泄露"存在与否"
        }
        keyMapper.deleteById(keyId);
    }

    /**
     * 对外 API 鉴权的实际判定（由 {@link AppApiKeyAuthenticator} 转调）。
     *
     * <p><b>三种失败必须返回同一个 empty</b>：appKey 不存在 / token 错 / token 属于别的应用。
     * 区分等于给攻击者一个 appKey 枚举探针（spec 决策 11）。
     */
    public Optional<ApiKeyIdentity> verify(String appKey, String rawToken) {
        if (appKey == null || rawToken == null || rawToken.isBlank()) {
            return Optional.empty();
        }
        App app = findByAppKey(appKey);
        if (app == null) {
            return Optional.empty();
        }
        AppApiKey key = findByTokenHash(sha256Hex(rawToken));
        if (key == null || !key.getAppId().equals(app.getId())) {
            return Optional.empty();
        }
        // role 恒 member：对外调用永不携带管理员权限，即使创建者是 admin（过滤器侧还会再强制一次）
        CurrentUser user = new CurrentUser(key.getCreatorId(),
                "apikey:" + key.getTokenPrefix(), CurrentUser.ROLE_MEMBER);
        return Optional.of(new ApiKeyIdentity(app.getId(), user));
    }

    /** 按对外公开标识定位应用（供 {@link AppFacadeImpl#findAppIdByKey} 复用）。 */
    App findByAppKey(String appKey) {
        List<App> apps = appMapper.selectList(new LambdaQueryWrapper<App>()
                .eq(App::getAppKey, appKey).last("limit 1"));
        return apps.isEmpty() ? null : apps.get(0);
    }

    private AppApiKey findByTokenHash(String tokenHash) {
        List<AppApiKey> keys = keyMapper.selectList(new LambdaQueryWrapper<AppApiKey>()
                .eq(AppApiKey::getTokenHash, tokenHash).last("limit 1"));
        return keys.isEmpty() ? null : keys.get(0);
    }

    /** SHA-256 十六进制。包级可见供测试直接验证哈希的确定性。 */
    static String sha256Hex(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);   // JDK 强制支持，不会发生
        }
    }

    private App loadAppOrThrow(Long appId) {
        App app = appMapper.selectById(appId);
        if (app == null) {
            throw new BizException(CommonError.NOT_FOUND, "应用不存在");
        }
        return app;
    }

    /**
     * 团队共享制：Key 是应用的从属对象，随父资源判定——仅 owner 或 Admin 可增删
     * （data-model.md §3 条3）。与 {@code AppService.assertCanModify} 同一把尺子，
     * 各自私有不提取公共类（rule of three 未到）。
     */
    private void assertCanModify(App app, CurrentUser current) {
        if (!current.isAdmin() && !current.userId().equals(app.getOwnerId())) {
            throw new BizException(CommonError.FORBIDDEN, "仅创建者或管理员可操作该应用");
        }
    }
}
