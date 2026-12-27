package com.store.server.chat;

import com.store.server.dao.PendingChatDao;
import com.store.server.event.EventBus;
import com.store.server.logging.ActionLogger;
import com.store.server.logging.ActionType;
import com.store.server.model.Employee;
import com.store.server.model.Permission;
import com.store.server.protocol.DomainException;
import com.store.server.protocol.ErrorCode;
import com.store.server.protocol.EventType;
import com.store.server.protocol.ServerEvent;
import com.store.server.protocol.dto.Dtos.ChatEnded;
import com.store.server.protocol.dto.Dtos.ChatParticipant;
import com.store.server.protocol.dto.Dtos.ChatPeer;
import com.store.server.protocol.dto.Dtos.ChatPending;
import com.store.server.protocol.dto.Dtos.ChatPresence;
import com.store.server.protocol.dto.Dtos.ChatStarted;
import com.store.server.protocol.dto.Dtos.ChatWaitingList;
import com.store.server.protocol.dto.Dtos.EmployeePresence;
import com.store.server.protocol.dto.Dtos.WaitingRequest;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;

/**
 * Queue and call reception for inter-branch chats. The server pairs employees, keeps the queue and knows who is
 * busy; the conversation itself runs directly between the clients and never passes through here.
 *
 * <p>Patterns:
 * <ul>
 *   <li><b>Observer</b> - every transition to {@link AvailabilityStatus#AVAILABLE} notifies the registered
 *       {@link AvailabilityListener}s; this manager is itself a listener and uses the callback to tell the employee
 *       who just became free about the attempts to reach them.</li>
 *   <li><b>Command</b> - a {@link ChatRequest} captures "connect X with someone in branch B"; it is queued
 *       (and persisted) when nobody is free and executed later when a target employee calls back.</li>
 *   <li><b>Mediator</b> - {@link ChatSession} introduces the participants to each other: the server hands each one
 *       the address and the pair's secret, so clients need no knowledge of one another beforehand.</li>
 *   <li><b>State</b> - {@link AvailabilityStatus} per online employee.</li>
 * </ul>
 *
 * <p>Flow: CHAT_REQUEST -> free employee in target branch? start session : enqueue (FIFO per branch) + persist.
 * When an employee of that branch becomes free, the oldest request that can be served is reserved for them
 * (CHAT_PENDING_REQUEST) and they are told about the other attempts (CHAT_MISSED_REQUESTS). CHAT_ACCEPT is the
 * call-back: it starts the session. A shift manager can CHAT_JOIN any active session.
 *
 * <p>Thread-safety: all state is guarded by {@code this}. Operations are short and outbound sends only append
 * to a buffered socket writer, which is acceptable at store-network scale.
 */
public final class ChatQueueManager implements AvailabilityListener {

    /** Employees ready to chat, by username; sorted so that lists sent to clients are stable. */
    private final Map<String, Employee> online = new TreeMap<>();
    private final Map<String, PeerEndpoint> endpoints = new HashMap<>();
    private final Map<String, AvailabilityStatus> status = new HashMap<>();
    /** Waiting requests per target branch, oldest first. */
    private final Map<String, Deque<ChatRequest>> queueByBranch = new HashMap<>();
    /** Requests that were offered to an employee and await CHAT_ACCEPT: requestId -> request. */
    private final Map<String, ChatRequest> offered = new HashMap<>();
    /** requestId -> username the request was offered to. */
    private final Map<String, String> offeredTo = new HashMap<>();
    /** requestId -> employees already alerted about it, so nobody is alerted twice about the same attempt. */
    private final Map<String, Set<String>> alerted = new HashMap<>();
    private final Map<String, ChatSession> sessions = new HashMap<>();
    /** The last lists each user was sent, to push only real changes. */
    private final Map<String, ChatPresence> sentPresence = new HashMap<>();
    private final Map<String, ChatWaitingList> sentWaiting = new HashMap<>();
    private final List<AvailabilityListener> listeners = new CopyOnWriteArrayList<>();

    private final EventBus bus;
    private final PendingChatDao pendingDao;
    private final ActionLogger logger;

    public ChatQueueManager(EventBus bus, PendingChatDao pendingDao, ActionLogger logger) {
        this.bus = bus;
        this.pendingDao = pendingDao;
        this.logger = logger;
        listeners.add(this);
        // Requests saved before a restart are still waiting.
        pendingDao.loadAll().forEach(r -> queueFor(r.targetBranchId()).addLast(r));
    }

