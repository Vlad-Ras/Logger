package com.roften.avilixlogger.core;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

final class DurableFiles {
    private static final boolean WINDOWS = System.getProperty("os.name").startsWith("Windows");

    private DurableFiles() {}

    static void forceDirectory(Path directory) throws IOException {
        // Windows NIO cannot open a directory as a FileChannel. Callers still force file data
        // before an atomic rename. Directory metadata has a separate flush on Linux.
        if (WINDOWS) return;
        try (var channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }
}
