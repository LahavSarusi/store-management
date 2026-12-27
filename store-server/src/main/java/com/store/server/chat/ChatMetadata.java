package com.store.server.chat;

import java.util.List;

/**
 * What gets logged about every chat, whether or not the transcript is saved. {@code messageCount} is reported by
 * the participant whose leaving ended the chat; it is {@link #UNKNOWN_COUNT} when their connection dropped.
 */
public record ChatMetadata(String sessionId,
                           String initiator,
                           List<String> participants,
                           long startedAt,
                           long endedAt,
                           int messageCount) {

    public static final int UNKNOWN_COUNT = -1;
}
