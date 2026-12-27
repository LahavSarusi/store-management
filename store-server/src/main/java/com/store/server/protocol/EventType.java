package com.store.server.protocol;

/** Unsolicited server-to-client push notifications. */
public enum EventType {
    /** Branch scope: inventory of the receiver's branch changed. */
    INVENTORY_UPDATED,
    /** Global scope: a customer was created, edited or upgraded. */
    CUSTOMER_UPDATED,
    CHAT_STARTED,
    /** Someone tried to reach the receiver's branch; the attempt is reserved for the receiver to call back. */
    CHAT_PENDING_REQUEST,
    /** Sent when the receiver becomes free: other attempts to reach their branch in the meantime. */
    CHAT_MISSED_REQUESTS,
    /** Branch scope: the attempts still waiting for a call back changed. */
    CHAT_WAITING_LIST,
    /** Who can chat, and who of them is busy, changed. */
    CHAT_PRESENCE,
    CHAT_PARTICIPANT_JOINED,
    CHAT_PARTICIPANT_LEFT,
    CHAT_ENDED,
    /** The server closed this session (account deleted, shutdown). */
    FORCED_LOGOUT
}
