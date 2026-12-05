package com.trading.persistence;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/** 在同一目录完成 UTF-8 快照后原子替换；写入或替换失败时保留原档。 */
final class SnapshotFile {
    private SnapshotFile() {}

    static void replace(Path file, CharSequence content) throws IOException {
        Path target = file.toAbsolutePath();
        Path directory = Files.createDirectories(target.getParent());
        Path pending = Files.createTempFile(directory, ".snapshot-", ".tmp");
        try {
            Files.writeString(pending, content);
            Files.move(pending, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(pending);
        }
    }
}
