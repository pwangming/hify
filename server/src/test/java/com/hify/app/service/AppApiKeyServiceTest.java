package com.hify.app.service;

import com.hify.app.dto.ApiKeyResponse;
import com.hify.app.entity.App;
import com.hify.app.entity.AppApiKey;
import com.hify.app.mapper.AppApiKeyMapper;
import com.hify.app.mapper.AppMapper;
import com.hify.common.exception.BizException;
import com.hify.infra.security.ApiKeyIdentity;
import com.hify.infra.security.CurrentUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * API Key 生成与校验（spec 2026-08-13-external-api-design.md 决策 3/5/11）。
 * 重点是三条安全断言：明文不落库、跨 app 的 token 不认、失败一律 empty 不区分原因。
 */
class AppApiKeyServiceTest {

    private static final String APP_KEY = "0123456789abcdef0123456789abcdef";
    private static final Long APP_ID = 42L;

    private final AppApiKeyMapper keyMapper = mock(AppApiKeyMapper.class);
    private final AppMapper appMapper = mock(AppMapper.class);
    private AppApiKeyService service;

    private final CurrentUser owner = new CurrentUser(7L, "wang", CurrentUser.ROLE_MEMBER);
    private final CurrentUser stranger = new CurrentUser(9L, "li", CurrentUser.ROLE_MEMBER);
    private final CurrentUser admin = new CurrentUser(1L, "admin", CurrentUser.ROLE_ADMIN);

    @BeforeEach
    void setUp() {
        service = new AppApiKeyService(keyMapper, appMapper);
        when(appMapper.selectById(APP_ID)).thenReturn(app(APP_ID, 7L));
    }

    @Test
    @DisplayName("生成的 token 带 hfy_ 前缀、长度 47，且实体只存哈希不存明文")
    void 生成格式与明文不落库() {
        ApiKeyResponse created = service.create(APP_ID, "生产环境", owner);

        assertThat(created.token()).startsWith("hfy_").hasSize(47);
        assertThat(created.tokenPrefix()).isEqualTo(created.token().substring(0, 12));

        ArgumentCaptor<AppApiKey> captor = ArgumentCaptor.forClass(AppApiKey.class);
        verify(keyMapper).insert(captor.capture());
        AppApiKey saved = captor.getValue();
        assertThat(saved.getTokenHash()).hasSize(64).doesNotContain(created.token());
        assertThat(saved.getCreatorId()).isEqualTo(7L);
    }

    @Test
    @DisplayName("同一明文两次哈希结果相同——确定性哈希才能建唯一索引做 O(1) 查找")
    void 哈希稳定() {
        ApiKeyResponse a = service.create(APP_ID, "k1", owner);
        ApiKeyResponse b = service.create(APP_ID, "k2", owner);

        assertThat(AppApiKeyService.sha256Hex(a.token()))
                .isEqualTo(AppApiKeyService.sha256Hex(a.token()))
                .isNotEqualTo(AppApiKeyService.sha256Hex(b.token()));
    }

    @Test
    @DisplayName("校验通过返回创建者身份，role 恒为 member")
    void 校验通过返回创建者且为member() {
        String token = "hfy_whatever";
        stubAppFoundByKey(APP_ID);
        stubKeyFoundByHash(key(APP_ID, 7L));

        Optional<ApiKeyIdentity> identity = service.verify(APP_KEY, token);

        assertThat(identity).isPresent();
        assertThat(identity.get().appId()).isEqualTo(APP_ID);
        assertThat(identity.get().user().userId()).isEqualTo(7L);
        assertThat(identity.get().user().role()).isEqualTo(CurrentUser.ROLE_MEMBER);
    }

    @Test
    @DisplayName("token 有效但属于另一个应用 → empty（跨 app 越权，重点）")
    void 跨app的token不认() {
        String token = "hfy_whatever";
        stubAppFoundByKey(APP_ID);
        stubKeyFoundByHash(key(999L, 7L));   // key 属于 999，路径是 42

        assertThat(service.verify(APP_KEY, token)).isEmpty();
    }

    @Test
    @DisplayName("appKey 不存在 → empty")
    void appKey不存在() {
        when(appMapper.selectList(any())).thenReturn(List.of());

        assertThat(service.verify("nonexistent", "hfy_whatever")).isEmpty();
    }

    @Test
    @DisplayName("token 查不到 → empty")
    void token不存在() {
        stubAppFoundByKey(APP_ID);
        when(keyMapper.selectList(any())).thenReturn(List.of());

        assertThat(service.verify(APP_KEY, "hfy_bad")).isEmpty();
    }

    @Test
    @DisplayName("非 owner 非 admin 创建 → 403")
    void 陌生人不能建key() {
        assertThatThrownBy(() -> service.create(APP_ID, "偷偷建", stranger))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("仅创建者或管理员");
    }

    @Test
    @DisplayName("admin 可以给别人的应用建 key")
    void admin可以建key() {
        assertThat(service.create(APP_ID, "运维用", admin).token()).startsWith("hfy_");
    }

    @Test
    @DisplayName("删除不存在的 key 不抛异常（DELETE 幂等，api-standards §2.2）")
    void 删除幂等() {
        when(keyMapper.selectById(123L)).thenReturn(null);

        service.delete(APP_ID, 123L, owner);   // 不抛即通过
    }

    // ---- helpers ----

    private void stubAppFoundByKey(Long appId) {
        when(appMapper.selectList(any())).thenReturn(List.of(app(appId, 7L)));
    }

    private void stubKeyFoundByHash(AppApiKey key) {
        when(keyMapper.selectList(any())).thenReturn(List.of(key));
    }

    private static App app(Long id, Long ownerId) {
        App app = new App();
        app.setId(id);
        app.setOwnerId(ownerId);
        app.setAppKey(APP_KEY);
        return app;
    }

    private static AppApiKey key(Long appId, Long creatorId) {
        AppApiKey key = new AppApiKey();
        key.setId(1L);
        key.setAppId(appId);
        key.setCreatorId(creatorId);
        key.setTokenPrefix("hfy_abcdefgh");
        return key;
    }
}
