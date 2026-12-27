package com.store.server.chat;

import com.store.server.TestSupport.InMemoryPendingChatDao;
import com.store.server.TestSupport.RecordingEventBus;
import com.store.server.TestSupport.RecordingLogger;
import com.store.server.model.Employee;
import com.store.server.model.Role;
import com.store.server.protocol.DomainException;
import com.store.server.protocol.ErrorCode;
import com.store.server.protocol.EventType;
import com.store.server.protocol.ServerEvent;
import com.store.server.protocol.dto.Dtos.ChatParticipant;
import com.store.server.protocol.dto.Dtos.ChatPeer;
import com.store.server.protocol.dto.Dtos.ChatPending;
import com.store.server.protocol.dto.Dtos.ChatPresence;
import com.store.server.protocol.dto.Dtos.ChatStarted;
import com.store.server.protocol.dto.Dtos.ChatWaitingList;
import com.store.server.protocol.dto.Dtos.EmployeePresence;
import com.store.server.protocol.dto.Dtos.WaitingRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import static com.store.server.TestSupport.employee;
import static org.junit.jupiter.api.Assertions.*;

class ChatQueueManagerTest {

    private final Employee tlvCashier = employee("tlv.cashier", "TLV", Role.CASHIER);
    private final Employee tlvManager = employee("tlv.manager", "TLV", Role.SHIFT_MANAGER);
    private final Employee hfaSales = employee("hfa.sales", "HFA", Role.SALESPERSON);
    private final Employee hfaCashier = employee("hfa.cashier", "HFA", Role.CASHIER);

    private RecordingEventBus bus;
    private RecordingLogger logger;
    private InMemoryPendingChatDao pending;
    private ChatQueueManager chat;

    @BeforeEach
    void setUp() {
        bus = new RecordingEventBus();
        logger = new RecordingLogger();
        pending = new InMemoryPendingChatDao();
        chat = new ChatQueueManager(bus, pending, logger);
    }

    @Test
    void connectsImmediatelyWhenSomeoneInTargetBranchIsFree() {
        online(tlvCashier);
        online(hfaSales);

        ChatRequestResult r = chat.requestChat(tlvCashier, "HFA");

        assertEquals(ChatRequestResult.Status.CONNECTED, r.status());
        assertTrue(bus.userGot("tlv.cashier", EventType.CHAT_STARTED));
        assertTrue(bus.userGot("hfa.sales", EventType.CHAT_STARTED));
        assertEquals(AvailabilityStatus.IN_CHAT, chat.statusOf("hfa.sales"));
    }

    @Test
    void queuesWhenNobodyIsFreeAndNotifiesTargetWhenTheyBecomeAvailable() {
        online(tlvCashier);
        ChatRequestResult r = chat.requestChat(tlvCashier, "HFA");
        assertEquals(ChatRequestResult.Status.QUEUED, r.status());
        assertEquals(1, r.position());
        assertEquals(1, pending.store.size(), "queued request must be saved on the server");

        online(hfaSales);   // becomes available -> receives the pending request

        ServerEvent offer = bus.toUser("hfa.sales").stream()
                .filter(e -> e.event() == EventType.CHAT_PENDING_REQUEST).findFirst().orElseThrow();
        assertEquals(r.requestId(), ((ChatPending) offer.payload()).requestId());

        ChatSession s = chat.accept(hfaSales, r.requestId());
        assertTrue(s.hasParticipant("tlv.cashier") && s.hasParticipant("hfa.sales"));
        assertTrue(pending.store.isEmpty());
        assertTrue(bus.userGot("tlv.cashier", EventType.CHAT_STARTED));
    }

    @Test
    void requestsAreServedInFifoOrder() {
        online(tlvCashier);
        online(tlvManager);
        ChatRequestResult first = chat.requestChat(tlvCashier, "HFA");
        ChatRequestResult second = chat.requestChat(tlvManager, "HFA");
        assertEquals(2, second.position());

        online(hfaSales);
        online(hfaCashier);

        assertEquals(first.requestId(), offeredRequestId("hfa.sales"));
        assertEquals(second.requestId(), offeredRequestId("hfa.cashier"));
    }

    @Test
    void duplicateRequestReturnsExistingPlaceInQueue() {
        online(tlvCashier);
        ChatRequestResult a = chat.requestChat(tlvCashier, "HFA");
        ChatRequestResult b = chat.requestChat(tlvCashier, "HFA");
        assertEquals(a.requestId(), b.requestId());
        assertEquals(1, pending.store.size());
    }

