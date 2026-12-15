package registrator;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LiveSetBuilderTest {

    private static LiveSetBuilder<String> liveSet(String... ids) {
        return new LiveSetBuilder<>(List.of(ids), Function.identity());
    }

    @Test
    void anEditRemovesItsInputsAndAppendsItsOutputsInOrder() {
        LiveSetBuilder<String> builder = liveSet("a", "b", "c");

        assertTrue(builder.apply(List.of("x", "y"), List.of("a", "c")));
        assertEquals(List.of("b", "x", "y"), builder.build());
    }

    @Test
    void anEditWithNoRemovalsOnlyAppends() {
        LiveSetBuilder<String> builder = liveSet("a");

        assertTrue(builder.apply(List.of("b"), List.of()));
        assertEquals(List.of("a", "b"), builder.build());
    }

    @Test
    void anEditWithNoOutputsOnlyRemoves() {
        LiveSetBuilder<String> builder = liveSet("a", "b");

        assertTrue(builder.apply(List.of(), List.of("a", "b")));
        assertEquals(List.of(), builder.build());
    }

    @Test
    void removingAnIdThatIsNotLiveRejectsTheWholeEdit() {
        LiveSetBuilder<String> builder = liveSet("a", "b");

        assertFalse(builder.apply(List.of("x"), List.of("a", "c")));
        assertEquals(List.of("a", "b"), builder.build(), "a rejected edit must change nothing, not even its valid parts");
    }

    @Test
    void removingTheSameIdTwiceRejectsTheWholeEdit() {
        LiveSetBuilder<String> builder = liveSet("a", "b");

        assertFalse(builder.apply(List.of("x"), List.of("a", "a")));
        assertEquals(List.of("a", "b"), builder.build());
    }

    @Test
    void addingAnIdThatIsAlreadyLiveRejectsTheWholeEdit() {
        LiveSetBuilder<String> builder = liveSet("a", "b");

        assertFalse(builder.apply(List.of("b"), List.of()));
        assertEquals(List.of("a", "b"), builder.build());
    }

    @Test
    void addingTheSameIdTwiceRejectsTheWholeEdit() {
        LiveSetBuilder<String> builder = liveSet("a");

        assertFalse(builder.apply(List.of("x", "x"), List.of()));
        assertEquals(List.of("a"), builder.build());
    }

    @Test
    void addsAreJudgedAgainstTheLiveSetBeforeTheEditSoRemovingAndReAddingAnIdIsRejected() {
        LiveSetBuilder<String> builder = liveSet("a", "b");

        assertFalse(builder.apply(List.of("a"), List.of("a")));
        assertEquals(List.of("a", "b"), builder.build());
    }

    @Test
    void aRejectedEditLeavesTheBuilderUsableForTheNextEdit() {
        LiveSetBuilder<String> builder = liveSet("a", "b");

        assertFalse(builder.apply(List.of("x"), List.of("c")));
        assertTrue(builder.apply(List.of("x"), List.of("a")));
        assertEquals(List.of("b", "x"), builder.build());
    }
}
