
package com.kafka.backend.workflow.queue;

import com.kafka.backend.workflow.attention.AttentionException;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.*;

class WorkQueueConfigTest {
    private static final UUID OWNER = UUID.randomUUID();
    private static final String WORKER = "fixture-worker-credential".repeat(2);
    private static final String CODEX = "fixture-codex-credential".repeat(2);

    @Test void workerAndCodexCredentialsHaveSeparateScopes() {
        var config=new WorkQueueConfig(true,false,OWNER.toString(),WORKER,CODEX);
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

    @Test void rollbackCanPauseBothCapturePaths() {
        var config=new WorkQueueConfig(false,true,OWNER.toString(),WORKER,CODEX);
        assertThat(config.enabled).isFalse();
        assertThat(config.legacyPaused).isTrue();
        assertThatThrownBy(()->config.ownerFor(WORKER,true)).isInstanceOf(AttentionException.class)
                .hasMessage("WORK_QUEUE_DISABLED");
    }
}
