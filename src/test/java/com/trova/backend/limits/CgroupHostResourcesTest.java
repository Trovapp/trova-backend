package com.trova.backend.limits;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.OptionalDouble;

import static org.assertj.core.api.Assertions.assertThat;

/** 남은 메모리·압박 읽기(T83): cgroup 상한이 있으면 상한 − 사용 + inactive_file, 없으면 /proc/meminfo MemAvailable. */
class CgroupHostResourcesTest {

    @TempDir
    Path dir;

    private Path cgroup() throws IOException {
        return Files.createDirectories(dir.resolve("cgroup"));
    }

    private Path proc() throws IOException {
        return Files.createDirectories(dir.resolve("proc"));
    }

    private void write(Path base, String name, String text) throws IOException {
        Path file = base.resolve(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
    }

    @Test
    void cgroup_상한이_있으면_상한에서_사용을_빼고_비울_수_있는_파일_캐시를_더한다() throws IOException {
        Path cgroup = cgroup();
        write(cgroup, "memory.max", "801112064\n");          // 764MiB
        write(cgroup, "memory.current", "629145600\n");      // 600MiB
        write(cgroup, "memory.stat", "anon 500\nfile 100\ninactive_file 10485760\nactive_file 5\n");  // 10MiB
        write(cgroup, "memory.pressure", "some avg10=0.50 avg60=0.10 avg300=0.00 total=1\nfull avg10=0.00 avg60=0.00 avg300=0.00 total=0\n");
        write(cgroup, "cpu.pressure", "some avg10=42.00 avg60=30.00 avg300=1.00 total=9\n");
        write(proc(), "meminfo", "MemTotal: 1000 kB\nMemAvailable: 1 kB\n");
        write(proc(), "pressure/memory", "some avg10=9.00 avg60=0 avg300=0 total=0\n");

        CgroupHostResources host = new CgroupHostResources(cgroup, proc());

        assertThat(host.availableMemoryBytes()).hasValue((764 - 600 + 10) * 1024.0 * 1024.0);
        assertThat(host.memoryPressureSomeAvg10()).as("상한이 걸린 cgroup의 압박을 본다").hasValue(0.5);
        assertThat(host.cpuPressureSomeAvg10()).hasValue(42.0);
    }

    @Test
    void cgroup_상한이_max거나_없으면_proc의_MemAvailable과_압박을_본다() throws IOException {
        Path cgroup = cgroup();
        write(cgroup, "memory.max", "max\n");
        write(cgroup, "memory.current", "629145600\n");
        write(proc(), "meminfo", "MemTotal:  978944 kB\nMemFree:  1000 kB\nMemAvailable:  262144 kB\n");
        write(proc(), "pressure/memory", "some avg10=0.25 avg60=0 avg300=0 total=0\nfull avg10=0.00 avg60=0 avg300=0 total=0\n");
        write(proc(), "pressure/cpu", "some avg10=12.50 avg60=0 avg300=0 total=0\n");

        CgroupHostResources host = new CgroupHostResources(cgroup, proc());

        assertThat(host.availableMemoryBytes()).hasValue(256 * 1024.0 * 1024.0);
        assertThat(host.memoryPressureSomeAvg10()).hasValue(0.25);
        assertThat(host.cpuPressureSomeAvg10()).hasValue(12.5);

        CgroupHostResources noCgroup = new CgroupHostResources(dir.resolve("none"), proc());
        assertThat(noCgroup.availableMemoryBytes()).hasValue(256 * 1024.0 * 1024.0);
    }

    @Test
    void 아무것도_못_읽으면_비어_있고_예외를_던지지_않는다() throws IOException {
        Path cgroup = cgroup();
        write(cgroup, "memory.max", "not-a-number\n");
        CgroupHostResources host = new CgroupHostResources(cgroup, dir.resolve("missing-proc"));

        assertThat(host.availableMemoryBytes()).isEqualTo(OptionalDouble.empty());
        assertThat(host.memoryPressureSomeAvg10()).isEqualTo(OptionalDouble.empty());
        assertThat(host.cpuPressureSomeAvg10()).isEqualTo(OptionalDouble.empty());
    }

    @Test
    void 힙_여유는_파일과_상관없이_지금_JVM에서_읽는다() {
        CgroupHostResources host = new CgroupHostResources(dir.resolve("none"), dir.resolve("none"));

        assertThat(host.heapFreeBytes()).isPresent();
        assertThat(host.heapFreeBytes().getAsDouble()).isGreaterThanOrEqualTo(0);
    }
}
