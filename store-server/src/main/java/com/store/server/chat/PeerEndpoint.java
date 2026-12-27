package com.store.server.chat;

/**
 * Where an employee's client accepts direct chat connections. The host is the address the server sees on the
 * employee's own connection, never something the client claims; only the port is reported by the client.
 */
public record PeerEndpoint(String host, int port) { }
