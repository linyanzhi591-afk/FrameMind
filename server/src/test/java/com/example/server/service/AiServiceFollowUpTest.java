package com.example.server.service;

import com.example.server.dto.AgentState;
import com.example.server.dto.AnalysisMode;
import com.example.server.dto.AnalysisResult;
import com.example.server.dto.VideoContext;
import com.example.server.dto.VideoEvidenceHit;
import com.example.server.mapper.MediaFileMapper;
import com.example.server.service.mode.ModeRegistry;
import com.example.server.utils.DeepSeekUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.ListOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.List;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AiServiceFollowUpTest {
    private final DeepSeekUtils model = mock(DeepSeekUtils.class);
    private final LongVideoContextService videos = mock(LongVideoContextService.class);
    private final AgentCheckpointService checkpoints = mock(AgentCheckpointService.class);
    private final AgentTelemetry telemetry = mock(AgentTelemetry.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ListOperations<String, String> history = mock(ListOperations.class);
    private AiService service;

    @BeforeEach
    void prepare() {
        AgentLoopService loop = new AgentLoopService(model, videos, checkpoints, telemetry,
                mock(EvidenceVerificationService.class), mock(TaskEventService.class), 2, 120000, 50000, 0);
        service = new AiService(mock(MediaFileMapper.class), mock(VideoContextService.class), videos,
                loop, checkpoints, telemetry, mock(MediaService.class), mock(TaskEventService.class),
                mock(RedissonClient.class), redis, mock(ModeRegistry.class), model, new ObjectMapper());
        when(telemetry.currentUsage()).thenReturn(new AgentTelemetry.BudgetUsage(100, 0));
        when(redis.opsForList()).thenReturn(history);
        when(checkpoints.loadContext(7L)).thenReturn(new VideoContext("source", "原目标", List.of(
                new VideoContext.VideoSegment(83000, 85000, "迭代", List.of(), List.of()))));
        when(videos.searchEvidence(eq(7L), any())).thenReturn(List.of(
                new VideoEvidenceHit(83450, 85000, "ASR", "迭代", "使用显式栈", List.of())));
    }

    @Test
    void answersFromEvidenceAndRecentHistoryWithoutRegeneratingReport() {
        when(checkpoints.loadResult(7L, "原目标", AnalysisMode.GENERAL)).thenReturn(
                new AgentState("原目标", null, new AnalysisResult("原分析", List.of("遍历"),
                        List.of(), List.of(), List.of()), null, 1));
        when(history.range(anyString(), eq(0L), eq(9L))).thenReturn(List.of("旧".repeat(6000), "最近的问题"));
        when(model.chatWithTools(eq("FOLLOW_UP"), anyString(), anyString(), anyList(), any(), eq(2)))
                .thenAnswer(call -> {
                    String prompt = call.getArgument(2);
                    assertTrue(prompt.contains("原分析") && prompt.contains("最近的问题") && prompt.contains("在哪？"));
                    assertFalse(prompt.contains("旧".repeat(4000)));
                    Function<String, String> search = call.getArgument(4);
                    String hits = search.apply("{\"query\":\"迭代\"}");
                    assertTrue(hits.contains("01:23.450") && hits.contains("使用显式栈"));
                    return "见 01:23.450";
                });

        assertEquals("见 01:23.450", service.followUp(7L, "原目标", "在哪？"));
        verify(videos).searchEvidence(eq(7L), argThat(c -> c.userGoal().equals("迭代")));
        verify(history).rightPush(startsWith("followup:history:7:"), eq("问：在哪？\n答：见 01:23.450"));
        verify(model).chatWithTools(eq("FOLLOW_UP"), anyString(), anyString(), anyList(), any(), eq(2));
        verifyNoMoreInteractions(model);
    }

    @Test
    void retrievesByQuestionIfModelSkipsTool() {
        when(model.chatWithTools(anyString(), anyString(), anyString(), anyList(), any(), anyInt()))
                .thenReturn("未经检索的回答");
        when(model.answerFollowUp(anyString(), contains("01:23.450"))).thenReturn("使用显式栈 01:23.450");

        assertEquals("使用显式栈 01:23.450", service.followUp(7L, null, "怎么做？"));
        verify(videos).searchEvidence(eq(7L), argThat(c -> c.userGoal().equals("怎么做？")));
    }

    @Test
    void budgetFailureDoesNotTriggerFallbackOrWriteHistory() {
        when(telemetry.currentUsage()).thenReturn(new AgentTelemetry.BudgetUsage(51000, 0));
        when(model.chatWithTools(anyString(), anyString(), anyString(), anyList(), any(), anyInt()))
                .thenAnswer(call -> {
                    Function<String, String> search = call.getArgument(4);
                    return search.apply("{}");
                });

        assertThrows(AgentLoopService.BudgetExceededException.class,
                () -> service.followUp(7L, null, "在哪？"));
        verifyNoInteractions(videos);
        verify(model, never()).answerFollowUp(anyString(), anyString());
        verify(history, never()).rightPush(anyString(), anyString());
        verify(telemetry).clear();
    }
}
