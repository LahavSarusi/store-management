package com.store.server.chat;

import com.store.server.protocol.DomainException;
import com.store.server.protocol.ErrorCode;
import com.store.server.util.IdGenerator;

import java.security.SecureRandom;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * One chat as the server knows it (Mediator for call set-up): who takes part, and the secret each pair of
 * participants needs to open their direct connection. Employees never have to find or trust each other on their
 * own - the session introduces them. The messages themselves go from client to client and never pass here.
 * Not thread-safe on its own - guarded by {@link ChatQueueManager}.
 */
public final class ChatSession {

    static final int MAX_MESSAGE_LENGTH = 2_000;
    static final int MAX_TRANSCRIPT_MESSAGES = 10_000;

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final SecureRandom RANDOM = new SecureRandom();

    private final String id;
    private final String initiator;
    private final long startedAt;
    private final Set<String> participants = new LinkedHashSet<>();
    /** Everyone who was ever in the chat, for the log. */
    private final Set<String> everParticipated = new LinkedHashSet<>();
    /** One secret per pair of participants, so nobody can pose as someone else on a direct connection. */
    private final Map<Set<String>, String> linkKeys = new HashMap<>();
    /** Transcripts that leaving participants chose to save. */
    private final List<String> savedTranscripts = new ArrayList<>();
    private int highestCount;

    private ChatSession(String id, String initiator, long startedAt) {
        this.id = id;
        this.initiator = initiator;
        this.startedAt = startedAt;
    }

    public static ChatSession create(String initiator, String other) {
        ChatSession s = new ChatSession(IdGenerator.next("CHAT"), initiator, System.currentTimeMillis());
        s.addParticipant(initiator);
        s.addParticipant(other);
        return s;
    }

    public String id() {
        return id;
    }

    public void addParticipant(String username) {
        participants.add(username);
        everParticipated.add(username);
    }

    public void removeParticipant(String username) {
        participants.remove(username);
        linkKeys.keySet().removeIf(pair -> pair.contains(username));   // a rejoin gets new keys
    }

    public boolean hasParticipant(String username) {
        return participants.contains(username);
    }

    public int participantCount() {
        return participants.size();
    }

    /** Snapshot of current participants. */
    public List<String> participants() {
        return List.copyOf(participants);
    }

    public long startedAt() {
        return startedAt;
    }

    /** The secret shared by {@code a} and {@code b} only; the same for both directions. */
    String linkKey(String a, String b) {
        return linkKeys.computeIfAbsent(Set.of(a, b), pair -> {
            byte[] secret = new byte[16];
            RANDOM.nextBytes(secret);
            return HexFormat.of().formatHex(secret);
        });
    }

    /**
     * Takes a leaving participant's account of the chat.
     * @param transcript their copy of the conversation, or null when they did not choose to save it
     */
    void report(String username, int messageCount, List<ChatMessage> transcript) {
        if (transcript != null) {
            validate(transcript);
            savedTranscripts.add(format(username, transcript));
        }
        highestCount = Math.max(highestCount, messageCount);
    }

    /** @param countKnown false when the chat ended because a connection dropped, so nobody reported the count */
    ChatMetadata metadata(boolean countKnown) {
        return new ChatMetadata(id, initiator, List.copyOf(everParticipated), startedAt,
                System.currentTimeMillis(), countKnown ? highestCount : ChatMetadata.UNKNOWN_COUNT);
    }

    /** Every saved copy of the conversation as one text, or null when nobody saved it. */
    String savedTranscript() {
        return savedTranscripts.isEmpty() ? null : String.join("\n", savedTranscripts);
    }

    /** The transcript comes from a client, so it may only quote people who really were in this chat. */
    private void validate(List<ChatMessage> transcript) {
        if (transcript.size() > MAX_TRANSCRIPT_MESSAGES) {
            throw new DomainException(ErrorCode.BAD_REQUEST, "The transcript is too long to save");
        }
        for (ChatMessage m : transcript) {
            if (m == null || m.from() == null || !everParticipated.contains(m.from())
                    || m.text() == null || m.text().length() > MAX_MESSAGE_LENGTH) {
                throw new DomainException(ErrorCode.BAD_REQUEST, "The transcript contains an invalid message");
            }
        }
    }

    /** Human-readable transcript for saving to a .txt file. */
    private String format(String savedBy, List<ChatMessage> messages) {
        StringBuilder sb = new StringBuilder()
                .append("Chat ").append(id).append('\n')
                .append("Participants: ").append(String.join(", ", everParticipated)).append('\n')
                .append("Started: ").append(format(startedAt)).append('\n')
                .append("Saved by: ").append(savedBy).append('\n')
                .append("----------------------------------------\n");
        for (ChatMessage m : messages) {
            // A line break inside a message could pass for another participant's line.
            sb.append('[').append(format(m.timestamp())).append("] ")
              .append(m.from()).append(": ").append(m.text().replaceAll("\\R", " ")).append('\n');
        }
        return sb.toString();
    }

    private static String format(long epochMillis) {
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMillis), ZoneId.systemDefault()).format(TIME);
    }
}
