package com.mfstechnologies.mymobi.service;

import com.mfstechnologies.mymobi.model.UserSession;
import com.mfstechnologies.mymobi.screen.ScreenMessageService;
import com.mfstechnologies.mymobi.session.RegisteredUserRepository;
import com.mfstechnologies.mymobi.session.RegisteredUserStore;
import com.mfstechnologies.mymobi.testsupport.FakeRepositories;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * WORKSTREAM B (reactive -> synchronous): rewritten for the now-void
 * AuthenticationFlowService methods. No more .block() calls, and no
 * more when(...).thenReturn(Mono.empty()) stubs - since every mocked
 * dependency here (ScreenMessageService, WhatsAppMessageService) is
 * itself already void, Mockito's default no-op behavior for void
 * methods means no stubbing is needed at all; verify(...) still checks
 * the calls happened exactly as before.
 *
 * WORKSTREAM C (persistence): RegisteredUserStore is now Postgres-backed
 * - freshUserStore() below creates a fresh mock repository per call,
 * wired to a fake, in-memory-backed implementation (see
 * FakeRepositories), so every place that used to construct a plain
 * `new RegisteredUserStore()` still gets its own working, independent
 * collaborator.
 *
 * WORKSTREAM D (login/registration simplification): the Verification
 * Code step is gone from login - correctPinAdvancesToVerificationCodeStep
 * is replaced with correctPinAuthenticatesImmediately below, and both
 * verification-code-specific tests are removed entirely, since there's
 * no longer any such step to test.
 */
@ExtendWith(MockitoExtension.class)
class AuthenticationFlowServiceTest {

    private static final String FROM = "254700000001";

    @Mock
    private ScreenMessageService screenService;
    @Mock
    private WhatsAppMessageService messageService;
    @Mock
    private InactivityTimeoutService inactivityTimeoutService;

    private LoginLockoutService lockoutService;
    private LoginVerificationService loginVerificationService;
    private AuthenticationFlowService authFlowService;
    
    private RegisteredUserStore freshUserStore() {
        RegisteredUserRepository repository = mock(RegisteredUserRepository.class);
        FakeRepositories.wireAsInMemoryStore(repository, com.mfstechnologies.mymobi.model.RegisteredUser::getPhoneNumber);
        return new RegisteredUserStore(repository);
    }

    @BeforeEach
    void setUp() {
        lockoutService = new LoginLockoutService(600);
        PasswordEncoder passwordEncoder = new BCryptPasswordEncoder();
        loginVerificationService = new LoginVerificationService(
                            freshUserStore(),
                passwordEncoder,
                true
        );
        authFlowService = new AuthenticationFlowService(screenService, messageService, lockoutService, loginVerificationService, inactivityTimeoutService);
    }

    @Test
    void authenticatedSessionGoesStraightToMainMenu() {
        UserSession session = new UserSession();
        session.setAuthenticated(true);

        authFlowService.handleCivilServants(FROM, session);

        verify(screenService).sendMainMenu(FROM);
        verify(screenService, never()).sendCivilServantsMenu(anyString());
    }

    @Test
    void unauthenticatedSessionSeesTheCivilServantsMenu() {
        UserSession session = new UserSession();

        authFlowService.handleCivilServants(FROM, session);

        verify(screenService).sendCivilServantsMenu(FROM);
        verify(screenService, never()).sendMainMenu(anyString());
    }

    @Test
    void loginMenuPromptsForUpnWhenNotLockedOut() {
        UserSession session = new UserSession();

        authFlowService.handleLoginMenu(FROM, session);

        assertThat(session.getStep()).isEqualTo("login_enter_upn");
        verify(messageService).sendTextMessage(FROM, "Enter UPN:");
    }

    @Test
    void loginMenuRefusesToProceedWhileLockedOut() {
        lockoutService.applyLockout(FROM);
        UserSession session = new UserSession();

        authFlowService.handleLoginMenu(FROM, session);

        assertThat(session.getStep()).isNotEqualTo("login_enter_upn");
        verify(messageService).sendTextMessage(eq(FROM), contains("temporarily locked"));
    }

    @Test
    void invalidUpnFormatIsRejectedWithoutAdvancingTheStep() {
        UserSession session = new UserSession();
        session.setStep("login_enter_upn");

        authFlowService.handleLoginEnterUpn(FROM, "notanumber", session);

        assertThat(session.getStep()).isEqualTo("login_enter_upn");
        verify(messageService).sendTextMessage(eq(FROM), contains("UPN"));
    }

