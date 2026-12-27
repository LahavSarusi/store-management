package com.store.server.chat;

/**
 * One chat line of a transcript. Messages travel directly between the clients, so the server only sees them
 * when a participant chooses to save the conversation on leaving.
 */
public record ChatMessage(String from, String text, long timestamp) { }
