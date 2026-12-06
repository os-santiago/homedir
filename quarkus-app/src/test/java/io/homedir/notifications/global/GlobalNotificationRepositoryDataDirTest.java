package io.homedir.notifications.global;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Global notifications persist under homedir.data.dir instead of a hardcoded ./data. */
class GlobalNotificationRepositoryDataDirTest {

  @TempDir Path dataDir;

  @Test
  void persistsUnderConfiguredDataDir() {
    GlobalNotificationRepository repository = new GlobalNotificationRepository();
    repository.dataDirPath = dataDir.toString();
    repository.init();

    ArrayDeque<GlobalNotification> buffer = new ArrayDeque<>();
    buffer.add(new GlobalNotification());
    repository.save(buffer);

    assertTrue(Files.exists(dataDir.resolve("notifications-global-ws.json")));
    assertEquals(1, repository.load().size());
  }
}
