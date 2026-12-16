package com.example.server.service;

import com.example.server.dto.*;
import com.example.server.utils.DeepSeekUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AgentLoopRegressionTest {
    private final DeepSeekUtils model = mock(DeepSeekUtils.class);
    private final LongVideoContextService videos = mock(LongVideoContextService.class);
    private final AgentCheckpointService checkpoints = mock(AgentCheckpointService.class);
    private final AgentTelemetry telemetry = mock(AgentTelemetry.class);
    private final VideoContext context = new VideoContext("video", "总结", List.of(
            new VideoContext.VideoSegment(0, 60000, "原文", List.of(), List.of())));
    private final AgentState.AgentPlan plan = new AgentState.AgentPlan("总结", List.of("核实原文"));
    private final AnalysisResult draft = new AnalysisResult("标题", List.of("结论"),
            List.of(new AnalysisResult.Evidence(0, "ASR", "原文", "结论")), List.of(), List.of());
    private final AgentState.CriticResult failed = new AgentState.CriticResult(false,
            List.of("补充证据"), List.of("遗漏"), List.of(), List.of(0L));
    private final AgentState.CriticResult passed = new AgentState.CriticResult(true,
            List.of(), List.of(), List.of(), List.of());

    private AgentLoopService loop(int rounds) {
        when(telemetry.currentUsage()).thenReturn(new AgentTelemetry.BudgetUsage(0, 0));
        when(videos.selectRelevant(9L, context)).thenReturn(context);
        when(model.plan(context, "")).thenReturn(plan);
        when(model.execute(eq(context), eq(plan), any(), eq(""))).thenReturn(draft);
        return new AgentLoopService(model, videos, checkpoints, telemetry, new EvidenceVerificationService(),
                mock(TaskEventService.class), rounds, 120000, 50000, 0);
    }

    @Test
    void conclusionsAsObjectsGetOneCorrectionAndThenStop() {
        var pool = mock(ThreadPoolTaskExecutor.class);
        var invalid = ChatResponse.builder().aiMessage(AiMessage.from(
                "{\"conclusions\":[{\"content\":\"错误的对象结构\"}]}")).build();
        doReturn(CompletableFuture.completedFuture(invalid)).when(pool).submit(any(Callable.class));
        var client = new DeepSeekUtils("test", "http://127.0.0.1", "mock", 5,
                0, 0, 0, telemetry, new ObjectMapper(), pool);
        var failure = assertThrows(IllegalStateException.class, () -> client.execute(context, plan, failed));
        assertNotNull(AnalysisStoppedException.find(failure));
        verify(pool, times(2)).submit(any(Callable.class));
    }

    @Test
    void repeatedRejectionStopsWithoutRetrievingTheSameEvidenceAgain() {
        when(model.critique(context, plan, draft, "")).thenReturn(failed);
        when(model.replan(context, plan, failed, "")).thenReturn(plan);
        var state = loop(20).run(9L, context);
        assertEquals(2, state.round());
        assertFalse(state.critique().passed());
        verify(model, times(2)).execute(any(), any(), any(), anyString());
        verify(model, times(1)).replan(any(), any(), any(), anyString());
        verify(videos, never()).refineForCritique(any(), any(), any(), any());
        verify(checkpoints).saveResult(9L, state, AnalysisMode.GENERAL);
    }

    @Test
    void rejectedNinthRoundCannotBecomeACompletedResultUnderTwoRoundLimit() {
        when(checkpoints.loadCriticState(9L, "总结", AnalysisMode.GENERAL))
                .thenReturn(new AgentState("总结", plan, draft, failed, 9));
        when(model.critique(context, plan, draft, "")).thenReturn(passed);
        var state = loop(2).run(9L, context);
        assertEquals(1, state.round());
        assertTrue(state.critique().passed());
        verify(model).plan(context, "");
        verify(model).execute(context, plan, null, "");
    }

    @Test
    void approvedResumedDraftDoesNotTriggerAnotherExecution() {
        when(checkpoints.loadCriticState(9L, "总结", AnalysisMode.GENERAL))
                .thenReturn(new AgentState("总结", plan, draft, null, 1));
        when(model.critique(context, plan, draft, "")).thenReturn(passed);
        var state = loop(2).run(9L, context);
        assertEquals(1, state.round());
        verify(model, never()).execute(any(), any(), any(), anyString());
    }
}
