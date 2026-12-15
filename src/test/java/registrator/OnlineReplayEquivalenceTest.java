package registrator;

import core.Segment;
import core.key.KeyCodecImpl.IntegerKeyCodec;
import exception.LiveSetBuildingException;
import memTable.MemTable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class OnlineReplayEquivalenceTest {
    private static final int STEPS = 300;

    @TempDir
    Path dir;

    private int nextId;

    private File manifestFile() {
        return dir.resolve("manifest.log").toFile();
    }

    private Segment<Integer> segment(String id) {
        @SuppressWarnings("unchecked")
        Segment<Integer> segment = mock(Segment.class);
        when(segment.getDataFile()).thenReturn(dir.resolve(id).toFile());
        return segment;
    }

    private Segment<Integer> newSegment() {
        return segment("dataFile-" + nextId++);
    }

    private static MemTable<Integer> memTable() {
        return new MemTable<>(1_000_000, new IntegerKeyCodec());
    }

    private SegmentRegistrar<Integer> openRegistrar() throws IOException {
        return SegmentRegistrar.open(manifestFile(), memTable(), (id, directory) -> segment(id));
    }

    private static List<String> liveNames(SegmentRegistrar<Integer> registrar) {
        return registrar.getCurrentVersion().segments().stream().map(segment -> segment.getDataFile().getName()).toList();
    }

    @ParameterizedTest(name = "seed {0}")
    @ValueSource(longs = {1L, 7L, 42L, 20261215L, 987654321L})
    void randomFlushesAndCompactionsIncludingStaleOnesReplayToTheLiveSetHeldOnline(long seed) throws IOException {
        Random random = new Random(seed);
        SegmentRegistrar<Integer> registrar = openRegistrar();
        List<List<Segment<Integer>>> history = new ArrayList<>();
        int accepted = 0;
        int rejected = 0;

        for (int step = 0; step < STEPS; step++) {
            List<Segment<Integer>> live = registrar.getCurrentVersion().segments();
            history.add(live);
            if (live.size() < 2 || random.nextInt(10) < 4) {
                registrar.flush(newSegment(), memTable());
                continue;
            }
            List<Segment<Integer>> source = random.nextBoolean() ? live : history.get(random.nextInt(history.size()));
            if (source.isEmpty()) continue;
            List<Segment<Integer>> shuffled = new ArrayList<>(source);
            Collections.shuffle(shuffled, random);
            List<Segment<Integer>> inputs = shuffled.subList(0, 1 + random.nextInt(Math.min(3, shuffled.size())));
            List<Segment<Integer>> outputs = new ArrayList<>();
            int outputCount = random.nextInt(3);
            for (int i = 0; i < outputCount; i++) outputs.add(newSegment());
            try {
                registrar.compaction(outputs, inputs);
                accepted++;
            } catch (LiveSetBuildingException e) {
                rejected++;
            }

            if (step % 100 == 99) {
                List<String> online = liveNames(registrar);
                registrar = openRegistrar();
                assertEquals(online, liveNames(registrar), "seed " + seed + ", reopen at step " + step);
            }
        }

        List<String> online = liveNames(registrar);
        assertEquals(online, liveNames(openRegistrar()), "seed " + seed + ": replay must give the live set held online, in order");
        assertEquals(online, liveNames(openRegistrar()), "seed " + seed + ": replaying the snapshot written by the previous open must give it again");
        assertTrue(accepted > 0 && rejected > 0, "seed " + seed + " must exercise both accepted and stale compactions: accepted=" + accepted + ", rejected=" + rejected);
    }
}