    @Test
    void chatMustBeInterBranch() {
        online(tlvCashier);
        DomainException e = assertThrows(DomainException.class, () -> chat.requestChat(tlvCashier, "TLV"));
        assertEquals(ErrorCode.BAD_REQUEST, e.code());
    }

    @Test
    void shiftManagerCanJoinButCashierCannot() {
        String id = startChat();
        online(tlvManager);

        chat.join(tlvManager, id);
        assertTrue(bus.userGot("hfa.sales", EventType.CHAT_PARTICIPANT_JOINED));
        assertEquals(1, chat.listActive().size());
        assertEquals(3, chat.listActive().get(0).participants().size());

        online(hfaCashier);
        DomainException e = assertThrows(DomainException.class, () -> chat.join(hfaCashier, id));
        assertEquals(ErrorCode.FORBIDDEN, e.code());
    }

    @Test
    void theServerIntroducesTheTwoSidesInsteadOfRelayingMessages() {
        String id = startChat();

        ChatStarted forRequester = last("tlv.cashier", EventType.CHAT_STARTED, ChatStarted.class);
        ChatStarted forTarget = last("hfa.sales", EventType.CHAT_STARTED, ChatStarted.class);
        ChatPeer sales = forRequester.peers().get(0);
        ChatPeer cashier = forTarget.peers().get(0);

        assertEquals(id, forRequester.sessionId());
        assertEquals("hfa.sales", sales.username());
        assertEquals(endpointOf(hfaSales), new PeerEndpoint(sales.host(), sales.port()));
        assertEquals(endpointOf(tlvCashier), new PeerEndpoint(cashier.host(), cashier.port()));
        assertTrue(sales.connect(), "the requester opens the connection");
        assertFalse(cashier.connect(), "the target waits for it, so the two never cross");
        assertEquals(sales.key(), cashier.key(), "both sides hold the same secret");
        assertTrue(sales.key().length() >= 32);
    }

    @Test
    void onlyTheParticipantsGetTheSecretOfAChat() {
        online(hfaCashier);
        online(tlvManager);
        online(tlvCashier);
        chat.requestChat(tlvCashier, "HFA");   // hfa.cashier is the free one

        String key = last("tlv.cashier", EventType.CHAT_STARTED, ChatStarted.class).peers().get(0).key();
        assertTrue(bus.toUser("tlv.manager").stream().noneMatch(e -> e.toString().contains(key)));
        assertTrue(logger.entries.stream().noneMatch(e -> e.details().contains(key)), "secrets are not logged");
    }

    @Test
    void leavingEndsChatLogsItAndFreesTheOtherSideForTheNextRequest() {
        String id = startChat();

        online(tlvManager);
        ChatRequestResult waiting = chat.requestChat(tlvManager, "HFA");   // hfa.sales busy -> queued
        assertEquals(ChatRequestResult.Status.QUEUED, waiting.status());

        chat.leave(tlvCashier, id, 1, List.of(new ChatMessage("hfa.sales", "hello", 1_700_000_000_000L)));

        assertTrue(bus.userGot("hfa.sales", EventType.CHAT_ENDED));
        assertEquals(1, logger.chats.size());
        assertNotNull(logger.chats.get(0).transcript());
        assertTrue(logger.chats.get(0).transcript().contains("hfa.sales: hello"));
        assertTrue(logger.chats.get(0).transcript().contains("Saved by: tlv.cashier"));
        assertEquals(1, logger.chats.get(0).metadata().messageCount());
        assertEquals(waiting.requestId(), offeredRequestId("hfa.sales"));
    }

    @Test
    void transcriptIsNotSavedUnlessRequested() {
        String id = startChat();
        chat.leave(hfaSales, id, 4, null);
        assertEquals(4, logger.chats.get(0).metadata().messageCount());
        assertNull(logger.chats.get(0).transcript());
        assertEquals(2, logger.chats.get(0).metadata().participants().size());
    }

    @Test
    void disconnectEndsChatAndKeepsOwnQueuedRequests() {
        String id = startChat();
        chat.onDisconnect(hfaSales);
        assertTrue(bus.userGot("tlv.cashier", EventType.CHAT_ENDED));
        assertEquals(AvailabilityStatus.AVAILABLE, chat.statusOf("tlv.cashier"));
        assertEquals(AvailabilityStatus.OFFLINE, chat.statusOf("hfa.sales"));
        assertTrue(chat.listActive().isEmpty());
        assertThrows(DomainException.class, () -> chat.leave(tlvCashier, id, 0, null), "the chat is over");
        assertEquals(ChatMetadata.UNKNOWN_COUNT, logger.chats.get(0).metadata().messageCount());
    }

