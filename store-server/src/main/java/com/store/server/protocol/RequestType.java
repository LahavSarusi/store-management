package com.store.server.protocol;

/** Every route a client may call. The JSON field {@code "type"} holds one of these names. */
public enum RequestType {
    // Auth
    LOGIN, LOGOUT, PASSWORD_CHANGE,
    // Admin
    EMPLOYEE_CREATE, EMPLOYEE_UPDATE, EMPLOYEE_DELETE, EMPLOYEE_LIST,
    PASSWORD_POLICY_GET, PASSWORD_POLICY_SET,
    // Reference data
    BRANCH_LIST,
    // Customers (global)
    CUSTOMER_LIST, CUSTOMER_CREATE, CUSTOMER_UPDATE,
    // Inventory (branch scoped)
    INVENTORY_LIST, INVENTORY_RESTOCK,
    // Sales
    SALE_QUOTE, SALE_CREATE,
    // Reports
    REPORT_SALES, REPORT_EXPORT,
    // Chat set-up; the messages themselves go directly between the clients
    CHAT_ONLINE, CHAT_REQUEST, CHAT_ACCEPT, CHAT_DECLINE, CHAT_JOIN, CHAT_LEAVE, CHAT_LIST_ACTIVE,
    // Logs (admin)
    LOG_LIST, CHAT_TRANSCRIPT_LIST, CHAT_TRANSCRIPT_GET
}
