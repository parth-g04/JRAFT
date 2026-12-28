package jraft.sim;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HistoryFilenameTest {
    @Test void acceptsFilenameWithoutParent() throws Exception {
        Path file = Path.of(UUID.randomUUID() + ".jsonl");
        try {
            new HistoryRecorder(file);
            assertTrue(Files.isRegularFile(file));
        } finally {
            Files.deleteIfExists(file);
        }
    }
}