    /** Registers an extra observer of availability changes (e.g. for metrics or a dashboard). */
    public void addAvailabilityListener(AvailabilityListener listener) {
        listeners.add(listener);
    }

    // ------------------------------------------------------------------ reception

    /** Connects the requester with a free employee of {@code targetBranchId}, or queues the request. */
    public synchronized ChatRequestResult requestChat(Employee requester, String targetBranchId) {
        String user = requester.getUsername();
        if (targetBranchId == null || targetBranchId.equals(requester.getBranchId())) {
            throw new DomainException(ErrorCode.BAD_REQUEST, "Chat must be with another branch");
        }
        requireFree(requester);

        Optional<Employee> target = findAvailable(targetBranchId);
        if (target.isPresent()) {
            ChatSession s = startSession(requester, target.get());
            publish();
            return ChatRequestResult.connected(s.id());
        }

        // Already waiting, and currently offered to an employee of that branch - don't queue twice.
        for (ChatRequest r : offered.values()) {
            if (r.requesterUsername().equals(user) && r.targetBranchId().equals(targetBranchId)) {
                return ChatRequestResult.queued(r.id(), 1);
            }
        }
        Deque<ChatRequest> queue = queueFor(targetBranchId);
        int position = 1;
        for (ChatRequest r : queue) {
            if (r.requesterUsername().equals(user)) {
                return ChatRequestResult.queued(r.id(), position);   // already waiting - don't queue twice
            }
            position++;
        }
        ChatRequest request = ChatRequest.create(requester, targetBranchId);
        queue.addLast(request);
        pendingDao.save(request);
        logger.log(ActionType.CHAT_QUEUED, user, "request=" + request.id() + " targetBranch=" + targetBranchId);
        publish();
        return ChatRequestResult.queued(request.id(), queue.size());
    }

    /**
     * Calls back the author of a waiting request: one that was offered to {@code acceptor}, or any other request
     * waiting in their branch that no colleague is being offered. When the requester cannot talk right now the
     * request stays saved, and is offered again once they are free.
     */
    public synchronized ChatSession accept(Employee acceptor, String requestId) {
        requireFree(acceptor);
        String holder = offeredTo.get(requestId);
        boolean mine = acceptor.getUsername().equals(holder);
        ChatRequest request = mine ? offered.get(requestId) : queueFor(acceptor.getBranchId()).stream()
                .filter(r -> r.id().equals(requestId)).findFirst().orElse(null);
        if (request == null) {
            boolean colleagueHasIt = holder != null
                    && acceptor.getBranchId().equals(offered.get(requestId).targetBranchId());
            throw colleagueHasIt
                    ? new DomainException(ErrorCode.CONFLICT, "This request is being offered to " + holder)
                    : new DomainException(ErrorCode.NOT_FOUND, "Chat request is no longer pending");
        }

        String requesterName = request.requesterUsername();
        AvailabilityStatus requesterStatus = statusOf(requesterName);
        if (requesterStatus != AvailabilityStatus.AVAILABLE) {
            if (mine) {
                withdrawOffer(requestId);
                queueFor(request.targetBranchId()).addFirst(request);
                offerNext(acceptor);   // meanwhile the acceptor can take the next request that can be served
                publish();
            }
            throw new DomainException(ErrorCode.CONFLICT, requesterName
                    + (requesterStatus == AvailabilityStatus.IN_CHAT ? " is in another chat" : " is offline")
                    + " right now. The request is kept, and your branch is alerted when they are free.");
        }
        remove(request);
        ChatSession s = startSession(online.get(requesterName), acceptor);
        publish();
        return s;
    }

    /** Declines an offered request; it goes back to the front of the queue and is offered to a colleague. */
    public synchronized void decline(Employee e, String requestId) {
        ChatRequest request = offered.get(requestId);
        if (request == null || !e.getUsername().equals(offeredTo.get(requestId))) {
            throw new DomainException(ErrorCode.NOT_FOUND, "Chat request is no longer pending");
        }
        withdrawOffer(requestId);
        queueFor(request.targetBranchId()).addFirst(request);
        offerToBranch(request.targetBranchId(), e.getUsername());
        publish();
    }

