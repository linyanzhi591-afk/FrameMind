package com.example.server.dto;

public record TaskEvent(TaskStatus.State state, String result, String message, TaskStage stage,
                        java.util.List<TranscriptSegment> sentences, boolean canRetimestamp) {

    public static TaskEvent of(TaskStatus status, TaskStage stage) {
        return new TaskEvent(status.state(), status.result(), status.message(), stage, status.sentences(), status.canRetimestamp());
    }

    public boolean terminal() {
        return state == TaskStatus.State.COMPLETED || state == TaskStatus.State.FAILED;
    }
}
