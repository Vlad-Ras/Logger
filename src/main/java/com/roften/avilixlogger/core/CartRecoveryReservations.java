package com.roften.avilixlogger.core;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.UUID;

/** Append-only reservations for a single cart UUID. The original claim stays in its legacy location. */
public final class CartRecoveryReservations {
    private static final int MAX_REISSUES = 1024;

    public record Claim(int sequence, long entry, UUID recipient, String attempt, String reason) {}

    private CartRecoveryReservations() {}

    public static Claim latest(Path original, UUID cart) throws IOException {
        if (!Files.exists(original, LinkOption.NOFOLLOW_LINKS)) return null;
        Path directory = historyDirectory(original, cart);
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) return read(original, cart, 0);
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Недоступен журнал резервов этой штуковины");
        int latest = 0;
        try (var files = Files.newDirectoryStream(directory, "*.nbt")) {
            for (var file : files) {
                String filename = file.getFileName().toString();
                try {
                    int number = Integer.parseInt(filename.substring(0, filename.length() - 4));
                    if (number < 1 || number > MAX_REISSUES || !file.equals(path(directory, number))) {
                        throw new IOException("Неизвестный формат резерва");
                    }
                    latest = Math.max(latest, number);
                } catch (NumberFormatException invalid) {
                    throw new IOException("Некорректный номер резерва", invalid);
                }
            }
        }
        return latest == 0 ? read(original, cart, 0) : read(path(directory, latest), cart, latest);
    }

    private static Claim read(Path file, UUID cart, int sequence) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Резерв недоступен");
        var tag = NbtIo.readCompressed(file, NbtAccounter.create(64 * 1024));
        if (!tag.hasUUID("Id") || !cart.equals(tag.getUUID("Id")) || !tag.hasUUID("Recipient") || tag.getLong("Entry") <= 0
                || sequence > 0 && !tag.hasUUID("Attempt")) throw new IOException("Резерв не подтверждает ID или получателя");
        return new Claim(sequence, tag.getLong("Entry"), tag.getUUID("Recipient"),
                tag.hasUUID("Attempt") ? tag.getUUID("Attempt").toString() : "", tag.getString("Reason"));
    }

    public static void reserveReissue(Path original, UUID cart, Claim expected, long entry, UUID recipient,
                                      UUID attempt, String reason) throws IOException {
        if (expected == null || !expected.equals(latest(original, cart))) {
            throw new IllegalStateException("Резерв изменился. Откройте свежий предпросмотр.");
        }
        if (expected.sequence >= MAX_REISSUES) throw new IllegalStateException("Достигнут лимит истории резервов");
        Path directory = historyDirectory(original, cart);
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectory(directory);
            DurableFiles.forceDirectory(original.getParent());
        }
        var tag = new CompoundTag();
        tag.putUUID("Id", cart);
        tag.putUUID("Recipient", recipient);
        tag.putUUID("Attempt", attempt);
        tag.putLong("Entry", entry);
        tag.putLong("ReservedAt", System.currentTimeMillis());
        tag.putString("Reason", reason);
        var bytes = new ByteArrayOutputStream();
        NbtIo.writeCompressed(tag, bytes);
        try (var file = FileChannel.open(path(directory, expected.sequence + 1), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            var data = ByteBuffer.wrap(bytes.toByteArray());
            while (data.hasRemaining()) file.write(data);
            file.force(true);
        }
        DurableFiles.forceDirectory(directory);
    }

    private static Path historyDirectory(Path original, UUID cart) {
        return original.resolveSibling(cart + "-reissues");
    }

    private static Path path(Path directory, int sequence) {
        return directory.resolve(sequence + ".nbt");
    }
}
