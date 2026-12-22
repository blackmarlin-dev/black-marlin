package dev.blackmarlin.core.spi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.Test;

class CombinedDataScopeTest {

    /** A scope whose value is set by hand, and which records what runIn handed it. */
    private static final class Fixed implements DataScope {
        private String value;
        private final List<String> ranIn = new ArrayList<>();

        Fixed(String value) {
            this.value = value;
        }

        @Override
        public String dataScope() {
            return value;
        }

        @Override
        public <T> T runIn(String scope, Callable<T> work) throws Exception {
            ranIn.add(scope);
            String before = value;
            value = scope;
            try {
                return work.call();
            } finally {
                value = before;
            }
        }
    }

    @Test
    void noneIsNullAndOneIsItself() {
        assertNull(DataScope.combine(List.of()));
        Fixed only = new Fixed("tenant:a");
        assertSame(only, DataScope.combine(List.of(only)));
    }

    @Test
    void scopesThatAgreeShareTheirValue() throws Exception {
        Fixed data = new Fixed("tenant:a");
        Fixed mongo = new Fixed("tenant:a");
        DataScope combined = DataScope.combine(List.of(data, mongo));
        assertEquals("tenant:a", combined.dataScope());

        combined.runIn("tenant:b", () -> null);
        assertEquals(List.of("tenant:b"), data.ranIn);
        assertEquals(List.of("tenant:b"), mongo.ranIn);
    }

    @Test
    void oneUnknownScopeTakesTheOtherOnesValue() {
        DataScope combined = DataScope.combine(List.of(new Fixed(null), new Fixed("tenant:a")));
        assertEquals("tenant:a", combined.dataScope());
        assertNull(DataScope.combine(List.of(new Fixed(null), new Fixed(null))).dataScope());
    }

    @Test
    void scopesThatDifferAreBothKeptAndHandedBack() throws Exception {
        Fixed data = new Fixed("tenant:a;b");
        Fixed mongo = new Fixed("tenant:c");
        DataScope combined = DataScope.combine(List.of(data, mongo));
        String scope = combined.dataScope();
        assertEquals("scopes:10:tenant:a;b;8:tenant:c;", scope);

        String inside = combined.runIn(scope, () -> data.dataScope() + "|" + mongo.dataScope());
        assertEquals("tenant:a;b|tenant:c", inside);
    }

    @Test
    void aMalformedCombinedScopeIsHandedToEachAsItIs() throws Exception {
        Fixed data = new Fixed("tenant:a");
        Fixed mongo = new Fixed("tenant:b");
        DataScope.combine(List.of(data, mongo)).runIn("scopes:oops", () -> null);
        assertEquals(List.of("scopes:oops"), data.ranIn);
        assertEquals(List.of("scopes:oops"), mongo.ranIn);
    }
}
