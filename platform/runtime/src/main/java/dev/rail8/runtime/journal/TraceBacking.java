package dev.rail8.runtime.journal;

import java.io.IOException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;

/** Evidence that trace allocations cannot consume the blocks backing the delivery filesystem. */
final class TraceBacking {
    private TraceBacking() {}

    static void requireIndependent(Path delivery, Path trace, FileStore storage) throws IOException {
        if (storage.getTotalSpace() > TraceProvision.LIMIT) throw new IOException("the trace filesystem exceeds its physical ceiling");
        if ("tmpfs".equals(storage.type())) return; // the caller confirmed a distinct device, with its own kernel size limit
        if (!"ext4".equals(storage.type()) || !"ext4".equals(Files.getFileStore(delivery).type())) {
            throw new IOException("independent persistent trace capacity requires verified ext4 block devices");
        }
        try (var cpu = Files.lines(Path.of("/proc/cpuinfo"))) {
            if (cpu.anyMatch(line -> line.startsWith("flags") && line.contains(" hypervisor"))) {
                throw new IOException("physical provisioning behind a hypervisor is unverified");
            }
        }
        String writer = fullDisk(linuxDevice(delivery));
        String capture = fullDisk(linuxDevice(trace));
        if (writer.equals(capture)) throw new IOException("delivery and trace resolve to the same disk");
    }

    private static Path linuxDevice(Path path) throws IOException {
        return Path.of("/sys/dev/block", deviceNumber(path)).toRealPath();
    }

    static String deviceNumber(Path path) throws IOException {
        long device = (long) Files.getAttribute(path, "unix:dev");
        long major = ((device >>> 8) & 0xfffL) | ((device >>> 32) & 0xfffff000L);
        long minor = (device & 0xffL) | ((device >>> 12) & 0xffffff00L);
        return major + ":" + minor;
    }

    /** A directly attached ATA disk whose controller reports full provisioning and a persistent world-wide ID. */
    static String fullDisk(Path mountedDevice) throws IOException {
        Path disk = Files.exists(mountedDevice.resolve("partition")) ? mountedDevice.getParent() : mountedDevice;
        boolean ata = false;
        for (Path part : disk) {
            String name = part.toString();
            if (name.equals("virtual") || name.startsWith("virtio") || name.startsWith("vmbus")) {
                throw new IOException("virtual or layered trace backing is unverified");
            }
            if (name.matches("ata[0-9]+")) ata = true;
        }
        if (!ata || !Files.readString(disk.resolve("device/vendor")).strip().equals("ATA")) {
            throw new IOException("unverified backing disk");
        }
        try (var slaves = Files.list(disk.resolve("slaves"));
             var units = Files.list(disk.resolve("device/scsi_disk"))) {
            if (slaves.findAny().isPresent()) throw new IOException("layered trace backing is unverified");
            var devices = units.limit(2).toList();
            if (devices.size() != 1 || !Files.readString(devices.getFirst().resolve("thin_provisioning")).strip().equals("0")) {
                throw new IOException("thin or unknown provisioning on the backing disk");
            }
        }
        String wwid = Files.readString(disk.resolve("device/wwid")).strip();
        if (!wwid.matches("(?i)(naa|eui)\\.[0-9a-f]{16,32}")) throw new IOException("no physical disk identity");
        return wwid.toLowerCase(java.util.Locale.ROOT);
    }
}
