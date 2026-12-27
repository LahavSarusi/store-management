package com.store.client.peer;

/**
 * One line of the client-to-client protocol, as JSON.
 * <pre>
 * {"type":"HELLO","sessionId":"CHAT-1f3a9c2e","from":"tlv.cashier","key":"..."}   first line, from the side that connects
 * {"type":"WELCOME"}                                                              the other side accepts it
 * {"type":"MESSAGE","text":"Do you have SH-002?"}                                 from then on, both ways
 * </pre>
 * A MESSAGE does not say who wrote it: that was settled by the key in HELLO.
 */
record PeerMessage(Type type, String sessionId, String from, String key, String text) {

    enum Type { HELLO, WELCOME, MESSAGE }

    static PeerMessage hello(String sessionId, String from, String key) {
        return new PeerMessage(Type.HELLO, sessionId, from, key, null);
    }

    static PeerMessage welcome() {
        return new PeerMessage(Type.WELCOME, null, null, null, null);
    }

    static PeerMessage message(String text) {
        return new PeerMessage(Type.MESSAGE, null, null, null, text);
    }
}
