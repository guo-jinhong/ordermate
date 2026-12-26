package com.ecommerce.service.v2;
import org.junit.jupiter.api.Test;
import java.util.Map;
import static org.assertj.core.api.Assertions.*;
class ReplacementScopeTest {
    private void check(Map<String,Integer> before, Map<String,Integer> after, String target) throws Exception {
        var type = Class.forName("com.ecommerce.service.v2.ReplacementScope");
        type.getDeclaredMethod("item", Map.class, Map.class, String.class).invoke(null,before,after,target);
    }
    @Test void replacesOnlyTargetAllocation() throws Exception {
        check(Map.of("r:1",2,"s:1",1), Map.of("r:2",2,"s:1",1), "r:1");
    }
    @Test void rejectsChangedRetainedAllocation() {
        assertThatThrownBy(() -> check(Map.of("r:1",2,"s:1",1),Map.of("r:2",2,"s:1",2),"r:1"))
            .hasRootCauseInstanceOf(com.ecommerce.exception.V2ApiException.class);
    }
    @Test void rejectsPartialOrSplitTarget() {
        assertThatThrownBy(() -> check(Map.of("r:1",2),Map.of("r:2",1,"r:3",1),"r:1"))
            .hasRootCauseInstanceOf(com.ecommerce.exception.V2ApiException.class);
    }
}
