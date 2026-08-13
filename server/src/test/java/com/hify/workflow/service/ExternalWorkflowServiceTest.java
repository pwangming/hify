package com.hify.workflow.service;

import com.hify.app.api.AppFacade;
import com.hify.common.exception.BizException;
import com.hify.infra.security.CurrentUser;
import com.hify.workflow.dto.ExternalRunResponse;
import com.hify.workflow.dto.RunResponse;
import com.hify.workflow.entity.WorkflowRun;
import com.hify.workflow.mapper.WorkflowRunMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 对外触发链路（spec 2026-08-13-external-api-design.md §4.2）。
 * 重点：appKey→appId 解析、run 归属校验（跨 app 越权）、外部视图不含 nodeRuns。
 */
class ExternalWorkflowServiceTest {

    private static final String APP_KEY = "0123456789abcdef0123456789abcdef";
    private static final String EXTERNAL_ID = "aaaabbbbccccddddeeeeffff00001111";
    private static final Long APP_ID = 42L;

    private final AppFacade appFacade = mock(AppFacade.class);
    private final WorkflowRunService runService = mock(WorkflowRunService.class);
    private final WorkflowRunMapper runMapper = mock(WorkflowRunMapper.class);
    private final ExternalWorkflowService service =
            new ExternalWorkflowService(appFacade, runService, runMapper);

    private final CurrentUser caller = new CurrentUser(7L, "apikey:hfy_abcdefgh", CurrentUser.ROLE_MEMBER);

    @Test
    @DisplayName("appKey 解析不到 → 404")
    void appKey解析不到() {
        when(appFacade.findAppIdByKey("nope")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.run("nope", Map.of(), caller))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("应用不存在");
    }

    @Test
    @DisplayName("触发成功返回 externalId 而非自增 id")
    void 触发返回externalId() {
        when(appFacade.findAppIdByKey(APP_KEY)).thenReturn(Optional.of(APP_ID));
        when(runService.run(eq(APP_ID), any(), eq(caller)))
                .thenReturn(internalRun(88L, "succeeded", null));
        when(runMapper.selectById(88L)).thenReturn(runEntity(88L, APP_ID, EXTERNAL_ID));

        ExternalRunResponse resp = service.run(APP_KEY, Map.of("topic", "x"), caller);

        assertThat(resp.runId()).isEqualTo(EXTERNAL_ID);
        assertThat(resp.status()).isEqualTo("succeeded");
        assertThat(resp.outputs()).containsEntry("text", "ok");
    }

    @Test
    @DisplayName("运行失败返回 status=failed 且不抛异常（failed 是合法终态，W1 拍板 #7）")
    void 运行失败不抛异常() {
        when(appFacade.findAppIdByKey(APP_KEY)).thenReturn(Optional.of(APP_ID));
        when(runService.run(eq(APP_ID), any(), eq(caller)))
                .thenReturn(internalRun(88L, "failed", "LLM 节点超时"));
        when(runMapper.selectById(88L)).thenReturn(runEntity(88L, APP_ID, EXTERNAL_ID));

        ExternalRunResponse resp = service.run(APP_KEY, Map.of(), caller);

        assertThat(resp.status()).isEqualTo("failed");
        assertThat(resp.errorMessage()).isEqualTo("LLM 节点超时");
    }

    @Test
    @DisplayName("查询他 app 的 run → 404（跨 app 越权，返回 404 不返回 403：不确认存在性）")
    void 跨app查询被拒() {
        when(appFacade.findAppIdByKey(APP_KEY)).thenReturn(Optional.of(APP_ID));
        when(runMapper.selectByExternalId(EXTERNAL_ID)).thenReturn(runEntity(88L, 999L, EXTERNAL_ID));

        assertThatThrownBy(() -> service.getRun(APP_KEY, EXTERNAL_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("运行记录不存在");
    }

    @Test
    @DisplayName("查询不存在的 runId → 404")
    void 查询不存在的run() {
        when(appFacade.findAppIdByKey(APP_KEY)).thenReturn(Optional.of(APP_ID));
        when(runMapper.selectByExternalId("ffff")).thenReturn(null);

        assertThatThrownBy(() -> service.getRun(APP_KEY, "ffff"))
                .isInstanceOf(BizException.class);
    }

    @Test
    @DisplayName("查询自己的 run → 返回外部视图")
    void 查询成功() {
        when(appFacade.findAppIdByKey(APP_KEY)).thenReturn(Optional.of(APP_ID));
        when(runMapper.selectByExternalId(EXTERNAL_ID)).thenReturn(runEntity(88L, APP_ID, EXTERNAL_ID));
        when(runService.getRun(88L)).thenReturn(internalRun(88L, "succeeded", null));

        ExternalRunResponse resp = service.getRun(APP_KEY, EXTERNAL_ID);

        assertThat(resp.runId()).isEqualTo(EXTERNAL_ID);
        assertThat(resp.status()).isEqualTo("succeeded");
    }

    // ---- fixtures ----

    /** 站内视图：带 nodeRuns（内部节点日志），外部视图必须把它剥掉。 */
    private static RunResponse internalRun(Long id, String status, String error) {
        return new RunResponse(id, status, Map.of("topic", "x"), Map.of("text", "ok"), error, 1234L,
                OffsetDateTime.parse("2026-08-13T10:00:00+08:00"),
                List.of(new com.hify.workflow.dto.NodeRunView(1L, "llm_1", "llm", "succeeded",
                        Map.of(), Map.of(), null, 100L,
                        OffsetDateTime.parse("2026-08-13T10:00:00+08:00"))));
    }

    private static WorkflowRun runEntity(Long id, Long appId, String externalId) {
        WorkflowRun run = new WorkflowRun();
        run.setId(id);
        run.setAppId(appId);
        run.setExternalId(externalId);
        return run;
    }
}
