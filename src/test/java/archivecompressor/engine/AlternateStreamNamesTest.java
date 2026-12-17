package archivecompressor.engine;

import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.assertEquals;

class AlternateStreamNamesTest {
    @Test
    void ignoresOnlyTheUnnamedMainStream() {
        assertEquals(List.of("Zone.Identifier", "custom", " "),
                ArchivePlanner.alternateStreamNames(List.of("", "Zone.Identifier", "custom", " ")));
        assertEquals(List.of(), ArchivePlanner.alternateStreamNames(List.of("")));
    }
}
