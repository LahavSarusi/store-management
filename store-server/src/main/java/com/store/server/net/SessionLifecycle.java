package com.store.server.net;

import com.store.server.model.Employee;

/** Hook the net layer calls when a session ends (presence for chat, audit log). */
@FunctionalInterface
public interface SessionLifecycle {

    /** Called on LOGOUT or when the connection drops. */
    void onLogout(Employee employee, String reason);
}
