package com.example.server.utils;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.example.server.service.AnalysisStoppedException;
import okhttp3.MediaType;
import okhttp3.MultipartBody;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.TimeUnit;

@Component
public class SiliconFlowAsrClient {

    private static final Logger log = LoggerFactory.getLogger(SiliconFlowAsrClient.class);
    private static final int MAX_ATTEMPTS = 3;

    private final String apiKey;
    private final String transcriptionUrl;
    private final String model;
    private final OkHttpClient client = new OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.MINUTES)
            .writeTimeout(3, TimeUnit.MINUTES)
            .retryOnConnectionFailure(true)
            .build();

    public SiliconFlowAsrClient(@Value("${ai.deepseek.api-key}") String apiKey,
                          @Value("${ai.asr.url}") String transcriptionUrl,
                          @Value("${ai.asr.model}") String model) {
        this.apiKey = apiKey;
        this.transcriptionUrl = transcriptionUrl;
        this.model = model;
    }

    public String audioToText(String filePath) {
        File file = new File(filePath);
        if (!file.isFile()) throw new IllegalStateException("ASR audio file does not exist");

        Exception lastError = null;
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            try {
                return execute(file).strip();
            } catch (IOException e) {
                lastError = e;
                log.warn("asr_attempt_failed attempt={} file={}", attempt + 1, file.getName(), e);
                if (attempt < MAX_ATTEMPTS - 1) waitBeforeRetry(attempt);
            }
        }
        String reason = lastError instanceof RetryableAsrException
                ? lastError.getMessage() : "连接失败或请求超时";
        throw new AnalysisStoppedException("语音识别失败，" + reason + "，已达到重试上限", lastError);
    }

    private String execute(File file) throws IOException {
        RequestBody requestBody = new MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("file", file.getName(),
                        RequestBody.create(file, MediaType.parse("audio/wav")))
                .addFormDataPart("model", model)
                .build();
        Request request = new Request.Builder()
                .url(transcriptionUrl)
                .addHeader("Authorization", "Bearer " + apiKey)
                .post(requestBody)
                .build();

        try (Response response = client.newCall(request).execute()) {
            String body = response.body() == null ? "" : response.body().string();
            if (response.isSuccessful()) {
                try {
                    JSONObject json = JSON.parseObject(body);
                    // 只有明确返回空字符串才表示这一片段没有识别出文字。
                    if (json == null || json.get("error") != null || !(json.get("text") instanceof String text)) {
                        throw new AnalysisStoppedException("语音识别失败，服务响应异常或缺少字符串类型的 text 字段", null);
                    }
                    return text;
                } catch (com.alibaba.fastjson2.JSONException e) {
                    throw new AnalysisStoppedException("语音识别失败，服务响应格式异常", e);
                }
            }
            if (response.code() == 429 || response.code() >= 500) {
                throw new RetryableAsrException(response.code() == 429
                        ? "服务限流（HTTP 429）" : "服务异常（HTTP " + response.code() + "）");
            }
            String reason = switch (response.code()) {
                case 401, 403 -> "请检查密钥和模型访问权限";
                case 404 -> "请检查转写地址和模型名称";
                case 400, 422 -> "请检查转写模型和音频格式";
                default -> "服务拒绝了请求";
            };
            throw new AnalysisStoppedException("语音识别失败（HTTP " + response.code() + "），" + reason, null);
        }
    }

    private void waitBeforeRetry(int attempt) {
        try {
            Thread.sleep(1_000L << attempt);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("ASR retry interrupted", e);
        }
    }

    private static class RetryableAsrException extends IOException {
        private RetryableAsrException(String message) {
            super(message);
        }
    }
}
