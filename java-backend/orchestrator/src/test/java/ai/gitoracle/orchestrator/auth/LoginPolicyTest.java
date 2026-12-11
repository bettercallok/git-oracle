package ai.gitoracle.orchestrator.auth;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LoginPolicyTest {

    private final LoginPolicy policy = new LoginPolicy(" Alice , bob ", "42, not-a-number");

    @Test
    void anInvitedLoginIsMatchedWhateverItsCase() {
        assertThat(policy.isInvited(1, "ALICE")).isTrue();
        assertThat(policy.isInvited(1, "mallory")).isFalse();
        assertThat(policy.isInvited(1, null)).isFalse();
    }

    @Test
    void anInvitedIdIsMatchedAsAnIdWhateverTheLogin() {
        LoginPolicy byId = new LoginPolicy("1234, carol", "");
        assertThat(byId.isInvited(1234, "renamed-user")).isTrue();
        assertThat(byId.isInvited(99, "1234")).isFalse();
        assertThat(byId.isInvited(99, "Carol")).isTrue();
        assertThat(new LoginPolicy("1234", "").admitsAnyone()).isTrue();
    }

    @Test
    void anAdminIsMatchedByIdNeverByLogin() {
        assertThat(policy.isPlatformAdmin(42)).isTrue();
        assertThat(policy.isPlatformAdmin(7)).isFalse();
        assertThat(new LoginPolicy("", "alice").isPlatformAdmin(7)).isFalse();
    }

    @Test
    void emptyListsAdmitNobody() {
        assertThat(new LoginPolicy("", "").admitsAnyone()).isFalse();
        assertThat(new LoginPolicy(null, null).admitsAnyone()).isFalse();
        assertThat(policy.admitsAnyone()).isTrue();
    }

    @Test
    void openSignupLetsAnyoneOwnAnOrganisationButOnlyTheListIsTheList() {
        LoginPolicy open = new LoginPolicy("alice", "", true, 100, 50, 5_000_000);
        assertThat(open.mayOwnOrganization(7, "mallory")).isTrue();
        assertThat(open.isInvited(7, "mallory")).isFalse();
        assertThat(open.admitsAnyone()).isTrue();
        assertThat(new LoginPolicy("", "", true, 100, 50, 5_000_000).admitsAnyone()).isTrue();
        assertThat(policy.mayOwnOrganization(7, "mallory")).isFalse();
        assertThat(policy.mayOwnOrganization(7, "alice")).isTrue();
    }

    @Test
    void openSignupWithoutMonthlyLimitsRefusesToStart() {
        assertThatThrownBy(() -> new LoginPolicy("", "", true, 100, 0, 5_000_000))
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("GITORACLE_ORG_MONTHLY_JOBS");
        assertThatThrownBy(() -> new LoginPolicy("", "", true, 100, 50, 0))
            .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new LoginPolicy("", "", true, 0, 50, 5_000_000))
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("GITORACLE_SIGNUP_MAX_ORGANIZATIONS");
        // Invite-only needs no limits: the operator chose every organisation.
        assertThat(new LoginPolicy("", "", false, 0, 0, 0).isOpenSignup()).isFalse();
    }
}
