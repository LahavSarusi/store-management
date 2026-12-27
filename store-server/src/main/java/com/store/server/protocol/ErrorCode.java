package com.store.server.protocol;

/** Machine-readable error codes returned in {@code error.code}. */
public enum ErrorCode {
    BAD_REQUEST,
    UNAUTHENTICATED,
    FORBIDDEN,
    ALREADY_LOGGED_IN,
    INVALID_CREDENTIALS,
    /** Too many failed logins; try again later. */
    TOO_MANY_ATTEMPTS,
    /** Only PASSWORD_CHANGE and LOGOUT are allowed until the password is changed. */
    PASSWORD_EXPIRED,
    NOT_FOUND,
    CONFLICT,
    OUT_OF_STOCK,
    POLICY_VIOLATION,
    SERVER_BUSY,
    INTERNAL
}