    /** A shift manager joins an existing chat as a third participant and connects to everyone in it. */
    public synchronized void join(Employee manager, String sessionId) {
        String user = manager.getUsername();
        if (!manager.getRole().has(Permission.SUPERVISE_CHAT)) {
            throw new DomainException(ErrorCode.FORBIDDEN, "Only shift managers can join a chat");
        }
        ChatSession s = requireSession(sessionId);
        if (s.hasParticipant(user)) {
            throw new DomainException(ErrorCode.CONFLICT, "Already in this chat");
        }
        requireFree(manager);
        List<String> existing = s.participants();
        s.addParticipant(user);
        setStatus(user, AvailabilityStatus.IN_CHAT);
        releaseOffersTo(user);
        logger.log(ActionType.CHAT_JOINED, user, "session=" + sessionId);

        for (String other : existing) {
            send(other, EventType.CHAT_PARTICIPANT_JOINED, new ChatParticipant(sessionId, user, s.participants(),
                    List.of(peer(s, other, user, false))));
        }
        send(user, EventType.CHAT_PARTICIPANT_JOINED, new ChatParticipant(sessionId, user, s.participants(),
                existing.stream().map(other -> peer(s, user, other, true)).toList()));
        publish();
    }

    /**
     * Leaves a chat; the chat ends when fewer than two participants remain.
     * @param messageCount how many messages the leaver saw
     * @param transcript   the leaver's copy of the conversation when they chose to save it, otherwise null
     */
    public synchronized void leave(Employee e, String sessionId, int messageCount, List<ChatMessage> transcript) {
        ChatSession s = requireSession(sessionId);
        String user = e.getUsername();
        if (!s.hasParticipant(user)) {
            throw new DomainException(ErrorCode.FORBIDDEN, "You are not in this chat");
        }
        s.report(user, messageCount, transcript);
        removeFromSession(s, user, true);
        setStatus(user, AvailabilityStatus.AVAILABLE);   // may trigger a pending-request offer
        publish();
    }

    public synchronized List<ChatSummary> listActive() {
        List<ChatSummary> result = new ArrayList<>();
        for (ChatSession s : sessions.values()) {
            result.add(new ChatSummary(s.id(), s.participants(), s.startedAt()));
        }
        result.sort(Comparator.comparingLong(ChatSummary::startedAt));
        return result;
    }

    // ------------------------------------------------------------------ presence

    /**
     * The employee's client is ready to take direct chat connections at {@code endpoint}: from now on they count
     * as free, are offered waiting requests and see who else is free or busy.
     */
    public synchronized void goOnline(Employee e, PeerEndpoint endpoint) {
        if (!e.getRole().has(Permission.CHAT)) {
            return;   // e.g. admins do not take chats
        }
        String user = e.getUsername();
        endpoints.put(user, endpoint);
        if (online.put(user, e) == null) {
            setStatus(user, AvailabilityStatus.AVAILABLE);
        }
        publish();
    }

    /** Called on logout or dropped connection. Pending requests made by this user stay queued. */
    public synchronized void onDisconnect(Employee e) {
        String user = e.getUsername();
        if (online.remove(user) == null) {
            return;
        }
        endpoints.remove(user);
        sentPresence.remove(user);
        sentWaiting.remove(user);
        status.put(user, AvailabilityStatus.OFFLINE);
        for (ChatSession s : List.copyOf(sessions.values())) {
            if (s.hasParticipant(user)) {
                removeFromSession(s, user, false);
            }
        }
        releaseOffersTo(user);
        publish();
    }

    public synchronized AvailabilityStatus statusOf(String username) {
        return status.getOrDefault(username, AvailabilityStatus.OFFLINE);
    }

    // ------------------------------------------------------------------ Observer callback

    /**
     * Called whenever {@code username} becomes free. Two things can now move forward:
     * they are told who tried to reach their branch (the oldest servable request is reserved for them), and
     * requests this user made earlier (skipped while they were offline or busy) are offered to free employees
     * of the target branch.
     */
    @Override
    public synchronized void onAvailable(String username) {
        Employee e = online.get(username);
        if (e == null) {
            return;
        }
        offerNext(e);
        alertAboutMissedRequests(e);
        List<String> targets = new ArrayList<>();
        queueByBranch.forEach((branchId, queue) -> {
            if (queue.stream().anyMatch(r -> r.requesterUsername().equals(username))) {
                targets.add(branchId);
            }
        });
        targets.forEach(branchId -> offerToBranch(branchId, null));
    }

