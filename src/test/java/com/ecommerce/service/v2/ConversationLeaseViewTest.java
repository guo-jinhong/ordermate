package com.ecommerce.service.v2;

import com.ecommerce.entity.OmConversation;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class ConversationLeaseViewTest {
    private OmConversation conversation() {
        var c=new OmConversation();c.setNextSeq(1L);c.setSummaryVersion(0L);c.setSummaryThroughSeq(0L);
        c.setActiveRunId("11111111-1111-4111-8111-111111111111");c.setRunOwnerHash("private-owner-hash");return c;
    }
    @Test void onlyExpiredActiveRunCanBeResumed() {
        var c=conversation();c.setRunLeaseExpiresAt(Instant.now().plusSeconds(90));
        assertThat(V2Mapper.toDetail(c).runLeaseExpired()).isFalse();
        c.setRunLeaseExpiresAt(Instant.now().minusSeconds(5));
        assertThat(V2Mapper.toDetail(c).runLeaseExpired()).isTrue();
        c.setActiveRunId(null);
        assertThat(V2Mapper.toDetail(c).runLeaseExpired()).isFalse();
    }
    @Test void leaseViewDoesNotExposeOwnershipAuthority() throws Exception {
        var c=conversation();c.setRunLeaseExpiresAt(Instant.now().minusSeconds(5));
        String view=new ObjectMapper().findAndRegisterModules().writeValueAsString(V2Mapper.toDetail(c));
        assertThat(view).contains("\"runLeaseExpired\":true").doesNotContain("private-owner-hash","runOwner");
    }
}