    @Test
    void pendingRequestsSurviveServerRestart() {
        online(tlvCashier);
        ChatRequestResult r = chat.requestChat(tlvCashier, "HFA");

        ChatQueueManager restarted = new ChatQueueManager(bus, pending, logger);
        restarted.goOnline(tlvCashier, endpointOf(tlvCashier));
        restarted.goOnline(hfaSales, endpointOf(hfaSales));

        assertEquals(r.requestId(), offeredRequestId("hfa.sales"));
        assertNotNull(restarted.accept(hfaSales, r.requestId()));
    }

    @Test
    void declinedRequestIsOfferedToAColleague() {
        online(tlvCashier);
        ChatRequestResult r = chat.requestChat(tlvCashier, "HFA");
        online(hfaSales);
        online(hfaCashier);   // hfa.sales already holds the offer, nothing for hfa.cashier yet
        assertNull(offeredRequestId("hfa.cashier"));

        chat.decline(hfaSales, r.requestId());

        assertEquals(r.requestId(), offeredRequestId("hfa.cashier"));
        assertThrows(DomainException.class, () -> chat.accept(hfaSales, r.requestId()));
    }

    @Test
    void acceptFailsGracefullyWhenRequesterLeftAndRequestStaysQueued() {
        online(tlvCashier);
        ChatRequestResult r = chat.requestChat(tlvCashier, "HFA");
        online(hfaSales);          // gets the offer
        chat.onDisconnect(tlvCashier);   // requester leaves before it is accepted

        DomainException e = assertThrows(DomainException.class, () -> chat.accept(hfaSales, r.requestId()));
        assertEquals(ErrorCode.CONFLICT, e.code());
        assertEquals(1, pending.store.size());
    }

    /** Starts tlv.cashier <-> hfa.sales and returns the session id. */
    private String startChat() {
        online(tlvCashier);
        online(hfaSales);
        return chat.requestChat(tlvCashier, "HFA").sessionId();
    }

    private String offeredRequestId(String username) {
        return bus.toUser(username).stream()
                .filter(e -> e.event() == EventType.CHAT_PENDING_REQUEST)
                .map(e -> ((ChatPending) e.payload()).requestId())
                .reduce((a, b) -> b)   // latest offer
                .orElse(null);
    }

    @Test
    void requestOfAnAbsentRequesterDoesNotBlockTheQueueAndIsOfferedWhenTheyReturn() {
        online(tlvCashier);
        online(tlvManager);
        ChatRequestResult first = chat.requestChat(tlvCashier, "HFA");
        ChatRequestResult second = chat.requestChat(tlvManager, "HFA");
        chat.onDisconnect(tlvCashier);   // the head of the queue can't be served now

        online(hfaSales);
        assertEquals(second.requestId(), offeredRequestId("hfa.sales"), "the next servable request is offered");

        online(hfaCashier);
        assertNull(offeredRequestId("hfa.cashier"), "nothing servable is left");
        assertEquals(2, pending.store.size(), "the skipped request is still saved");

        online(tlvCashier);        // requester is back -> a free employee gets the request
        assertEquals(first.requestId(), offeredRequestId("hfa.cashier"));
    }

    @Test
    void afterAFailedAcceptTheEmployeeIsOfferedTheNextRequest() {
        online(tlvCashier);
        online(tlvManager);
        ChatRequestResult first = chat.requestChat(tlvCashier, "HFA");
        ChatRequestResult second = chat.requestChat(tlvManager, "HFA");
        online(hfaSales);          // offered the first request
        chat.onDisconnect(tlvCashier);

        assertThrows(DomainException.class, () -> chat.accept(hfaSales, first.requestId()));

        assertEquals(second.requestId(), offeredRequestId("hfa.sales"));
    }

    @Test
    void requestingAgainWhileTheRequestIsOfferedDoesNotQueueItTwice() {
        online(tlvCashier);
        ChatRequestResult a = chat.requestChat(tlvCashier, "HFA");
        online(hfaSales);          // the request is now offered, no longer in the queue

        ChatRequestResult b = chat.requestChat(tlvCashier, "HFA");

        assertEquals(ChatRequestResult.Status.QUEUED, b.status());
        assertEquals(a.requestId(), b.requestId());
        assertEquals(1, pending.store.size());
    }