    /**
     * Offers {@code e} the oldest request of their branch that can be served right now, one offer at a time.
     * Requests whose requester is offline or in a chat keep their place and are skipped, so they never block
     * the requests behind them.
     */
    private void offerNext(Employee e) {
        String username = e.getUsername();
        if (status.get(username) != AvailabilityStatus.AVAILABLE || offeredTo.containsValue(username)) {
            return;
        }
        Iterator<ChatRequest> it = queueFor(e.getBranchId()).iterator();
        while (it.hasNext()) {
            ChatRequest next = it.next();
            if (statusOf(next.requesterUsername()) != AvailabilityStatus.AVAILABLE) {
                continue;
            }
            it.remove();
            offered.put(next.id(), next);
            offeredTo.put(next.id(), username);
            markAlerted(next, username);
            send(username, EventType.CHAT_PENDING_REQUEST, new ChatPending(
                    next.id(), next.requesterUsername(), next.requesterBranchId(), next.createdAt()));
            return;
        }
    }

    /** Offers waiting requests to every free employee of a branch, except {@code excluded} (may be null). */
    private void offerToBranch(String branchId, String excluded) {
        List.copyOf(online.values()).stream()
                .filter(x -> branchId.equals(x.getBranchId()) && !x.getUsername().equals(excluded))
                .forEach(this::offerNext);
    }

    /**
     * Tells an employee who just became free about every attempt that is not reserved for them: the requester has
     * left or is busy by now, or others are first in line. Each attempt is announced to an employee only once.
     */
    private void alertAboutMissedRequests(Employee e) {
        List<WaitingRequest> missed = queueFor(e.getBranchId()).stream()
                .filter(r -> markAlerted(r, e.getUsername()))
                .map(this::describe)
                .toList();
        if (!missed.isEmpty()) {
            send(e.getUsername(), EventType.CHAT_MISSED_REQUESTS, new ChatWaitingList(missed));
        }
    }

    // ------------------------------------------------------------------ internals

    private void setStatus(String username, AvailabilityStatus newStatus) {
        status.put(username, newStatus);
        if (newStatus == AvailabilityStatus.AVAILABLE) {
            listeners.forEach(l -> l.onAvailable(username));   // re-entrant monitor, safe for this
        }
    }

    private Optional<Employee> findAvailable(String branchId) {
        return online.values().stream()
                .filter(x -> branchId.equals(x.getBranchId()))
                .filter(x -> status.get(x.getUsername()) == AvailabilityStatus.AVAILABLE)
                .filter(x -> !offeredTo.containsValue(x.getUsername()))   // don't skip the queue
                .findFirst();
    }

    /** The requester opens the direct connection; the target waits for it. */
    private ChatSession startSession(Employee requester, Employee target) {
        String from = requester.getUsername();
        String to = target.getUsername();
        ChatSession s = ChatSession.create(from, to);
        sessions.put(s.id(), s);
        setStatus(from, AvailabilityStatus.IN_CHAT);
        setStatus(to, AvailabilityStatus.IN_CHAT);
        // They are talking now, so an earlier attempt between the two sides has been answered.
        dropAnsweredRequests(requester, target);
        dropAnsweredRequests(target, requester);
        releaseOffersTo(from);
        releaseOffersTo(to);
        logger.log(ActionType.CHAT_STARTED, from, "session=" + s.id() + " with=" + to
                + " branches=" + requester.getBranchId() + "->" + target.getBranchId());
        send(from, EventType.CHAT_STARTED, new ChatStarted(s.id(), s.participants(), List.of(peer(s, from, to, true))));
        send(to, EventType.CHAT_STARTED, new ChatStarted(s.id(), s.participants(), List.of(peer(s, to, from, false))));
        return s;
    }

    /** What {@code viewer} needs to reach {@code other}; {@code connect} says which side opens the connection. */
    private ChatPeer peer(ChatSession s, String viewer, String other, boolean connect) {
        PeerEndpoint at = endpoints.get(other);
        return new ChatPeer(other, at.host(), at.port(), s.linkKey(viewer, other), connect);
    }

    /** @param reported false when the user's connection dropped, so nobody reported how many messages there were */
    private void removeFromSession(ChatSession s, String user, boolean reported) {
        s.removeParticipant(user);
        if (s.participantCount() >= 2) {
            ChatParticipant left = new ChatParticipant(s.id(), user, s.participants(), List.of());
            s.participants().forEach(u -> send(u, EventType.CHAT_PARTICIPANT_LEFT, left));
            return;
        }
        sessions.remove(s.id());
        logger.logChat(s.metadata(reported), s.savedTranscript());
        for (String last : s.participants()) {
            send(last, EventType.CHAT_ENDED, new ChatEnded(s.id()));
            s.removeParticipant(last);
            setStatus(last, AvailabilityStatus.AVAILABLE);
        }
    }

