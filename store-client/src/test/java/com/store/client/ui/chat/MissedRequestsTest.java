package com.store.client.ui.chat;

import com.store.client.dto.AvailabilityStatus;
import com.store.client.dto.Dtos.ChatPending;
import com.store.client.dto.Dtos.WaitingRequest;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** What the "X tried to reach you" alert shows, and when its Call Back button works. */
class MissedRequestsTest {

    private final MissedRequests alerts = new MissedRequests("hfa.sales");

    @Test
    void anAttemptReservedForTheUserCanBeCalledBackAtOnce() {
        alerts.offered(new ChatPending("REQ-1", "tlv.cashier", "TLV", 1_000L));

        WaitingRequest r = alerts.list().get(0);
        assertEquals("tlv.cashier tried to reach you", CallBackAlert.headline(r));
        assertTrue(alerts.canCallBack(r));
        assertTrue(alerts.isReservedForMe(r));
        assertEquals("Free now", alerts.state(r));
    }

    @Test
    void someoneWhoIsAwayCanBeCalledBackAsSoonAsTheyAreFree() {
        alerts.missed(List.of(request("REQ-1", AvailabilityStatus.OFFLINE, null)));
        assertFalse(alerts.canCallBack(alerts.list().get(0)));
        assertEquals("Offline", alerts.state(alerts.list().get(0)));

        alerts.refresh(List.of(request("REQ-1", AvailabilityStatus.IN_CHAT, null)));
        assertFalse(alerts.canCallBack(alerts.list().get(0)));
        assertEquals("In another chat", alerts.state(alerts.list().get(0)));

        alerts.refresh(List.of(request("REQ-1", AvailabilityStatus.AVAILABLE, null)));
        assertTrue(alerts.canCallBack(alerts.list().get(0)));
    }

    @Test
    void anAttemptOfferedToAColleagueIsTheirs() {
        alerts.missed(List.of(request("REQ-1", AvailabilityStatus.AVAILABLE, "hfa.cashier")));
        assertFalse(alerts.canCallBack(alerts.list().get(0)));
        assertEquals("Offered to hfa.cashier", alerts.state(alerts.list().get(0)));
    }

    @Test
    void answeredAttemptsDisappearAndNewOnesInTheListRaiseNoAlert() {
        alerts.offered(new ChatPending("REQ-1", "tlv.cashier", "TLV", 1_000L));
        alerts.refresh(List.of(request("REQ-2", AvailabilityStatus.AVAILABLE, null)));
        assertTrue(alerts.list().isEmpty());
    }

    @Test
    void notNowRemovesOnlyThatAlert() {
        alerts.missed(List.of(request("REQ-1", AvailabilityStatus.OFFLINE, null),
                request("REQ-2", AvailabilityStatus.OFFLINE, null)));
        alerts.dismiss("REQ-1");
        assertEquals(List.of("REQ-2"), alerts.list().stream().map(WaitingRequest::requestId).toList());
    }

    private static WaitingRequest request(String id, AvailabilityStatus requester, String offeredTo) {
        return new WaitingRequest(id, "tlv.manager", "TLV", 1_000L, requester, offeredTo);
    }
}
