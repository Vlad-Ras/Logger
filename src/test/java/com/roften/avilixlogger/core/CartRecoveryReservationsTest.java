package com.roften.avilixlogger.core;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;

import java.nio.file.Files;
import java.util.Comparator;
import java.util.UUID;

final class CartRecoveryReservationsTest {
    private CartRecoveryReservationsTest() {}

    static void run() throws Exception {
        var directory = Files.createTempDirectory("avilix-cart-reservations");
        try {
            var id = UUID.randomUUID();
            var recipient = UUID.randomUUID();
            var original = directory.resolve(id + ".nbt");
            if (CartRecoveryReservations.latest(original, id) != null) throw new AssertionError("Invented an original claim");
            var tag = new CompoundTag();
            tag.putUUID("Id", id);
            tag.putUUID("Recipient", recipient);
            tag.putLong("Entry", 100);
            NbtIo.writeCompressed(tag, original);
            var first = CartRecoveryReservations.latest(original, id);
            var firstBytes = Files.readAllBytes(original);
            var token = UUID.randomUUID();
            CartRecoveryReservations.reserveReissue(original, id, first, 101, recipient, token, "Verified lost");
            try {
                CartRecoveryReservations.reserveReissue(original, id, first, 101, recipient, token, "Duplicate");
                throw new AssertionError("Allowed a second confirmation against a superseded claim");
            } catch (IllegalStateException expected) {
                if (!expected.getMessage().contains("предпросмотр")) throw expected;
            }
            var latest = CartRecoveryReservations.latest(original, id);
            if (latest.sequence() != 1 || latest.entry() != 101 || !latest.attempt().equals(token.toString())
                    || !latest.reason().equals("Verified lost") || !recipient.equals(latest.recipient())
                    || !java.util.Arrays.equals(firstBytes, Files.readAllBytes(original))) {
                throw new AssertionError("Reissue did not retain both durable claims");
            }
        } finally {
            try (var files = Files.walk(directory)) {
                for (var file : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(file);
            }
        }
        System.out.println("CART_RECOVERY_RESERVATIONS_OK: original claim retained, duplicate confirmation rejected");
    }
}
