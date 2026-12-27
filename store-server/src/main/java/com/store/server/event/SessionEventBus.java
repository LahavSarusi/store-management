package com.store.server.event;

import com.store.server.model.Employee;
import com.store.server.net.ClientConnection;
import com.store.server.net.SessionManager;
import com.store.server.protocol.ServerEvent;

import java.util.function.Predicate;

/**
 * {@link EventBus} that fans events out to the sessions registered in the {@link SessionManager}.
 * Branch-wide and network-wide data is not pushed to a user who may not request it right now.
 */
public class SessionEventBus implements EventBus {

    private final SessionManager sessions;
    private final Predicate<Employee> passwordExpired;

    public SessionEventBus(SessionManager sessions, Predicate<Employee> passwordExpired) {
        this.sessions = sessions;
        this.passwordExpired = passwordExpired;
    }

    @Override
    public void toUser(String username, ServerEvent event) {
        sessions.get(username).ifPresent(c -> c.send(event));
    }

    @Override
    public void toBranch(String branchId, ServerEvent event) {
        for (ClientConnection c : sessions.all()) {
            c.employee()
                    .filter(e -> branchId.equals(e.getBranchId()))
                    .filter(e -> !passwordExpired.test(e))
                    .ifPresent(e -> c.send(event));
        }
    }

    @Override
    public void toAll(ServerEvent event) {
        for (ClientConnection c : sessions.all()) {
            c.employee()
                    .filter(e -> !passwordExpired.test(e))
                    .ifPresent(e -> c.send(event));
        }
    }
}
