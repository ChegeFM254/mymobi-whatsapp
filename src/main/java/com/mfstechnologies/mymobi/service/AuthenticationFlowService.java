package com.mfstechnologies.mymobi.service;

import com.mfstechnologies.mymobi.model.UserSession;
import com.mfstechnologies.mymobi.screen.ScreenMessageService;
import com.mfstechnologies.mymobi.validation.FieldValidators;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * WORKSTREAM D (login/registration simplification): the Verification
 * Code step has been removed from login entirely - login is now just
 * UPN -> PIN -> authenticated, matching the product decision to drop
 * the extra step. handleLoginEnterVerificationCode, the code-generation/
 * delivery logic (CodeGenerator, deliverCodeAfterDelay), and the
  * "login_enter_verification_code" step are all gone rather than kept
 * dormant, since nothing references them anymore.
 *
 * WORKSTREAM F (mock service abstraction layer): now depends on
 * CustomerVerificationService (an interface) rather than
 * LoginVerificationService's concrete type directly - Spring still
 * injects the same LoginVerificationService bean underneath, since it's
 * currently the only implementation.
 */
@Service
public class AuthenticationFlowService {

    private static final Logger log = LoggerFactory.getLogger(AuthenticationFlowService.class);
    private static final long LOGOUT_DELAY_SECONDS = 3;

    private final ScreenMessageService screenService;
    private final WhatsAppMessageService messageService;
    private final LoginLockoutService lockoutService;
    private final CustomerVerificationService loginVerificationService;
    private final InactivityTimeoutService inactivityTimeoutService;

    public AuthenticationFlowService(
            ScreenMessageService screenService,
            WhatsAppMessageService messageService,
            LoginLockoutService lockoutService,
            CustomerVerificationService loginVerificationService,
            InactivityTimeoutService inactivityTimeoutService
    ) {
        this.screenService = screenService;
        this.messageService = messageService;
        this.lockoutService = lockoutService;
        this.loginVerificationService = loginVerificationService;
        this.inactivityTimeoutService = inactivityTimeoutService;
    }

    public void handleCivilServants(String to, UserSession session) {
        if (session.isAuthenticated()) {
            screenService.sendMainMenu(to);
            return;
        }
        screenService.sendCivilServantsMenu(to);
    }

    public void handleLoginMenu(String to, UserSession session) {
        long lockoutMinutes = lockoutService.getLockoutMinutesRemaining(to);
        if (lockoutMinutes > 0) {
            messageService.sendTextMessage(to,
                    "Too many incorrect attempts. Your account is temporarily locked. Please try again in " + lockoutMinutes + " minute(s).");
            return;
        }

        session.setStep("login_enter_upn");
        session.setLoginAttempts(0);
        messageService.sendTextMessage(to, "Enter UPN:");
    }

    public void handleLoginEnterUpn(String to, String text, UserSession session) {
        if (!FieldValidators.isValidUpn(text)) {
            messageService.sendTextMessage(to, "UPN should be up to 11 digits and start with 1 or 2. Please try again.");
            return;
        }

        session.setLoginUpn(text);
        session.setStep("login_enter_pin");
        screenService.sendCodeEntryFlow(to, "Enter PIN:", "Enter PIN");
    }

    public void handleLoginEnterPin(String to, String text, UserSession session) {
        if (!FieldValidators.isValidFiveDigitCode(text)) {
            messageService.sendTextMessage(to, "Invalid PIN. Please enter exactly 5 digits.");
            return;
        }

        CustomerVerificationService.LoginResult result = loginVerificationService.verify(to, session.getLoginUpn(), text);

        if (!result.success()) {
            recordFailedAttemptAndRespond(to, session, "Incorrect UPN or PIN.");
            return;
        }

        // UPN + PIN correct - login complete, no Verification Code step.
        session.setLoginAttempts(0);
        session.setLoginUpn(null);
        session.setAuthenticated(true);
        screenService.sendWelcome(to);
    }

    private void recordFailedAttemptAndRespond(String to, UserSession session, String reasonPrefix) {
        session.setLoginAttempts(session.getLoginAttempts() + 1);

        if (session.getLoginAttempts() >= LoginLockoutService.MAX_LOGIN_ATTEMPTS) {
            lockoutService.applyLockout(to);
            session.setStep("welcome");
            session.setLoginUpn(null);
            messageService.sendTextMessage(to,
                    "Too many incorrect attempts. Your account has been temporarily locked for 10 minutes.");
            screenService.sendHomeScreen(to, session);
            return;
        }

        int attemptsLeft = LoginLockoutService.MAX_LOGIN_ATTEMPTS - session.getLoginAttempts();
        messageService.sendTextMessage(to, reasonPrefix + " You have " + attemptsLeft + " attempt(s) remaining.");
        // WORKSTREAM E: re-send the Flow so the retry also happens
        // securely - without this, the person's only way to try again
        // would be typing the PIN directly into the chat.
        screenService.sendCodeEntryFlow(to, "Enter PIN:", "Enter PIN");
    }
        public void handleLogout(String to, UserSession session) {
        inactivityTimeoutService.cancelTimeout(to);

        // Change the session NOW, not inside the delayed task below.
        // ConversationService saves the session as soon as this message
        // has been handled; anything changed 3 seconds later would never
        // be stored, so the person would stay logged in.
        session.setAuthenticated(false);
        session.setStep("welcome");
        session.setNewSession(true);

        CompletableFuture.runAsync(
                () -> {
                    try {
                        messageService.sendTextMessage(to, "You have successfully logged out. Please type 'Hi' to start a new session.");
                    } catch (Exception err) {
                        log.error("Failed to send logout confirmation to {}: {}", to, err.getMessage());
                    }
                },
                CompletableFuture.delayedExecutor(LOGOUT_DELAY_SECONDS, TimeUnit.SECONDS)
        );
    }    
}
