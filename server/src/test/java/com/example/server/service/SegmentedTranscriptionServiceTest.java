package com.example.server.service;

import com.example.server.dto.TranscriptSegment;
import com.example.server.utils.SiliconFlowAsrClient;
import com.example.server.utils.MinioUtils;
import com.example.server.utils.OcrUtils;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import javax.sound.sampled.*;
import java.io.ByteArrayInputStream;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SegmentedTranscriptionServiceTest {
    @TempDir Path dir;

    // 合成有确定起止位置的音调，测试切分与传输，不模拟识别准确率。
    private byte[] pcm(int durationMs, int... ranges) {
        var data = ByteBuffer.allocate(durationMs * 32).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < ranges.length; i += 2) {
            for (int j = ranges[i] * 16; j < ranges[i + 1] * 16; j++) {
                data.putShort(j * 2, (short) (5000 * Math.sin(2 * Math.PI * 440 * j / 16000)));
            }
        }
        return data.array();
    }

    private String input() throws Exception {
        byte[] data = pcm(63000, 500, 1200, 2000, 3000, 59500, 60400, 61500, 63000);
        Path file = dir.resolve("test.wav");
        try (var audio = new AudioInputStream(new ByteArrayInputStream(data),
                new AudioFormat(16000, 16, 1, true, false), data.length / 2)) {
            AudioSystem.write(audio, AudioFileFormat.Type.WAVE, file.toFile());
        }
        return file.toString();
    }

    @Test
    void filtersSilenceAndClicksAndKeepsShortPauses() throws Exception {
        var file = dir.resolve("test.pcm");
        Files.write(file, pcm(5000, 500, 540));
        assertTrue(LocalVoiceActivityDetector.detect(file).isEmpty());
        Files.write(file, pcm(5000, 200, 600, 800, 1300, 3000, 4999));
        var spans = LocalVoiceActivityDetector.detect(file);
        assertEquals(List.of(new LocalVoiceActivityDetector.Span(200, 1300),
                new LocalVoiceActivityDetector.Span(3000, 5000)), spans);
    }

    @Test
    void mergesTheTwoShortBurstsFromTheFailingVideoWithoutShiftingLaterSpeech() throws Exception {
        Path file = dir.resolve("bursts.pcm");
        Files.write(file, pcm(48000, 240, 15300, 16120, 16280, 17120, 17300, 17780, 47720));
        assertEquals(List.of(new LocalVoiceActivityDetector.Span(240, 17300),
                        new LocalVoiceActivityDetector.Span(17780, 47720)),
                LocalVoiceActivityDetector.detect(file));
    }

    @Test
    void mergesShortLeadingSpeechButPreservesLongGapsAndMaximumDuration() throws Exception {
        Path file = dir.resolve("boundaries.pcm");
        Files.write(file, pcm(36000, 200, 400, 1000, 2000, 4000, 4200, 4800, 34700));
        assertEquals(List.of(new LocalVoiceActivityDetector.Span(200, 2000),
                        new LocalVoiceActivityDetector.Span(4000, 4200),
                        new LocalVoiceActivityDetector.Span(4800, 34700)),
                LocalVoiceActivityDetector.detect(file));
    }

    @Test
    void longContinuousSpeechIsBoundedAndContiguous() throws Exception {
        var file = dir.resolve("long.pcm");
        Files.write(file, pcm(62500, 0, 62500));
        var spans = LocalVoiceActivityDetector.detect(file);
        long end = 0;
        for (var span : spans) {
            assertEquals(end, span.startMs());
            assertTrue(span.endMs() - span.startMs() <= 30000);
            end = span.endMs();
        }
        assertEquals(62500, end);
    }

    @Test
    void twoJobsShareThreeSlotsAndKeepTimelineDespiteOutOfOrderHttpResponses() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var active = new AtomicInteger();
        var peak = new AtomicInteger();
        var calls = new AtomicInteger();
        var firstThree = new CountDownLatch(3);
        var filename = Pattern.compile("speech_(\\d+)\\.wav");
        String source = input();
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            server.setExecutor(threads);
            server.createContext("/audio/transcriptions", exchange -> {
                int count = active.incrementAndGet();
                peak.accumulateAndGet(count, Math::max);
                firstThree.countDown();
                try {
                    var body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.ISO_8859_1);
                    var match = filename.matcher(body);
                    if (!body.contains("RIFF") || !body.contains("TeleAI/TeleSpeechASR")
                            || !match.find() || !firstThree.await(5, TimeUnit.SECONDS)) {
                        exchange.sendResponseHeaders(400, -1);
                        return;
                    }
                    calls.incrementAndGet();
                    if (match.group(1).equals("0")) Thread.sleep(150);
                    var response = ("{\"text\":\"片段" + match.group(1) + "\"}").getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, response.length);
                    exchange.getResponseBody().write(response);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    active.decrementAndGet();
                    exchange.close();
                }
            });
            server.start();
            var client = new SiliconFlowAsrClient("test", "http://127.0.0.1:" + server.getAddress().getPort()
                    + "/audio/transcriptions", "TeleAI/TeleSpeechASR");
            var service = new SegmentedTranscriptionService(client, mock(AgentTelemetry.class));
            var first = threads.submit(() -> service.transcribe(source, dir.resolve("a"), null));
            var second = threads.submit(() -> service.transcribe(source, dir.resolve("b"), null));
            var lines = first.get(20, TimeUnit.SECONDS);
            assertEquals(lines, second.get(20, TimeUnit.SECONDS));
            assertEquals(3, peak.get());
            assertEquals(8, calls.get());
            assertEquals(List.of("片段0", "片段1", "片段2", "片段3"),
                    lines.stream().map(TranscriptSegment::text).toList());
            assertEquals(500, lines.getFirst().startMs(), 20);
            assertEquals(59500, lines.get(2).startMs(), 20);
            assertEquals(60400, lines.get(2).endMs(), 20);
            assertEquals(63000, lines.getLast().endMs());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void emptyTextIsAllowedButMissingMalformedOrErrorResponsesStillFail() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var responses = new java.util.ArrayDeque<>(List.of(
                "{\"text\":\"   \"}", "{}", "{\"text\":null}", "{\"text\":[]}",
                "{\"error\":\"rejected\",\"text\":\"\"}", "invalid"));
        server.createContext("/audio/transcriptions", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                byte[] body = responses.removeFirst().getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            var client = new SiliconFlowAsrClient("test", "http://127.0.0.1:" + server.getAddress().getPort()
                    + "/audio/transcriptions", "TeleAI/TeleSpeechASR");
            String source = input();
            assertEquals("", client.audioToText(source));
            for (int i = 0; i < 5; i++) {
                assertThrows(AnalysisStoppedException.class, () -> client.audioToText(source));
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void emptySegmentsDoNotCancelOtherRequestsOrShiftTimestamps() throws Exception {
        var client = mock(SiliconFlowAsrClient.class);
        var telemetry = mock(AgentTelemetry.class);
        when(client.audioToText(anyString())).thenAnswer(call -> switch (
                Path.of(call.getArgument(0, String.class)).getFileName().toString()) {
            case "speech_0.wav" -> "第一句";
            case "speech_3.wav" -> "最后一句";
            default -> "";
        });
        var service = new SegmentedTranscriptionService(client, telemetry);
        var result = service.transcribe(input(), dir.resolve("partial"), "trace");
        assertEquals(List.of("第一句", "最后一句"), result.stream().map(TranscriptSegment::text).toList());
        assertEquals(500, result.getFirst().startMs(), 20);
        assertEquals(61500, result.getLast().startMs(), 20);
        verify(client, times(4)).audioToText(anyString());
        verify(telemetry, times(2)).increment("trace", "asrEmptySegments", 1);
        verify(telemetry, never()).increment("trace", "asrSegmentFailures", 1);
    }

    @Test
    void allEmptySegmentsStopAnalysisAfterCheckingEveryClip() throws Exception {
        var client = mock(SiliconFlowAsrClient.class);
        when(client.audioToText(anyString())).thenReturn("");
        var service = new SegmentedTranscriptionService(client, mock(AgentTelemetry.class));
        var error = assertThrows(AnalysisStoppedException.class,
                () -> service.transcribe(input(), dir.resolve("empty"), null));
        assertTrue(error.getMessage().contains("4 个音频片段均未识别出文字"));
        verify(client, times(4)).audioToText(anyString());
    }

    @Test
    void rejectedRequestStopsWithoutExposingResponseOrRetrying() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var requests = new AtomicInteger();
        server.createContext("/audio/transcriptions", exchange -> {
            try (exchange) {
                requests.incrementAndGet();
                exchange.getRequestBody().readAllBytes();
                byte[] detail = "private detail".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(403, detail.length);
                exchange.getResponseBody().write(detail);
            }
        });
        server.start();
        try {
            var client = new SiliconFlowAsrClient("test", "http://127.0.0.1:" + server.getAddress().getPort()
                    + "/audio/transcriptions", "TeleAI/TeleSpeechASR");
            var error = assertThrows(AnalysisStoppedException.class, () -> client.audioToText(input()));
            assertTrue(error.getMessage().contains("403"));
            assertFalse(error.getMessage().contains("private detail"));
            assertEquals(1, requests.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void successfulOcrCannotHideAnAsrFailure() throws Exception {
        Path image = dir.resolve("frame.png");
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(64, 64,
                java.awt.image.BufferedImage.TYPE_INT_RGB), "png", image.toFile());
        var storage = mock(MinioUtils.class);
        when(storage.readableSource("video")).thenReturn(image.toString());
        var uploaded = new CountDownLatch(1);
        when(storage.uploadLocalFile(any(), anyString(), anyString())).thenAnswer(call -> {
            uploaded.countDown();
            return "frame";
        });
        when(storage.isManagedFile(eq("frame"), anyString())).thenReturn(true);
        var asr = mock(SegmentedTranscriptionService.class);
        var stopped = new AnalysisStoppedException("语音识别失败（HTTP 403）", null);
        when(asr.transcribe(anyString(), any(), anyString())).thenAnswer(call -> {
            assertTrue(uploaded.await(10, TimeUnit.SECONDS));
            throw stopped;
        });
        var ocr = mock(OcrUtils.class);
        when(ocr.recognize(any())).thenReturn("正常画面");
        var pool = new ThreadPoolTaskExecutor();
        pool.setCorePoolSize(2);
        pool.initialize();
        try {
            var service = new VideoContextService(asr, ocr, storage, pool, pool, mock(AgentTelemetry.class));
            var error = assertThrows(IllegalStateException.class, () -> service.build("video", "总结", "trace"));
            assertSame(stopped, AnalysisStoppedException.find(error));
            verify(storage).removeFile("frame");
        } finally {
            pool.shutdown();
        }
    }

    @Test
    void missingAudioTrackIsNotAnAsrOutage() throws Exception {
        Path video = dir.resolve("silent.mp4");
        var process = new ProcessBuilder("ffmpeg", "-nostdin", "-loglevel", "error", "-f", "lavfi", "-i",
                "color=black:s=64x64:d=0.2", "-c:v", "mpeg4", video.toString()).start();
        assertEquals(0, process.waitFor());
        var client = mock(SiliconFlowAsrClient.class);
        var service = new SegmentedTranscriptionService(client, mock(AgentTelemetry.class));
        assertTrue(service.transcribe(video.toString(), dir.resolve("silent"), null).isEmpty());
        verifyNoInteractions(client);
    }

    @Test
    void rejectedSegmentFailsWholeTranscriptAndCleansTemporaryFiles() throws Exception {
        var client = mock(SiliconFlowAsrClient.class);
        when(client.audioToText(anyString())).thenAnswer(call -> {
            if (call.getArgument(0, String.class).endsWith("speech_1.wav")) throw new IllegalArgumentException("400");
            return "其他片段";
        });
        var service = new SegmentedTranscriptionService(client, mock(AgentTelemetry.class));
        var work = dir.resolve("failed");
        assertThrows(IllegalArgumentException.class, () -> service.transcribe(input(), work, null));
        try (var files = Files.list(work)) {
            assertEquals(0, files.count());
        }
    }
}
