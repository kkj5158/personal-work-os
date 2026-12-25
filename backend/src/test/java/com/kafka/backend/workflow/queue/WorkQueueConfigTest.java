
package com.kafka.backend.workflow.queue;

import com.kafka.backend.workflow.attention.AttentionException;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.util.UUID;

import static org.assertj.core.api.Assertions.*;

class WorkQueueConfigTest {
    private static final UUID OWNER = UUID.randomUUID();
    private static final String WORKER = "fixture-worker-credential".repeat(2);
    private static final String CODEX = "fixture-codex-credential".repeat(2);

    @Test void workerAndCodexCredentialsHaveSeparateScopes() {
        var config=new WorkQueueConfig(true,false,OWNER.toString(),WORKER,CODEX,false,false,false,false,"lab",new MockEnvironment());
        assertThat(config.ownerFor(WORKER,true)).isEqualTo(OWNER);
        assertThat(config.ownerFor(CODEX,false)).isEqualTo(OWNER);
        assertThatThrownBy(()->config.ownerFor(WORKER,false)).isInstanceOf(AttentionException.class)
                .hasMessage("CREDENTIAL_REQUIRED");
        assertThatThrownBy(()->config.ownerFor(CODEX,true)).isInstanceOf(AttentionException.class)
                .hasMessage("CREDENTIAL_REQUIRED");
        assertThatThrownBy(()->config.ownerFor(null,true)).isInstanceOf(AttentionException.class)
                .hasMessage("CREDENTIAL_REQUIRED");
        assertThatThrownBy(()->config.authorizeOwner(UUID.randomUUID())).isInstanceOf(AttentionException.class)
                .hasMessage("OWNER_REQUIRED");
    }

    @Test void hostedDevUsesAuthenticatedOwnerAndKeepsAiAndLegacyIndependent() {
        var environment=new MockEnvironment();
        environment.setActiveProfiles("hosted-dev");
        var config=new WorkQueueConfig(true,false,"",WORKER,"",true,false,false,false,"dev",environment);
        UUID other=UUID.randomUUID();
        assertThat(config.authorizeOwner(OWNER)).isEqualTo(OWNER);
        assertThat(config.authorizeOwner(other)).isEqualTo(other);
        assertThat(config.workerOwner(other.toString())).isEqualTo(other);
        assertThat(config.legacyPaused).isFalse();
        assertThatThrownBy(()->config.ownerFor(CODEX,false)).hasMessage("AI_CAPTURE_DISABLED");
        environment.setActiveProfiles("hosted-dev","prod");
        assertThatThrownBy(()->new WorkQueueConfig(true,false,"",WORKER,"",true,false,false,false,"dev",environment))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void productionManualModeDoesNotEnableAiOrChangeLegacy() {
        var environment=new MockEnvironment();
        environment.setActiveProfiles("prod");
        var config=new WorkQueueConfig(true,false,OWNER.toString(),WORKER,"",false,true,false,false,"prod",environment);
        assertThat(config.visibleTo(OWNER)).isTrue();
        UUID other=UUID.randomUUID();
        assertThat(config.visibleTo(other)).isFalse();
        assertThatThrownBy(()->config.workerOwner(other.toString())).hasMessage("OWNER_REQUIRED");
        assertThat(config.workerOwner(OWNER.toString())).isEqualTo(OWNER);
        assertThat(config.chatgptCapture).isFalse();
        assertThat(config.codexCapture).isFalse();
        assertThat(config.legacyPaused).isFalse();
        assertThatThrownBy(()->new WorkQueueConfig(true,false,OWNER.toString(),WORKER,"",false,true,false,false,"dev",environment))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void rollbackCanPauseBothCapturePaths() {
        var config=new WorkQueueConfig(false,true,OWNER.toString(),WORKER,CODEX,false,false,false,false,"lab",new MockEnvironment());
        assertThat(config.enabled).isFalse();
        assertThat(config.legacyPaused).isTrue();
        assertThatThrownBy(()->config.ownerFor(WORKER,true)).isInstanceOf(AttentionException.class)
                .hasMessage("WORK_QUEUE_DISABLED");
    }
}
