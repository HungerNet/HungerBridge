package com.hungerbridge.common;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Memory of this process as the operating system counts it, in bytes. Known on Linux only; 0
 * elsewhere.
 *
 * @param resident memory in use
 * @param virtual  address space
 */
public record ProcessMemory(long resident, long virtual) {

    private static final Path STATUS = Path.of("/proc/self/status");

    public static ProcessMemory read() {
        return read(STATUS);
    }

    static ProcessMemory read(Path status) {
        long resident = 0L;
        long virtual = 0L;
        if (Files.isReadable(status)) {
            try {
                for (String line : Files.readAllLines(status)) {
                    if (line.startsWith("VmRSS:")) resident = bytes(line);
                    else if (line.startsWith("VmSize:")) virtual = bytes(line);
                }
            } catch (IOException | RuntimeException e) {
                return new ProcessMemory(0L, 0L);
            }
        }
        return new ProcessMemory(resident, virtual);
    }

    /** {@code VmRSS:   123456 kB} */
    private static long bytes(String line) {
        return Long.parseLong(line.trim().split("\\s+")[1]) * 1024L;
    }
}
