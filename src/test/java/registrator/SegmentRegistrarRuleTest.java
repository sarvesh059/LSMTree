package registrator;

import constants.SegmentAction;
import core.Segment;
import core.key.KeyCodecImpl.IntegerKeyCodec;
import exception.LiveSetBuildingException;
import manifest.Manifest;
import manifest.ManifestPayload;
import manifest.dto.SegmentChangeLog;
import memTable.MemTable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SegmentRegistrarRuleTest {
    private static final List<String> LIVE = List.of("dataFile-a", "dataFile-b");

    @TempDir
    Path dir;

    static Stream<Arguments> rejectedEdits() {
        return Stream.of(
                Arguments.of("removes an id that is not live", List.of("dataFile-x"), List.of("dataFile-c")),
                Arguments.of("removes the same id twice", List.of("dataFile-x"), List.of("dataFile-a", "dataFile-a")),
                Arguments.of("adds an id that is already live", List.of("dataFile-b"), List.of()),
                Arguments.of("adds the same id twice", List.of("dataFile-x", "dataFile-x"), List.of()),
                Arguments.of("removes and re-adds the same id", List.of("dataFile-a"), List.of("dataFile-a"))
        );
    }

    private File manifestFile() {
        return dir.resolve("manifest.log").toFile();
    }

    private Segment<Integer> segment(String id) {
        @SuppressWarnings("unchecked")
        Segment<Integer> segment = mock(Segment.class);
        when(segment.getDataFile()).thenReturn(dir.resolve(id).toFile());
        return segment;
    }

    private List<Segment<Integer>> segments(List<String> ids) {
        return ids.stream().map(this::segment).toList();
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

    private SegmentRegistrar<Integer> registrarWithLiveSegments() throws IOException {
        SegmentRegistrar<Integer> registrar = openRegistrar();
        for (String id : LIVE) registrar.flush(segment(id), memTable());
        return registrar;
    }

    private void writeManifest(List<String> added, List<String> removed) throws IOException {
        Manifest manifest = Manifest.initialiseManifestFile(manifestFile()).manifest();
        for (String id : LIVE) manifest.append(new ManifestPayload(List.of(new SegmentChangeLog(id, SegmentAction.ADDED))));
        List<SegmentChangeLog> changes = new ArrayList<>();
        added.forEach(id -> changes.add(new SegmentChangeLog(id, SegmentAction.ADDED)));
        removed.forEach(id -> changes.add(new SegmentChangeLog(id, SegmentAction.REMOVED)));
        manifest.append(new ManifestPayload(changes));
    }

    @ParameterizedTest(name = "online: {0}")
    @MethodSource("rejectedEdits")
    void anOnlineEditTheRuleRejectsAppendsNothingAndChangesNothing(String shape, List<String> added, List<String> removed) throws IOException {
        SegmentRegistrar<Integer> registrar = registrarWithLiveSegments();
        byte[] manifestBefore = Files.readAllBytes(manifestFile().toPath());
        Version<Integer> versionBefore = registrar.getCurrentVersion();

        assertThrows(LiveSetBuildingException.class, () -> registrar.compaction(segments(added), segments(removed)), shape);

        assertAll(
                () -> assertArrayEquals(manifestBefore, Files.readAllBytes(manifestFile().toPath()), shape + ": a rejected edit must never reach the manifest"),
                () -> assertEquals(versionBefore, registrar.getCurrentVersion(), shape + ": a rejected edit must not publish a version"),
                () -> assertEquals(LIVE, liveNames(registrar))
        );
    }

    @ParameterizedTest(name = "replay: {0}")
    @MethodSource("rejectedEdits")
    void aRecordTheRuleRejectsMakesTheOpenRefuseAndNamesTheRecord(String shape, List<String> added, List<String> removed) throws IOException {
        writeManifest(added, removed);
        byte[] manifestBefore = Files.readAllBytes(manifestFile().toPath());

        LiveSetBuildingException refusal = assertThrows(LiveSetBuildingException.class, this::openRegistrar, shape);

        assertAll(
                () -> Stream.concat(added.stream(), removed.stream()).forEach(id ->
                        assertTrue(refusal.getMessage().contains(id), shape + ": the refusal must name " + id + ", got: " + refusal.getMessage())),
                () -> assertArrayEquals(manifestBefore, Files.readAllBytes(manifestFile().toPath()), shape + ": a refused open must leave the manifest untouched")
        );
    }

    @ParameterizedTest(name = "accepted the same way online and on replay: {0}")
    @MethodSource("acceptedEdits")
    void anEditTheRuleAcceptsGivesTheSameLiveSetOnlineAndOnReplay(String shape, List<String> added, List<String> removed, List<String> expected) throws IOException {
        SegmentRegistrar<Integer> online = registrarWithLiveSegments();
        online.compaction(segments(added), segments(removed));

        assertEquals(expected, liveNames(online), shape + " online");
        assertEquals(expected, liveNames(openRegistrar()), shape + " after replay");
    }

    static Stream<Arguments> acceptedEdits() {
        return Stream.of(
                Arguments.of("replaces one input with one output", List.of("dataFile-x"), List.of("dataFile-a"), List.of("dataFile-b", "dataFile-x")),
                Arguments.of("merges both inputs into two outputs", List.of("dataFile-x", "dataFile-y"), List.of("dataFile-a", "dataFile-b"), List.of("dataFile-x", "dataFile-y")),
                Arguments.of("drops both inputs with no output", List.of(), List.of("dataFile-a", "dataFile-b"), List.of())
        );
    }
}
