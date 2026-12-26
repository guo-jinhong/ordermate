package com.ecommerce.service.v2;

import com.ecommerce.entity.OmConversation;
import com.ecommerce.exception.V2ApiException;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RunLeaseGuardTest {
    @Test
    void idleConversationDoesNotAuthorizeNewAgentWrites() {
        assertThatThrownBy(() -> RunLeaseGuard.requireWritable(new OmConversation(), null, null))
                .isInstanceOf(V2ApiException.class);
    }

    @Test
    void finishedRunCannotWriteWhenConversationIsIdle() {
        assertThatThrownBy(() -> RunLeaseGuard.requireWritable(new OmConversation(), "old-run", "old-owner"))
                .isInstanceOf(V2ApiException.class);
    }
}