    // ------------------------------------------------------------------ shift manager join

    @Test
    void aJoiningManagerConnectsToEveryoneAndTheyExpectTheManager() {
        String id = startChat();
        online(tlvManager);

        chat.join(tlvManager, id);

        ChatParticipant forManager = last("tlv.manager", EventType.CHAT_PARTICIPANT_JOINED, ChatParticipant.class);
        Map<String, ChatPeer> peers = forManager.peers().stream()
                .collect(Collectors.toMap(ChatPeer::username, Function.identity()));
        assertEquals(Set.of("tlv.cashier", "hfa.sales"), peers.keySet());
        assertTrue(peers.values().stream().allMatch(ChatPeer::connect), "the newcomer opens every connection");
        assertNotEquals(peers.get("tlv.cashier").key(), peers.get("hfa.sales").key(), "one secret per pair");

        for (String user : List.of("tlv.cashier", "hfa.sales")) {
            ChatParticipant forOther = last(user, EventType.CHAT_PARTICIPANT_JOINED, ChatParticipant.class);
            assertEquals(1, forOther.peers().size());
            ChatPeer manager = forOther.peers().get(0);
            assertEquals("tlv.manager", manager.username());
            assertFalse(manager.connect());
            assertEquals(peers.get(user).key(), manager.key());
        }
    }

    @Test
    void theChatGoesOnWhenOneOfThreeLeavesAndTheirSavedCopyIsKept() {
        String id = startChat();
        online(tlvManager);
        chat.join(tlvManager, id);

        chat.leave(tlvCashier, id, 2, List.of(new ChatMessage("tlv.cashier", "bye", 1_700_000_000_000L)));

        assertTrue(logger.chats.isEmpty(), "the chat is still running");
        assertEquals(List.of("hfa.sales", "tlv.manager"), chat.listActive().get(0).participants());
        assertEquals("tlv.cashier",
                last("hfa.sales", EventType.CHAT_PARTICIPANT_LEFT, ChatParticipant.class).user());

        chat.leave(tlvManager, id, 1, null);

        assertEquals(1, logger.chats.size());
        assertTrue(logger.chats.get(0).transcript().contains("tlv.cashier: bye"));
        assertEquals(2, logger.chats.get(0).metadata().messageCount(), "the fullest count seen by a leaver");
        assertEquals(3, logger.chats.get(0).metadata().participants().size());
    }

    @Test
    void aManagerWhoRejoinsGetsNewSecrets() {
        String id = startChat();
        online(tlvManager);
        chat.join(tlvManager, id);
        String before = last("tlv.manager", EventType.CHAT_PARTICIPANT_JOINED, ChatParticipant.class).peers().get(0).key();
        chat.leave(tlvManager, id, 0, null);

        chat.join(tlvManager, id);

        assertNotEquals(before,
                last("tlv.manager", EventType.CHAT_PARTICIPANT_JOINED, ChatParticipant.class).peers().get(0).key());
    }

    // ------------------------------------------------------------------ transcripts sent by clients

    @Test
    void aTranscriptMayOnlyQuotePeopleWhoWereInTheChat() {
        String id = startChat();
        DomainException e = assertThrows(DomainException.class, () -> chat.leave(tlvCashier, id, 1,
                List.of(new ChatMessage("hfa.cashier", "I was never here", 1L))));
        assertEquals(ErrorCode.BAD_REQUEST, e.code());
        assertThrows(DomainException.class, () -> chat.leave(tlvCashier, id, 1,
                List.of(new ChatMessage("hfa.sales", "x".repeat(ChatSession.MAX_MESSAGE_LENGTH + 1), 1L))));

        assertEquals(1, chat.listActive().size(), "a refused leave changes nothing");
        assertEquals(AvailabilityStatus.IN_CHAT, chat.statusOf("tlv.cashier"));
    }

    @Test
    void aLineBreakInAMessageCannotForgeAnotherLine() {
        String id = startChat();
        chat.leave(tlvCashier, id, 1,
                List.of(new ChatMessage("tlv.cashier", "hi\n[2026-01-01 00:00:00] hfa.sales: I agree", 1L)));
        assertTrue(logger.chats.get(0).transcript().lines().noneMatch(l -> l.startsWith("[2026-01-01 00:00:00]")));
    }

    // ------------------------------------------------------------------ who is busy

