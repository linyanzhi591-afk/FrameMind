package com.example.server.service;

import com.example.server.dto.AgentState;
import com.example.server.dto.AnalysisMode;
import com.example.server.dto.TaskStage;
import com.example.server.dto.VideoContext;
import com.example.server.repository.AgentCheckpointRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AgentCheckpointServiceTest {

    @Test
    void oldEmptyTranscriptIsNotProofOfSilence() throws Exception {
        var mapper = new ObjectMapper();
        var repository = mock(AgentCheckpointRepository.class);
        var service = new AgentCheckpointService(mock(StringRedisTemplate.class), mapper, repository);
        var original = new VideoContext("video", "", List.of(
                new VideoContext.VideoSegment(0, 60000, "", List.of("画面文字"), List.of("frame"))));
        var payload = new java.util.concurrent.atomic.AtomicReference<>(mapper.writeValueAsString(original));
        when(repository.read(eq(9L), anyString(), anyString(), eq("context"), any(Class.class)))
                .thenAnswer(call -> mapper.readValue(payload.get(), call.getArgument(4, Class.class)));
        assertFalse(service.verifiedSilence(9L));
        assertEquals(original, service.loadContext(9L));
        service.saveContext(9L, original);
        var snapshot = ArgumentCaptor.forClass(Object.class);
        verify(repository).write(eq(9L), anyString(), anyString(), anyString(), eq("context"),
                eq(TaskStage.CONTEXT_COMPLETED), snapshot.capture());
        payload.set(mapper.writeValueAsString(snapshot.getValue()));
        assertTrue(service.verifiedSilence(9L));
        assertEquals(original, service.loadContext(9L));
    }

    @Test
    void persistsRevisionBeforeReplacingGoalCheckpoints() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        AgentCheckpointRepository repository = mock(AgentCheckpointRepository.class);
        AgentCheckpointService service =
                new AgentCheckpointService(redis, new ObjectMapper(), repository);
        AgentState.AgentPlan plan = new AgentState.AgentPlan("重新审查", List.of("核验第一条结论"));

        service.stageRevision(7L, "审查视频", AnalysisMode.REVIEW, plan);

        ArgumentCaptor<Object> revision = ArgumentCaptor.forClass(Object.class);
        verify(repository).writeStandalone(
                eq(7L), anyString(), anyString(), eq("revision"),
                eq(TaskStage.REVISION_PENDING), revision.capture());
        when(repository.read(
                anyLong(), anyString(), anyString(), eq("revision"), any(Class.class)))
                .thenReturn(revision.getValue());

        assertTrue(service.beginStagedRevision(7L, "审查视频", AnalysisMode.REVIEW));
        verify(repository).deleteByPrefix(eq(7L), anyString());
        verify(repository).write(
                eq(7L), anyString(), anyString(), anyString(), eq("plan"),
                eq(TaskStage.PLAN_COMPLETED), eq(plan));
        verify(repository).writeStandalone(
                eq(7L), anyString(), anyString(), eq("revision"),
                eq(TaskStage.REVISION_APPLIED), any());
    }
}
