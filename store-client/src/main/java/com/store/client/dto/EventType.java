package com.store.client.dto;

/** Unsolicited server pushes; mirrors {@code com.store.server.protocol.EventType}. */
public enum EventType {
    /** Branch scope: inventory of the user's branch changed. */
    INVENTORY_UPDATED,
    /** Global scope: a customer was created, edited or upgraded. */
    CUSTOMER_UPDATED,
    CHAT_STARTED,
    /** Someone tried to reach this user's branch; the attempt is reserved for this user to call back. */
    CHAT_PENDING_REQUEST,
    /** Sent when this user becomes free: other attempts to reach the branch in the meantime. */
    CHAT_MISSED_REQUESTS,
    /** The attempts still waiting for a call back from this user's branch changed. */
    CHAT_WAITING_LIST,
    /** Who can chat, and who of them is busy, changed. */
    CHAT_PRESENCE,
    CHAT_PARTICIPANT_JOINED,
    CHAT_PARTICIPANT_LEFT,
    CHAT_ENDED,
    /** The server closed this session (account changed or deleted, shutdown). */
    FORCED_LOGOUT
}
