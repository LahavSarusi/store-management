package com.store.client.net;

import com.google.gson.JsonObject;
import com.store.client.dto.Dtos.ChatMessage;
import com.store.client.dto.Dtos.ChatPeer;
import com.store.client.dto.Dtos.ChatStarted;
import com.store.client.dto.EventType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** The chat set-up messages between client and server. */
class ServerApiChatTest {

    private FakeServer server;
    private Connection connection;
    private ServerApi api;

    @BeforeEach
    void connect() throws Exception {
        server = new FakeServer();
        connection = Connection.open("localhost", server.port());
        api = new ServerApi(connection);
    }

    @AfterEach
    void close() throws Exception {
        connection.close();
        server.close();
    }

    @Test
    void theClientReportsWhereItAcceptsConnections() throws Exception {
        api.chatOnline(40_123);
        JsonObject r = server.nextRequest();
        assertEquals("CHAT_ONLINE", r.get("type").getAsString());
        assertEquals(40_123, r.getAsJsonObject("payload").get("port").getAsInt());
    }

    @Test
    void theConversationIsSentOnlyWhenTheUserSavesIt() throws Exception {
        api.leaveChat("CHAT-0000000a", 3, null);
        JsonObject unsaved = server.nextRequest().getAsJsonObject("payload");
        assertEquals(3, unsaved.get("messageCount").getAsInt());
        assertFalse(unsaved.has("transcript"));

        api.leaveChat("CHAT-0000000a", 1, List.of(new ChatMessage("tlv.cashier", "Hi", 5L)));
        JsonObject saved = server.nextRequest().getAsJsonObject("payload");
        assertEquals("Hi", saved.getAsJsonArray("transcript").get(0).getAsJsonObject().get("text").getAsString());
    }

    @Test
    void theStartEventTellsHowToReachTheOtherSide() throws Exception {
        BlockingQueue<ChatStarted> started = new LinkedBlockingQueue<>();
        ClientEventBus bus = new ClientEventBus(connection, Runnable::run);
        bus.on(EventType.CHAT_STARTED, ChatStarted.class, started::add);
        bus.start();

        server.event("CHAT_STARTED", "{\"sessionId\":\"CHAT-0000000a\",\"participants\":[\"tlv.cashier\",\"hfa.sales\"],"
                + "\"peers\":[{\"username\":\"hfa.sales\",\"host\":\"10.0.0.7\",\"port\":40123,\"key\":\"abc\",\"connect\":true}]}");

        ChatStarted s = started.poll(5, TimeUnit.SECONDS);
        assertNotNull(s);
        assertEquals(List.of(new ChatPeer("hfa.sales", "10.0.0.7", 40_123, "abc", true)), s.peers());
    }
}
