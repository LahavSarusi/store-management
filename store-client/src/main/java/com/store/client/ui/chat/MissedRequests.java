package com.store.client.ui.chat;

import com.store.client.dto.AvailabilityStatus;
import com.store.client.dto.Dtos.ChatPending;
import com.store.client.dto.Dtos.WaitingRequest;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The attempts to reach this branch that the user has been alerted about and has not dealt with yet.
 * Holds no UI code; {@link CallBackAlert} shows it. Call from the UI thread.
 */
final class MissedRequests {

    private final String self;
    private final Map<String, WaitingRequest> alerts = new LinkedHashMap<>();

    MissedRequests(String self) {
        this.self = self;
    }

    /** The server reserved this attempt for the user: the requester is free and can be called back now. */
    void offered(ChatPending p) {
        alerts.put(p.requestId(), new WaitingRequest(p.requestId(), p.from(), p.fromBranch(), p.requestedAt(),
                AvailabilityStatus.AVAILABLE, self));
    }

    /** Other attempts made while the user was busy or away. */
    void missed(List<WaitingRequest> requests) {
        requests.forEach(r -> alerts.put(r.requestId(), r));
    }

    /** Brings the alerts up to date with the branch's waiting list: who is free now, and what was answered already. */
    void refresh(List<WaitingRequest> waiting) {
        Map<String, WaitingRequest> current = waiting.stream()
                .collect(Collectors.toMap(WaitingRequest::requestId, Function.identity()));
        alerts.keySet().retainAll(current.keySet());
        alerts.replaceAll((id, old) -> current.get(id));
    }

    void dismiss(String requestId) {
        alerts.remove(requestId);
    }

    void clear() {
        alerts.clear();
    }

    List<WaitingRequest> list() {
        return List.copyOf(alerts.values());
    }

    boolean isReservedForMe(WaitingRequest r) {
        return self.equals(r.offeredTo());
    }

    boolean canCallBack(WaitingRequest r) {
        return r.requesterStatus() == AvailabilityStatus.AVAILABLE && (r.offeredTo() == null || isReservedForMe(r));
    }

    /** What the requester is doing now, in a few words. */
    String state(WaitingRequest r) {
        if (r.offeredTo() != null && !isReservedForMe(r)) {
            return "Offered to " + r.offeredTo();
        }
        return switch (r.requesterStatus()) {
            case AVAILABLE -> "Free now";
            case IN_CHAT -> "In another chat";
            case OFFLINE -> "Offline";
        };
    }
}
