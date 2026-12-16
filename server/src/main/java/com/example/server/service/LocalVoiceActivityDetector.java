package com.example.server.service;

import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** 对单声道、16 kHz、16 位小端 PCM 做本地能量型 VAD。 */
final class LocalVoiceActivityDetector {
    private static final int FRAME_MS = 20;
    private static final int BYTES_PER_MS = 32;
    private static final int PAUSE_FRAMES = 440 / FRAME_MS;
    private static final int MAX_FRAMES = 30000 / FRAME_MS;
    private static final int SHORT_MS = 500;
    private static final int MERGE_GAP_MS = 1000;
    private static final int PAD_MS = 100;

    record Span(long startMs, long endMs) {}

    static List<Span> detect(Path pcm) throws IOException, InterruptedException {
        long bytes = Files.size(pcm);
        byte[] frame = new byte[FRAME_MS * BYTES_PER_MS];
        int[] energy = new int[Math.toIntExact((bytes + frame.length - 1) / frame.length)];
        try (var input = new BufferedInputStream(Files.newInputStream(pcm))) {
            for (int i = 0; i < energy.length; i++) {
                if (Thread.interrupted()) throw new InterruptedException();
                int count = input.readNBytes(frame, 0, frame.length);
                long sum = 0;
                for (int j = 0; j < count; j += 2) {
                    int sample = (frame[j] & 255) | (frame[j + 1] << 8);
                    sum += sample * sample;
                }
                energy[i] = (int) Math.sqrt(sum / (count / 2));
            }
        }
        if (energy.length == 0) return List.of();
        // 低分位估计背景音，连续讲话时限制阈值，避免把整段语音当成噪声。
        int[] sorted = energy.clone();
        Arrays.sort(sorted);
        int threshold = Math.max(60, Math.min(600,
                Math.min(sorted[sorted.length / 10] * 3, sorted[sorted.length * 95 / 100] / 4)));
        List<Span> spans = new ArrayList<>();
        int start = -1, last = -1, active = 0;
        for (int i = 0; i <= energy.length; i++) {
            if (i < energy.length && energy[i] >= threshold) {
                if (start < 0) start = i;
                last = i;
                active++;
            }
            if (start < 0 || (i < energy.length && i - last < PAUSE_FRAMES)) continue;
            if (active >= 6) {
                // 长句优先在最后五秒的低能量位置分割，避免制造极短尾片。
                while (last + 1 - start > MAX_FRAMES) {
                    int cut = start + MAX_FRAMES - 250;
                    for (int j = cut + 1; j <= Math.min(start + MAX_FRAMES, last - 10); j++) {
                        if (energy[j] <= energy[cut]) cut = j;
                    }
                    spans.add(new Span((long) start * FRAME_MS, (long) cut * FRAME_MS));
                    start = cut;
                }
                spans.add(new Span((long) start * FRAME_MS,
                        Math.min((long) (last + 1) * FRAME_MS, (bytes + BYTES_PER_MS - 1) / BYTES_PER_MS)));
            }
            start = -1;
            active = 0;
        }
        return mergeShortSpans(spans);
    }

    // 优先给极短片段补上前后语境，孤立的短句仍然保留。合并后沿用原始时间轴。
    private static List<Span> mergeShortSpans(List<Span> spans) {
        List<Span> merged = new ArrayList<>(spans.size());
        for (Span next : spans) {
            if (!merged.isEmpty()) {
                Span last = merged.getLast();
                boolean shortClip = last.endMs() - last.startMs() < SHORT_MS
                        || next.endMs() - next.startMs() < SHORT_MS;
                if (shortClip && next.startMs() - last.endMs() <= MERGE_GAP_MS
                        && next.endMs() - last.startMs() <= (long) MAX_FRAMES * FRAME_MS) {
                    merged.set(merged.size() - 1, new Span(last.startMs(), next.endMs()));
                    continue;
                }
            }
            merged.add(next);
        }
        return merged;
    }

    static void writeWav(Path pcm, List<Span> spans, int index, Path output) throws IOException {
        Span span = spans.get(index);
        // 只在静音区补边，连续片段不重复上传相同语音。时间戳保持检测到的原始位置。
        long from = Math.max(index == 0 ? 0 : spans.get(index - 1).endMs(), span.startMs() - PAD_MS);
        long to = span.endMs() + PAD_MS;
        if (index + 1 < spans.size()) to = Math.min(to, spans.get(index + 1).startMs());
        try (var channel = java.nio.channels.FileChannel.open(pcm)) {
            channel.position(from * BYTES_PER_MS);
            var input = java.nio.channels.Channels.newInputStream(channel);
            long length = Math.min(Files.size(pcm), to * BYTES_PER_MS) - from * BYTES_PER_MS;
            var format = new AudioFormat(16000, 16, 1, true, false);
            try (var audio = new AudioInputStream(input, format, length / 2)) {
                AudioSystem.write(audio, AudioFileFormat.Type.WAVE, output.toFile());
            }
        }
    }
}
