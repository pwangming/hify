package com.hify.tool.service.openapi;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hify.infra.outbound.OutboundHttpClient;
import com.hify.infra.outbound.OutboundOptions;
import com.hify.infra.outbound.OutboundResponse;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OpenApiToolCallbackTest {

    private final ObjectMapper mapper = new ObjectMapper();

    /** 本通道专属：admin 受信 → 允许豁免内网 host、允许放宽读超时（spec 决策 3/7）。 */
    private static final OutboundOptions OPTS =
            new OutboundOptions(Set.of("host.docker.internal"), 60000);

    private OpenApiToolCallback callback(OpenApiToolSpec.Operation op, OutboundHttpClient http) {
        ToolDefinition def = DefaultToolDefinition.builder()
                .name("api__" + op.opName()).description(op.description())
                .inputSchema(op.inputSchema()).build();
        return new OpenApiToolCallback(def, op, "https://api.example.com/v1",
                Map.of("X-API-Key", "secret"), http, mapper, OPTS);
    }

    @Test
    void call_substitutesPath_injectsAuthHeader_appendsQuery() {
        OpenApiToolSpec.Operation op = new OpenApiToolSpec.Operation(
                "getPetById", "GET", "/pets/{petId}", "查",
                "{}", List.of(
                        new OpenApiToolSpec.Param("petId", "path", true),
                        new OpenApiToolSpec.Param("verbose", "query", false)));
        OutboundHttpClient http = mock(OutboundHttpClient.class);
        when(http.send(any(), any(), any(), any(), any()))
                .thenReturn(new OutboundResponse(200, "{\"name\":\"Fido\"}", Map.of()));

        ArgumentCaptor<String> url = ArgumentCaptor.forClass(String.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> headers = ArgumentCaptor.forClass(Map.class);

        String result = callback(op, http).call("{\"petId\":42,\"verbose\":true}");

        verify(http).send(eq("GET"), url.capture(), headers.capture(), eq(null), eq(OPTS));
        assertThat(url.getValue()).isEqualTo("https://api.example.com/v1/pets/42?verbose=true");
        assertThat(headers.getValue()).containsEntry("X-API-Key", "secret");
        assertThat(headers.getValue()).doesNotContainKey("Content-Type");
        assertThat(result).contains("HTTP 200").contains("Fido");
    }

    @Test
    void call_addsJsonContentType_forBody() {
        OpenApiToolSpec.Operation op = new OpenApiToolSpec.Operation(
                "addPet", "POST", "/pets", "加", "{}",
                List.of(new OpenApiToolSpec.Param("name", "body", true)));
        OutboundHttpClient http = mock(OutboundHttpClient.class);
        when(http.send(any(), any(), any(), any(), any()))
                .thenReturn(new OutboundResponse(201, "ok", Map.of()));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> headers = ArgumentCaptor.forClass(Map.class);
        callback(op, http).call("{\"name\":\"Fido\"}");

        verify(http).send(eq("POST"), any(), headers.capture(), any(), eq(OPTS));
        assertThat(headers.getValue()).containsEntry("Content-Type", "application/json");
    }

    @Test
    void call_respectsProvidedContentType_forBody() {
        OpenApiToolSpec.Operation op = new OpenApiToolSpec.Operation(
                "addPet", "POST", "/pets", "加", "{}",
                List.of(new OpenApiToolSpec.Param("name", "body", true),
                        new OpenApiToolSpec.Param("Content-Type", "header", false)));
        OutboundHttpClient http = mock(OutboundHttpClient.class);
        when(http.send(any(), any(), any(), any(), any()))
                .thenReturn(new OutboundResponse(201, "ok", Map.of()));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> headers = ArgumentCaptor.forClass(Map.class);
        callback(op, http).call("{\"name\":\"Fido\",\"Content-Type\":\"application/xml\"}");

        verify(http).send(eq("POST"), any(), headers.capture(), any(), eq(OPTS));
        assertThat(headers.getValue()).containsEntry("Content-Type", "application/xml");
    }

    @Test
    void call_buildsJsonBody_forBodyParams() {
        OpenApiToolSpec.Operation op = new OpenApiToolSpec.Operation(
                "addPet", "POST", "/pets", "加", "{}",
                List.of(new OpenApiToolSpec.Param("name", "body", true)));
        OutboundHttpClient http = mock(OutboundHttpClient.class);
        when(http.send(any(), any(), any(), any(), any()))
                .thenReturn(new OutboundResponse(201, "ok", Map.of()));

        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        callback(op, http).call("{\"name\":\"Fido\"}");

        verify(http).send(eq("POST"), eq("https://api.example.com/v1/pets"), any(), body.capture(), eq(OPTS));
        assertThat(body.getValue()).contains("\"name\":\"Fido\"");
    }

    @Test
    void call_missingRequiredParam_returnsErrorText_noThrow() {
        OpenApiToolSpec.Operation op = new OpenApiToolSpec.Operation(
                "getPetById", "GET", "/pets/{petId}", "查", "{}",
                List.of(new OpenApiToolSpec.Param("petId", "path", true)));
        OutboundHttpClient http = mock(OutboundHttpClient.class);
        String result = callback(op, http).call("{}");
        assertThat(result).startsWith("错误：").contains("petId");
    }

    @Test
    void call_invalidJson_returnsErrorText() {
        OpenApiToolSpec.Operation op = new OpenApiToolSpec.Operation(
                "x", "GET", "/x", "x", "{}", List.of());
        OutboundHttpClient http = mock(OutboundHttpClient.class);
        assertThat(callback(op, http).call("not json")).startsWith("错误：");
    }

    @Test
    void call_透传OutboundOptions给出站客户端() {
        OpenApiToolSpec.Operation op = new OpenApiToolSpec.Operation(
                "ping", "GET", "/ping", "探", "{}", List.of());
        OutboundHttpClient http = mock(OutboundHttpClient.class);
        when(http.send(any(), any(), any(), any(), any()))
                .thenReturn(new OutboundResponse(200, "pong", Map.of()));

        callback(op, http).call("{}");

        // 白名单与超时必须原样到达出站层——中途被吞掉就等于内网连不上/长响应超时
        verify(http).send(eq("GET"), any(), any(), eq(null), eq(OPTS));
    }
}