    private void dropAnsweredRequests(Employee requester, Employee answeredBy) {
        Stream.concat(offered.values().stream(), queueFor(answeredBy.getBranchId()).stream())
                .filter(r -> r.requesterUsername().equals(requester.getUsername()))
                .filter(r -> r.targetBranchId().equals(answeredBy.getBranchId()))
                .toList()
                .forEach(r -> {
                    String holder = offeredTo.get(r.id());
                    remove(r);
                    if (holder != null && online.containsKey(holder)) {
                        offerNext(online.get(holder));   // free to be offered the next one
                    }
                });
    }

    /** Puts any request offered to {@code username} back at the front of its queue, for a free colleague. */
    private void releaseOffersTo(String username) {
        List<ChatRequest> released = offered.values().stream()
                .filter(r -> username.equals(offeredTo.get(r.id())))
                .toList();
        for (ChatRequest r : released) {
            withdrawOffer(r.id());
            queueFor(r.targetBranchId()).addFirst(r);
            offerToBranch(r.targetBranchId(), username);
        }
    }

    private void withdrawOffer(String requestId) {
        offered.remove(requestId);
        offeredTo.remove(requestId);
    }

    /** Forgets a request that has been answered. */
    private void remove(ChatRequest r) {
        withdrawOffer(r.id());
        queueFor(r.targetBranchId()).remove(r);
        alerted.remove(r.id());
        pendingDao.delete(r.id());
    }

    /** @return false when this employee was already told about the request */
    private boolean markAlerted(ChatRequest r, String username) {
        return alerted.computeIfAbsent(r.id(), k -> new HashSet<>()).add(username);
    }

    /** Pushes who is free or busy to everyone in the chat system, and each branch its waiting requests. */
    private void publish() {
        ChatPresence presence = new ChatPresence(online.values().stream()
                .map(e -> new EmployeePresence(e.getUsername(), e.getFullName(), e.getBranchId(),
                        statusOf(e.getUsername())))
                .toList());
        for (Employee e : online.values()) {
            String user = e.getUsername();
            if (!presence.equals(sentPresence.put(user, presence))) {
                send(user, EventType.CHAT_PRESENCE, presence);
            }
            ChatWaitingList waiting = waitingFor(e.getBranchId());
            if (!waiting.equals(sentWaiting.put(user, waiting))) {
                send(user, EventType.CHAT_WAITING_LIST, waiting);
            }
        }
    }

    private ChatWaitingList waitingFor(String branchId) {
        return new ChatWaitingList(Stream.concat(
                        offered.values().stream().filter(r -> r.targetBranchId().equals(branchId)),
                        queueFor(branchId).stream())
                .sorted(Comparator.comparingLong(ChatRequest::createdAt).thenComparing(ChatRequest::id))
                .map(this::describe)
                .toList());
    }

    private WaitingRequest describe(ChatRequest r) {
        return new WaitingRequest(r.id(), r.requesterUsername(), r.requesterBranchId(), r.createdAt(),
                statusOf(r.requesterUsername()), offeredTo.get(r.id()));
    }

    private void send(String username, EventType type, Object payload) {
        bus.toUser(username, ServerEvent.of(type, payload));
    }

    private Deque<ChatRequest> queueFor(String branchId) {
        return queueByBranch.computeIfAbsent(branchId, k -> new ArrayDeque<>());
    }

    private void requireFree(Employee e) {
        AvailabilityStatus now = statusOf(e.getUsername());
        if (now == AvailabilityStatus.IN_CHAT) {
            throw new DomainException(ErrorCode.CONFLICT, "You are already in a chat. Leave it first.");
        }
        if (now == AvailabilityStatus.OFFLINE) {
            throw new DomainException(ErrorCode.CONFLICT, "Your chat is not connected yet");
        }
    }

    private ChatSession requireSession(String sessionId) {
        ChatSession s = sessions.get(sessionId);
        if (s == null) {
            throw new DomainException(ErrorCode.NOT_FOUND, "Chat not found");
        }
        return s;
    }
}
