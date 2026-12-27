package com.store.server.service;

import com.store.server.dao.json.JsonEmployeeDao;
import com.store.server.model.Employee;
import com.store.server.model.Role;
import com.store.server.protocol.DomainException;
import com.store.server.protocol.ErrorCode;
import com.store.server.service.LoginThrottleTest.ManualClock;
import com.store.server.util.PasswordHasher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

class AuthServiceTest {

    private static final String HERE = "10.0.0.1";
    private static final String ELSEWHERE = "10.0.0.2";

    @TempDir
    Path dir;

    private final ManualClock clock = new ManualClock();
    private AuthService auth;

    @BeforeEach
    void setUp() {
        JsonEmployeeDao employees = new JsonEmployeeDao(dir.resolve("employees.json"));
        employees.save(new Employee("dana", PasswordHasher.hash("Right1234"), 1001, "314159260", "Dana Levi",
                null, "12-345", "TLV", Role.CASHIER, 0));
        employees.save(new Employee("noa", PasswordHasher.hash("Right1234"), 1002, "271828188", "Noa Cohen",
                null, "12-346", "TLV", Role.CASHIER, 0));
        auth = new AuthService(employees, clock);
    }

    @Test
    void theRightPasswordIsRefusedWhileLockedAndWorksAfterwards() {
        failTimes(5, "dana", HERE);
        DomainException e = assertThrows(DomainException.class, () -> auth.authenticate("Dana ", "Right1234", ELSEWHERE));
        assertEquals(ErrorCode.TOO_MANY_ATTEMPTS, e.code());
        assertTrue(e.getMessage().contains("5 minutes"), e.getMessage());

        clock.advance(Duration.ofMinutes(5));
        assertEquals("dana", auth.authenticate("dana", "Right1234", HERE).getUsername());
    }

    @Test
    void aSuccessfulLoginForgetsEarlierMistakes() {
        for (int round = 0; round < 3; round++) {
            failTimes(4, "dana", HERE);
            assertNotNull(auth.authenticate("dana", "Right1234", HERE));
        }
    }

    @Test
    void unknownUsersAreLockedTheSameWaySoALockRevealsNothing() {
        failTimes(5, "nobody", HERE);
        assertEquals(ErrorCode.TOO_MANY_ATTEMPTS, codeOf("nobody", "x", HERE));
    }

    @Test
    void tryingManyUsernamesLocksTheComputerButNotOthers() {
        for (int i = 0; i < 20; i++) {
            assertEquals(ErrorCode.INVALID_CREDENTIALS, codeOf("user" + i, "x", HERE));
        }
        assertEquals(ErrorCode.TOO_MANY_ATTEMPTS, codeOf("dana", "Right1234", HERE));
        assertNotNull(auth.authenticate("dana", "Right1234", ELSEWHERE));
    }

    @Test
    void insistingOnALockedUserDoesNotLockColleaguesAtTheSameComputer() {
        failTimes(5, "dana", HERE);
        for (int i = 0; i < 30; i++) {
            assertEquals(ErrorCode.TOO_MANY_ATTEMPTS, codeOf("dana", "Right1234", HERE));
        }
        assertNotNull(auth.authenticate("noa", "Right1234", HERE));
    }

    private void failTimes(int times, String username, String address) {
        for (int i = 0; i < times; i++) {
            assertEquals(ErrorCode.INVALID_CREDENTIALS, codeOf(username, "wrong", address));
        }
    }

    private ErrorCode codeOf(String username, String password, String address) {
        return assertThrows(DomainException.class, () -> auth.authenticate(username, password, address)).code();
    }
}