    @Test
    void everyoneSeesWhichEmployeesAreBusy() {
        online(hfaCashier);
        assertEquals(Map.of("hfa.cashier", AvailabilityStatus.AVAILABLE), presenceSeenBy("hfa.cashier"));

        online(tlvCashier);
        online(hfaSales);
        chat.requestChat(tlvCashier, "HFA");   // hfa.cashier, first in the alphabet, takes it

        Map<String, AvailabilityStatus> expected = Map.of("tlv.cashier", AvailabilityStatus.IN_CHAT,
                "hfa.cashier", AvailabilityStatus.IN_CHAT, "hfa.sales", AvailabilityStatus.AVAILABLE);
        assertEquals(expected, presenceSeenBy("hfa.sales"));
        assertEquals(expected, presenceSeenBy("tlv.cashier"));

        chat.onDisconnect(tlvCashier);
        assertEquals(Map.of("hfa.cashier", AvailabilityStatus.AVAILABLE, "hfa.sales", AvailabilityStatus.AVAILABLE),
                presenceSeenBy("hfa.sales"));
    }

    @Test
    void nothingIsPushedWhenNothingChanged() {
        startChat();
        bus.clear();
        online(tlvCashier);   // registers again, e.g. after changing the port
        assertTrue(bus.deliveries.isEmpty());
        assertEquals(AvailabilityStatus.IN_CHAT, chat.statusOf("tlv.cashier"), "registering again keeps the chat");
    }

    // ------------------------------------------------------------------ "X tried to reach you" and call back

    @Test
    void whoeverBecomesFreeIsToldAboutAnAttemptEvenIfTheRequesterHasLeft() {
        String id = startChat();                  // hfa.sales is busy
        online(tlvManager);
        ChatRequestResult attempt = chat.requestChat(tlvManager, "HFA");
        chat.onDisconnect(tlvManager);            // gave up and went home

        chat.leave(hfaSales, id, 0, null);        // hfa.sales is free again

        assertNull(offeredRequestId("hfa.sales"), "nobody to connect to right now");
        WaitingRequest missed = missedBy("hfa.sales").get(0);
        assertEquals(attempt.requestId(), missed.requestId());
        assertEquals("tlv.manager", missed.from());
        assertEquals("TLV", missed.fromBranch());
        assertEquals(AvailabilityStatus.OFFLINE, missed.requesterStatus());
    }

    @Test
    void callingBackSomeoneWhoIsAwayKeepsTheRequestAndAlertsWhenTheyReturn() {
        online(tlvCashier);
        String requestId = chat.requestChat(tlvCashier, "HFA").requestId();
        chat.onDisconnect(tlvCashier);
        online(hfaSales);

        DomainException e = assertThrows(DomainException.class, () -> chat.accept(hfaSales, requestId));
        assertEquals(ErrorCode.CONFLICT, e.code());
        assertTrue(e.getMessage().contains("tlv.cashier is offline"), e.getMessage());
        assertEquals(1, pending.store.size());

        online(tlvCashier);
        assertEquals(requestId, offeredRequestId("hfa.sales"));
        assertNotNull(chat.accept(hfaSales, requestId));
        assertTrue(pending.store.isEmpty());
    }

    @Test
    void anyWaitingAttemptCanBeCalledBackNotOnlyTheOneOnOffer() {
        online(tlvCashier);
        online(tlvManager);
        ChatRequestResult first = chat.requestChat(tlvCashier, "HFA");
        ChatRequestResult second = chat.requestChat(tlvManager, "HFA");
        online(hfaSales);
        assertEquals(first.requestId(), offeredRequestId("hfa.sales"));
        assertEquals(List.of(second.requestId()), missedBy("hfa.sales").stream().map(WaitingRequest::requestId).toList());

        ChatSession s = chat.accept(hfaSales, second.requestId());

        assertTrue(s.hasParticipant("tlv.manager"));
        assertEquals(List.of(first.requestId()), List.copyOf(pending.store.keySet()), "the first keeps waiting");
    }

    @Test
    void aRequestReservedForAColleagueOrAnotherBranchCannotBeTaken() {
        online(tlvCashier);
        String requestId = chat.requestChat(tlvCashier, "HFA").requestId();
        online(hfaSales);     // gets the offer
        online(hfaCashier);
        Employee jerusalem = employee("jlm.sales", "JLM", Role.SALESPERSON);
        online(jerusalem);

        assertEquals(ErrorCode.CONFLICT,
                assertThrows(DomainException.class, () -> chat.accept(hfaCashier, requestId)).code());
        assertEquals(ErrorCode.NOT_FOUND,
                assertThrows(DomainException.class, () -> chat.accept(jerusalem, requestId)).code());
    }

