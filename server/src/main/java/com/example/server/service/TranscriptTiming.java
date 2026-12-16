package com.example.server.service;

import com.alibaba.fastjson2.JSON;
import com.example.server.dto.AnalysisResult;
import com.example.server.dto.TranscriptSegment;
import com.example.server.dto.VideoContext;
import com.example.server.entity.MediaFile;

import java.util.List;
import java.util.Locale;
import java.util.TreeMap;
import java.util.stream.Collectors;

final class TranscriptTiming {
    private TranscriptTiming() {}

    static List<TranscriptSegment> read(MediaFile media) {
        if (media == null || media.getTranscriptSegments() == null || media.getTranscriptSegments().isBlank()) {
            return List.of();
        }
        return JSON.parseArray(media.getTranscriptSegments(), TranscriptSegment.class);
    }

    // 补转后以新语音重建分钟窗口，保留检查点中的画面和 OCR。
    static VideoContext refresh(VideoContext context, MediaFile media) {
        return withSentences(context, read(media));
    }

    static VideoContext withSentences(VideoContext context, List<TranscriptSegment> sentences) {
        if (sentences.isEmpty()) return context;
        var windows = new TreeMap<Long, VideoContext.VideoSegment>();
        for (var old : context.segments()) {
            if (!old.ocrTexts().isEmpty() || !old.evidenceFrames().isEmpty()) {
                windows.put(old.startMs(), new VideoContext.VideoSegment(old.startMs(), old.endMs(),
                        "", old.ocrTexts(), old.evidenceFrames()));
            }
        }
        var groups = sentences.stream().collect(Collectors.groupingBy(s -> s.startMs() / 60000 * 60000));
        groups.forEach((start, lines) -> {
            var old = windows.get(start);
            windows.put(start, new VideoContext.VideoSegment(start, start + 60000,
                    lines.stream().map(TranscriptSegment::text).collect(Collectors.joining("\n")),
                    old == null ? List.of() : old.ocrTexts(), old == null ? List.of() : old.evidenceFrames(), lines));
        });
        return new VideoContext(context.source(), context.userGoal(), List.copyOf(windows.values()));
    }

    static AnalysisResult align(VideoContext context, AnalysisResult draft) {
        if (draft == null || context.segments().stream().allMatch(s -> s.sentences().isEmpty())) return draft;
        var evidence = draft.evidence().stream().map(item -> {
            String quote = normalize(item.content());
            if (!item.source().toUpperCase(Locale.ROOT).startsWith("ASR") || quote.isEmpty()) return item;
            return context.segments().stream()
                    .filter(w -> w.startMs() <= item.timestampMs() && item.timestampMs() < w.endMs())
                    .flatMap(w -> w.sentences().stream())
                    .filter(line -> normalize(line.text()).contains(quote))
                    .min(java.util.Comparator.comparingLong(line -> Math.abs(line.startMs() - item.timestampMs())))
                    .map(line -> new AnalysisResult.Evidence(line.startMs(), item.source(), item.content(), item.claim()))
                    .orElse(item);
        }).toList();
        return new AnalysisResult(draft.title(), draft.conclusions(), evidence, draft.suggestions(), draft.sections());
    }

    private static String normalize(String text) {
        return text.toLowerCase(Locale.ROOT).replaceAll("[\\p{P}\\p{S}\\s]+", "");
    }
}
