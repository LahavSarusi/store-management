package com.store.server.service;

import com.store.server.dao.EmployeeDao;
import com.store.server.model.Employee;
import com.store.server.protocol.DomainException;
import com.store.server.protocol.ErrorCode;
import com.store.server.util.PasswordHasher;

import java.time.Clock;
import java.time.Duration;
import java.util.Locale;
import java.util.Optional;

/** Credential validation with a limit on failed attempts. Session bookkeeping (single login) lives in the net layer. */
public class AuthService {

    /** Verified against when the user doesn't exist, so response time doesn't reveal valid usernames. */
    private static final String DUMMY_HASH = PasswordHasher.hash("dummy-password");

    /** Guessing the password of one account. Unknown usernames are counted too, so a lock reveals nothing. */
    private static final int MAX_FAILURES_PER_USER = 5;
    /** Trying many usernames from one computer; higher, because colleagues may share an address. */
    private static final int MAX_FAILURES_PER_ADDRESS = 20;
    private static final Duration FAILURE_WINDOW = Duration.ofMinutes(15);
    private static final Duration LOCK_TIME = Duration.ofMinutes(5);

    private final EmployeeDao employeeDao;
    private final LoginThrottle perUser;
    private final LoginThrottle perAddress;

    public AuthService(EmployeeDao employeeDao) {
        this(employeeDao, Clock.systemUTC());
    }

    AuthService(EmployeeDao employeeDao, Clock clock) {
        this.employeeDao = employeeDao;
        this.perUser = new LoginThrottle(MAX_FAILURES_PER_USER, FAILURE_WINDOW, LOCK_TIME, clock);
        this.perAddress = new LoginThrottle(MAX_FAILURES_PER_ADDRESS, FAILURE_WINDOW, LOCK_TIME, clock);
    }

    /**
     * @param address the client's IP address
     * @throws DomainException INVALID_CREDENTIALS for an unknown user or wrong password (same message), or
     *                         TOO_MANY_ATTEMPTS while logins are locked - even with the right password
     */
    public Employee authenticate(String username, String password, String address) {
        if (username == null || password == null) {
            throw new DomainException(ErrorCode.INVALID_CREDENTIALS, "Wrong username or password");
        }
        String user = username.trim().toLowerCase(Locale.ROOT);
        // The address first: a locked-out computer must not be able to go on locking other people's accounts.
        refuseWhileLocked(perAddress.beginAttempt(address));
        Duration userLock = perUser.beginAttempt(user);
        if (!userLock.isZero()) {
            perAddress.undoAttempt(address);   // no password was checked, so this was not a guess
        }
        refuseWhileLocked(userLock);

        Optional<Employee> found = employeeDao.findByUsername(user);
        String hash = found.map(Employee::getPasswordHash).orElse(DUMMY_HASH);
        boolean ok = PasswordHasher.verify(password, hash);
        if (found.isEmpty() || !ok) {
            throw new DomainException(ErrorCode.INVALID_CREDENTIALS, "Wrong username or password");
        }
        perUser.reset(user);
        perAddress.undoAttempt(address);
        return found.get();
    }

    private static void refuseWhileLocked(Duration remaining) {
        if (!remaining.isZero()) {
            long minutes = Math.max(1, (remaining.toSeconds() + 59) / 60);
            throw new DomainException(ErrorCode.TOO_MANY_ATTEMPTS, "Too many failed login attempts. Try again in "
                    + minutes + (minutes == 1 ? " minute." : " minutes."));
        }
    }
}
