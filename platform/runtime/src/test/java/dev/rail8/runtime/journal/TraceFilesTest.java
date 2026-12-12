package dev.rail8.runtime.journal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class TraceFilesTest {
    @Test
    void anUnprovisionedSharedMountNeverAllocatesEvenOneOptionalFile(@TempDir Path dir) throws Exception {
        var files = new TraceFiles(JournalFixture.settings(dir).config(), JournalFiles.real());
        Files.createDirectory(dir.resolve("trace"));
        assertThrows(IOException.class, () -> files.copy(1, 200, new ByteArrayInputStream(new byte[200])));
        try (var entries = Files.list(dir.resolve("trace"))) { assertEquals(0, entries.count()); }
    }

    @Test
    void virtualThinAndUnidentifiedDevicesCannotEstablishIndependentCapacity(@TempDir Path sys) throws Exception {
        Path virtual = Files.createDirectories(sys.resolve("devices/virtual/block/dm-1"));
        assertThrows(IOException.class, () -> TraceBacking.fullDisk(virtual));
        Path disk = Files.createDirectories(sys.resolve("devices/ata1/block/sda"));
        Files.createDirectory(disk.resolve("slaves"));
        Path unit = Files.createDirectories(disk.resolve("device/scsi_disk/unit"));
        Files.writeString(disk.resolve("device/vendor"), "ATA");
        Files.writeString(unit.resolve("thin_provisioning"), "1");
        Files.writeString(disk.resolve("device/wwid"), "naa.500000000000002a");
        assertThrows(IOException.class, () -> TraceBacking.fullDisk(disk));
        Files.writeString(unit.resolve("thin_provisioning"), "0");
        assertEquals("naa.500000000000002a", TraceBacking.fullDisk(disk));
        Files.writeString(disk.resolve("device/wwid"), "");
        assertThrows(IOException.class, () -> TraceBacking.fullDisk(disk));
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void stagingChargesCrashedFilesAndConcurrentSlotsAtTheExactPhysicalCeiling() throws Exception {
        Path dir = Files.createTempDirectory(Path.of("/dev/shm"), "rail8-staging-");
        long maximum = 65_536;
        try {
            long block = Files.getFileStore(dir).getBlockSize();
            int slot = Math.toIntExact(2 * block);
            TraceProvision.provision(dir, maximum, 2, slot);
            var files = new TraceFiles(JournalFixture.settings(dir).maxBytes(maximum).config(), JournalFiles.real());
            try (var crash = FileChannel.open(dir.resolve("trace/1.stage"), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                crash.position((64L << 20) - slot - 1);
                crash.write(java.nio.ByteBuffer.wrap(new byte[]{1}));
            }
            long available = Files.getFileStore(dir).getUsableSpace();
            var started = new CountDownLatch(1);
            var proceed = new CountDownLatch(1);
            byte[] binary = new byte[slot - 100];
            try (var worker = Executors.newVirtualThreadPerTaskExecutor()) {
                var accepted = worker.submit(() -> files.copy(2, binary.length, new ByteArrayInputStream(binary) {
                    @Override public int read(byte[] b, int off, int len) {
                        started.countDown();
                        try {
                            if (!proceed.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("test did not release staging");
                        } catch (InterruptedException stopped) { throw new IllegalStateException(stopped); }
                        return super.read(b, off, len);
                    }
                    @Override public int readNBytes(byte[] b, int off, int len) { return read(b, off, len); }
                }));
                try {
                    assertTrue(started.await(10, TimeUnit.SECONDS), "one active slot fits exactly at the ceiling");
                    assertThrows(IOException.class, () -> files.copy(3, binary.length, new ByteArrayInputStream(binary)));
                    assertEquals(available, Files.getFileStore(dir).getUsableSpace());
                } finally { proceed.countDown(); }
                assertEquals(2, accepted.get(10, TimeUnit.SECONDS).segment());
                assertEquals(3, files.copy(3, binary.length, new ByteArrayInputStream(binary)).segment());
            }
        } finally {
            try (var paths = Files.walk(dir)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void sharedTmpfsReusesPhysicalPagesAndDoesNotRecycleAnOpenGeneration() throws Exception {
        Path dir = Files.createTempDirectory(Path.of("/dev/shm"), "rail8-slots-");
        try {
            long maximum = 65_536;
            long block = Files.getFileStore(dir).getBlockSize();
            int slot = Math.toIntExact(3 * block);
            var files = new TraceFiles(JournalFixture.settings(dir).maxBytes(maximum).config(), JournalFiles.real());
            try (var lock = FileChannel.open(dir.resolve("LOCK"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 var held = lock.lock()) {
                assertThrows(IOException.class, () -> TraceProvision.provision(dir, maximum, 1, slot));
            }
            assertThrows(IOException.class, () -> TraceProvision.provision(dir, Long.MAX_VALUE, 1, slot));
            Path interrupted = dir.resolve("trace/provision-interrupted.pending");
            Files.write(interrupted, new byte[slot / 2]);
            TraceProvision.provision(dir, maximum, 1, slot);
            assertFalse(Files.exists(interrupted));
            var store = Files.getFileStore(dir);
            long room = store.getUsableSpace();
            byte[] binary = new byte[slot - 100];
            Arrays.fill(binary, (byte) 121);
            var atFloor = new TraceFiles(JournalFixture.settings(dir).maxBytes(TraceProvision.room(dir)).config(), JournalFiles.real());
            assertThrows(IOException.class, () -> atFloor.copy(4, binary.length, new ByteArrayInputStream(binary)));
            var ref = files.copy(5, binary.length, new ByteArrayInputStream(binary));
            assertEquals(room, store.getUsableSpace());
            assertEquals(slot, Files.size(dir.resolve("trace/5.rec")));
            var reopened = new TraceFiles(JournalFixture.settings(dir).maxBytes(maximum).config(), JournalFiles.real());
            assertEquals(List.of(5L), reopened.generations(0, 3));
            assertThrows(IOException.class, () -> reopened.copy(6, binary.length, new ByteArrayInputStream(binary)));
            try (var opened = reopened.raw(ref)) {
                assertThrows(IOException.class, () -> reopened.delete(5));
                assertArrayEquals(binary, opened.readAllBytes());
            }
            reopened.delete(5);
            assertTrue(reopened.generations(0, 1).isEmpty());
            assertThrows(IOException.class, () -> reopened.raw(ref));
            assertEquals(room, store.getUsableSpace());
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
                var active = workers.submit(() -> reopened.copy(7, binary.length, new java.io.InputStream() {
                    @Override public int read() throws IOException {
                        entered.countDown();
                        try {
                            if (!release.await(5, TimeUnit.SECONDS)) throw new IOException("test did not release staging");
                            return -1;
                        } catch (InterruptedException stopped) {
                            throw new IOException(stopped);
                        }
                    }
                }));
                try {
                    assertTrue(entered.await(5, TimeUnit.SECONDS));
                    assertThrows(IOException.class, () -> reopened.copy(8, binary.length, new ByteArrayInputStream(binary)));
                    assertThrows(IOException.class, () -> reopened.delete(7));
                    assertEquals(room, store.getUsableSpace());
                } finally {
                    release.countDown();
                }
                assertInstanceOf(IOException.class, assertThrows(java.util.concurrent.ExecutionException.class, active::get).getCause());
            }
            assertEquals(List.of(7L), reopened.generations(0, 2));
            reopened.delete(7);
            var next = reopened.copy(8, binary.length, new ByteArrayInputStream(binary));
            try (var opened = reopened.raw(next)) { assertArrayEquals(binary, opened.readAllBytes()); }
            assertEquals(room, store.getUsableSpace());
        } finally {
            try (var paths = Files.walk(dir)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }
}
