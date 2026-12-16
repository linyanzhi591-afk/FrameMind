package com.example.server.service;

import com.alibaba.fastjson2.JSON;
import com.example.server.dto.*;
import com.example.server.entity.MediaFile;
import com.example.server.utils.DeepSeekUtils;
import com.example.server.utils.EmbeddingUtils;
import org.junit.jupiter.api.Test;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TranscriptTimingTest {
    @Test
    void refreshLegacyWindowsAndLocateSpeechWithoutMovingOcr() {
        var old = new VideoContext("video", "", List.of(
                new VideoContext.VideoSegment(0, 60000, "旧文本", List.of("图表"), List.of("frame"))));
        var media = new MediaFile();
        assertSame(old, TranscriptTiming.refresh(old, media));
        var lines = List.of(new TranscriptSegment(300, 1500, "开场"),
                new TranscriptSegment(42345, 45100, "今天讲二叉树。"),
                new TranscriptSegment(60100, 61000, "下一段"));
        media.setTranscriptSegments(JSON.toJSONString(lines));
        var current = TranscriptTiming.refresh(old, media);
        assertEquals(2, current.segments().size());
        assertEquals(60000, current.segments().getFirst().endMs());
        assertEquals(List.of("图表"), current.segments().getFirst().ocrTexts());
        var query = mock(DeepSeekUtils.class);
        when(query.planRetrieval("二叉树")).thenReturn(new VideoRetrievalIntent("二叉树", List.of("二叉树"), List.of()));
        var service = new VideoEvidenceRetrievalService(query, mock(EmbeddingUtils.class),
                mock(QdrantVectorStore.class), mock(AgentTelemetry.class));
        var chunk = new VideoChunk(0, 300000, "", List.of(), current.segments(), List.of());
        var hit = service.search(null, "二叉树", List.of(chunk)).getFirst();
        assertEquals(42345, hit.startMs());
        assertEquals(45100, hit.endMs());
        assertEquals("今天讲二叉树。", hit.transcript());
        var draft = new AnalysisResult("标题", List.of(), List.of(
                new AnalysisResult.Evidence(0, "ASR", "今天讲二叉树", ""),
                new AnalysisResult.Evidence(0, "OCR", "图表", "")), List.of(), List.of());
        var aligned = TranscriptTiming.align(current, draft);
        assertTrue(aligned.toMarkdown().contains("[00:42.345]"));
        assertEquals(0, aligned.evidence().getLast().timestampMs());
        var checkpoints = mock(AgentCheckpointService.class);
        when(checkpoints.loadResult(7L, "goal", AnalysisMode.GENERAL))
                .thenReturn(new AgentState("goal", null, draft, null, 1));
        var status = new AnalysisStatusService(checkpoints, mock(AnalysisDispatchService.class));
        assertTrue(status.current(7L, "goal", AnalysisMode.GENERAL, media).result().contains("[00:42.345]"));
    }
}
