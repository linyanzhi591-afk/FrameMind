package com.example.server.service;

import com.example.server.dto.TranscriptSegment;
import com.example.server.utils.SiliconFlowAsrClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

@Service
public class SegmentedTranscriptionService {

    private static final Logger log = LoggerFactory.getLogger(SegmentedTranscriptionService.class);
    private static final int MAX_CONCURRENT = 3;
    // 分析和独立提取文字共用同一个 Spring 单例的配额。
    private final Semaphore slots = new Semaphore(MAX_CONCURRENT, true);
    private final SiliconFlowAsrClient client;
    private final AgentTelemetry telemetry;

    public SegmentedTranscriptionService(SiliconFlowAsrClient client, AgentTelemetry telemetry) {
        this.client = client;
        this.telemetry = telemetry;
    }

    public List<TranscriptSegment> transcribe(String videoPath, Path audioDir, String traceId) throws Exception {
        Files.createDirectories(audioDir);
        Path pcm = audioDir.resolve("audio.pcm");
        try {
            if (!runFfmpeg(videoPath, pcm)) return List.of();
            var spans = LocalVoiceActivityDetector.detect(pcm);
            if (spans.isEmpty()) return List.of();
            List<TranscriptSegment> result = new ArrayList<>(spans.size());
            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                var completed = new ExecutorCompletionService<TranscriptSegment>(executor);
                try {
                    int next = 0;
                    while (result.size() < spans.size()) {
                        while (next < spans.size() && next - result.size() < MAX_CONCURRENT) {
                            int index = next++;
                            completed.submit(() -> recognize(pcm, spans, index, traceId));
                        }
                        result.add(completed.take().get());
                    }
                } catch (ExecutionException e) {
                    // 不用缺片的结果覆盖已有转写，保留原始异常供上层判断是否重试。
                    if (e.getCause() instanceof Exception cause) throw cause;
                    throw e;
                } finally {
                    executor.shutdownNow();
                }
            }
            // 所有分段完成后再过滤，避免空片段影响并发计数或导致等待不存在的任务。
            result.removeIf(segment -> segment.text().isBlank());
            if (result.isEmpty()) {
                throw new AnalysisStoppedException("语音识别失败，检测到的 " + spans.size()
                        + " 个音频片段均未识别出文字", null);
            }
            result.sort(Comparator.comparingLong(TranscriptSegment::startMs));
            return result;
        } finally {
            Files.deleteIfExists(pcm);
        }
    }

    private TranscriptSegment recognize(Path pcm, List<LocalVoiceActivityDetector.Span> spans,
                                        int index, String traceId) throws Exception {
        slots.acquire();
        try {
            var span = spans.get(index);
            Path wav = pcm.resolveSibling("speech_" + index + ".wav");
            try {
                LocalVoiceActivityDetector.writeWav(pcm, spans, index, wav);
                telemetry.increment(traceId, "asrCalls", 1);
                String text = client.audioToText(wav.toString());
                if (text == null) throw new AnalysisStoppedException("语音识别失败，转写服务未返回文本字段", null);
                if (text.isBlank()) telemetry.increment(traceId, "asrEmptySegments", 1);
                return new TranscriptSegment(span.startMs(), span.endMs(), text);
            } finally {
                Files.deleteIfExists(wav);
            }
        } catch (Exception e) {
            telemetry.increment(traceId, "asrSegmentFailures", 1);
            throw e;
        } finally {
            slots.release();
        }
    }

    public List<TranscriptSegment> transcribeFile(String videoPath) {
        Path workDir = Path.of(System.getProperty("java.io.tmpdir"), "transcription-" + UUID.randomUUID());
        try {
            return transcribe(videoPath, workDir, null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("视频转写被中断", e);
        } catch (Exception e) {
            throw new IllegalStateException("视频转写失败", e);
        } finally {
            deleteDirectory(workDir);
        }
    }

    private boolean runFfmpeg(String videoPath, Path pcm) throws Exception {
        Path errors = pcm.resolveSibling("audio-errors.log");
        Process process = new ProcessBuilder("ffmpeg", "-nostdin", "-loglevel", "error", "-y", "-i", videoPath,
                "-vn", "-ac", "1", "-ar", "16000", "-af", "highpass=f=70",
                "-f", "s16le", pcm.toString())
                .redirectError(errors.toFile())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .start();
        try {
            if (!process.waitFor(15, TimeUnit.MINUTES)) {
                process.destroyForcibly();
                throw new IllegalStateException("FFmpeg 执行超时");
            }
            if (process.exitValue() == 0) return true;
            // 无音轨的视频仍可使用画面。解码或读取失败不能当成静音。
            try (var lines = Files.lines(errors, java.nio.charset.StandardCharsets.ISO_8859_1)) {
                if (lines.anyMatch(line -> line.contains("does not contain any stream"))) return false;
            }
            throw new AnalysisStoppedException("语音识别失败，FFmpeg 无法提取音频", null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        } finally {
            if (process.isAlive()) process.destroyForcibly();
            Files.deleteIfExists(errors);
        }
    }

    private void deleteDirectory(Path directory) {
        if (!Files.exists(directory)) return;
        try (var paths = Files.walk(directory)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (Exception e) {
                    log.warn("transcription_temporary_file_cleanup_failed path={}", path, e);
                }
            });
        } catch (Exception e) {
            log.warn("transcription_temporary_directory_cleanup_failed path={}", directory, e);
        }
    }
}
