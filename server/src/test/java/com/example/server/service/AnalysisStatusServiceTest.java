package com.example.server.service;

import com.example.server.dto.*;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AnalysisStatusServiceTest {
    @Test
    void stoppedAnalysisKeepsTheReasonAfterReconnecting() {
        var checkpoints = mock(AgentCheckpointService.class);
        var status = new AnalysisStatusService(checkpoints, mock(AnalysisDispatchService.class));
        when(checkpoints.loadStage(9L, "总结", AnalysisMode.GENERAL)).thenReturn(TaskStage.DEAD_LETTERED);
        when(checkpoints.stopReason(9L, "总结", AnalysisMode.GENERAL)).thenReturn("语音识别失败（HTTP 403）");
        var current = status.current(9L, "总结");
        assertEquals(TaskStatus.State.FAILED, current.state());
        assertEquals("语音识别失败（HTTP 403）", current.message());
    }

    @Test
    void queuedRevisionDoesNotReturnOldCompletionButFailedDispatchKeepsOldResultReadable() {
        AgentCheckpointService checkpoints = mock(AgentCheckpointService.class);
        AnalysisDispatchService dispatch = mock(AnalysisDispatchService.class);
        AgentState previous = new AgentState("goal", null,
                new AnalysisResult("old", List.of("old result"), List.of(), List.of(), List.of()), null, 1);
        when(checkpoints.loadResult(7L, "goal", AnalysisMode.LEARNING)).thenReturn(previous);
        when(checkpoints.isRevisionPending(7L, "goal", AnalysisMode.LEARNING)).thenReturn(true);
        when(dispatch.isActive(7L, "goal", AnalysisMode.LEARNING)).thenReturn(true);
        AnalysisStatusService status = new AnalysisStatusService(checkpoints, dispatch);
        assertEquals(TaskStatus.State.QUEUED, status.current(7L, "goal", AnalysisMode.LEARNING).state());
        when(dispatch.isActive(7L, "goal", AnalysisMode.LEARNING)).thenReturn(false);
        assertEquals(TaskStatus.State.COMPLETED, status.current(7L, "goal", AnalysisMode.LEARNING).state());
    }
}
