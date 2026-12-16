package com.example.server.service;

/** 当前分析不能靠整单重试恢复。消息仅使用可展示给用户的固定描述。 */
public final class AnalysisStoppedException extends IllegalStateException {
    public AnalysisStoppedException(String message, Throwable cause) {
        super(message, cause);
    }

    public static AnalysisStoppedException find(Throwable cause) {
        for (int depth = 0; cause != null && depth < 16; depth++, cause = cause.getCause()) {
            if (cause instanceof AnalysisStoppedException stopped) return stopped;
        }
        return null;
    }
}