    @Test
    void nobodyIsAlertedTwiceAboutTheSameAttempt() {
        online(tlvManager);
        chat.requestChat(tlvManager, "HFA");
        chat.onDisconnect(tlvManager);
        online(hfaSales);
        assertEquals(1, missedBy("hfa.sales").size());

        online(tlvCashier);
        String id = chat.requestChat(tlvCashier, "HFA").sessionId();
        chat.leave(hfaSales, id, 0, null);   // becomes free a second time

        assertEquals(1, bus.toUser("hfa.sales").stream()
                .filter(e -> e.event() == EventType.CHAT_MISSED_REQUESTS).count());
        assertEquals(1, waitingSeenBy("hfa.sales").size(), "it is still in the list of waiting requests");
    }

    @Test
    void theBranchSeesItsWaitingRequestsAndWhoTheyAreReservedFor() {
        online(hfaSales);
        online(hfaCashier);
        assertTrue(waitingSeenBy("hfa.sales").isEmpty());
        online(tlvCashier);
        online(tlvManager);
        chat.requestChat(hfaSales, "TLV");
        chat.requestChat(hfaCashier, "TLV");   // both TLV employees are busy now
        Employee jerusalem = employee("jlm.sales", "JLM", Role.SALESPERSON);
        online(jerusalem);

        String requestId = chat.requestChat(jerusalem, "HFA").requestId();

        WaitingRequest w = waitingSeenBy("hfa.sales").get(0);
        assertEquals(requestId, w.requestId());
        assertNull(w.offeredTo());
        assertTrue(waitingSeenBy("tlv.cashier").isEmpty(), "other branches do not see it");

        chat.leave(hfaSales, chat.listActive().stream().filter(c -> c.participants().contains("hfa.sales"))
                .findFirst().orElseThrow().sessionId(), 0, null);
        assertEquals("hfa.sales", waitingSeenBy("hfa.cashier").get(0).offeredTo());
    }

    @Test
    void talkingToTheBranchAnswersTheEarlierAttempt() {
        online(tlvCashier);
        chat.requestChat(tlvCashier, "HFA");
        online(hfaSales);                              // offered, but calls TLV instead of pressing Call Back
        chat.requestChat(hfaSales, "TLV");

        assertTrue(pending.store.isEmpty(), "they are talking, so nobody needs to call back any more");
        assertTrue(waitingSeenBy("hfa.sales").isEmpty());
    }

    @Test
    void anOfferIsPassedToAFreeColleagueWhenItsHolderLeaves() {
        online(tlvCashier);
        String requestId = chat.requestChat(tlvCashier, "HFA").requestId();
        online(hfaSales);
        online(hfaCashier);
        assertNull(offeredRequestId("hfa.cashier"));

        chat.onDisconnect(hfaSales);

        assertEquals(requestId, offeredRequestId("hfa.cashier"));
    }

    @Test
    void chatNeedsAClientThatAcceptsDirectConnections() {
        online(hfaSales);
        DomainException e = assertThrows(DomainException.class, () -> chat.requestChat(tlvCashier, "HFA"));
        assertEquals(ErrorCode.CONFLICT, e.code());
    }

    // ------------------------------------------------------------------ helpers

    private void online(Employee e) {
        chat.goOnline(e, endpointOf(e));
    }

    private static PeerEndpoint endpointOf(Employee e) {
        return new PeerEndpoint("10.0.0." + e.getUsername().length(), 40_000 + e.getUsername().length());
    }

    private <T> T last(String username, EventType type, Class<T> payload) {
        return bus.toUser(username).stream().filter(e -> e.event() == type)
                .map(e -> payload.cast(e.payload())).reduce((a, b) -> b).orElseThrow();
    }

    private Map<String, AvailabilityStatus> presenceSeenBy(String username) {
        return last(username, EventType.CHAT_PRESENCE, ChatPresence.class).employees().stream()
                .collect(Collectors.toMap(EmployeePresence::username, EmployeePresence::status));
    }

    private List<WaitingRequest> waitingSeenBy(String username) {
        return last(username, EventType.CHAT_WAITING_LIST, ChatWaitingList.class).requests();
    }

    private List<WaitingRequest> missedBy(String username) {
        return last(username, EventType.CHAT_MISSED_REQUESTS, ChatWaitingList.class).requests();
    }
}