    @Test
        void validUpnAdvancesToPinStep() {
        UserSession session = new UserSession();
        session.setStep("login_enter_upn");

        authFlowService.handleLoginEnterUpn(FROM, "12345", session);

        assertThat(session.getStep()).isEqualTo("login_enter_pin");
        assertThat(session.getLoginUpn()).isEqualTo("12345");
        // WORKSTREAM E: PIN entry now goes through the WhatsApp Flow
        // webview, not a plain text prompt.
        verify(screenService).sendCodeEntryFlow(FROM, "Enter PIN:", "Enter PIN");
    }

    @Test
    void correctPinAuthenticatesImmediately() {
        UserSession session = new UserSession();
        session.setStep("login_enter_pin");
        session.setLoginUpn("12345");

        authFlowService.handleLoginEnterPin(FROM, "54321", session);

        assertThat(session.isAuthenticated()).isTrue();
        assertThat(session.getLoginUpn()).isNull(); // cleared after use
        verify(screenService).sendWelcome(FROM);
    }

    @Test
    void wrongPinAgainstARealRecordIncrementsAttemptsWithoutLockingOutImmediately() {
        var realUser = new com.mfstechnologies.mymobi.model.RegisteredUser();
        realUser.setUpn("19999999");
        realUser.setHashedPin(new BCryptPasswordEncoder().encode("11111"));
        var userStore = freshUserStore();
        userStore.save(FROM, realUser);
        var realLoginService = new LoginVerificationService(userStore, new BCryptPasswordEncoder(), true);
        var flowWithRealUser = new AuthenticationFlowService(screenService, messageService, lockoutService, realLoginService, inactivityTimeoutService);

        UserSession session = new UserSession();
        session.setStep("login_enter_pin");
        session.setLoginUpn("19999999");

        flowWithRealUser.handleLoginEnterPin(FROM, "00000", session);
                assertThat(session.getLoginAttempts()).isEqualTo(1);
        assertThat(session.getStep()).isEqualTo("login_enter_pin");
        verify(messageService).sendTextMessage(eq(FROM), contains("2 attempt(s) remaining"));
        // WORKSTREAM E: the Flow must be re-sent so the retry also
        // happens securely, not by falling back to typing in chat.
        verify(screenService).sendCodeEntryFlow(FROM, "Enter PIN:", "Enter PIN");
    }

    @Test
    void thirdConsecutiveWrongAttemptTriggersLockoutAndShowsAWayForwardAgain() {
        var realUser = new com.mfstechnologies.mymobi.model.RegisteredUser();
        realUser.setUpn("19999999");
        realUser.setHashedPin(new BCryptPasswordEncoder().encode("11111"));
        var userStore = freshUserStore();
        userStore.save(FROM, realUser);
        var realLoginService = new LoginVerificationService(userStore, new BCryptPasswordEncoder(), true);
        var flowWithRealUser = new AuthenticationFlowService(screenService, messageService, lockoutService, realLoginService, inactivityTimeoutService);

        UserSession session = new UserSession();
        session.setStep("login_enter_pin");
        session.setLoginUpn("19999999");
        session.setLoginAttempts(2);

        flowWithRealUser.handleLoginEnterPin(FROM, "00000", session);

        assertThat(lockoutService.getLockoutMinutesRemaining(FROM)).isGreaterThan(0);
        verify(messageService).sendTextMessage(eq(FROM), contains("locked for 10 minutes"));
        verify(screenService).sendHomeScreen(FROM, session);
    }

    @Test
    void logoutCancelsThePendingInactivityTimeoutImmediately() {
        UserSession session = new UserSession();

        authFlowService.handleLogout(FROM, session);

        verify(inactivityTimeoutService).cancelTimeout(FROM);
    }

    @Test
    void logoutResetsTheSessionImmediately() {
        UserSession session = new UserSession();
        session.setAuthenticated(true);
        session.setStep("main_menu");
        session.setNewSession(false);

        authFlowService.handleLogout(FROM, session);

        assertThat(session.isAuthenticated()).isFalse();
        assertThat(session.getStep()).isEqualTo("welcome");
        assertThat(session.isNewSession()).isTrue();
    }
}
