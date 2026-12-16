package top.spco.kiko;

import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.Util;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

/** JUnit 与命令行共用同一份用例，按原顺序运行并独立报告失败项。 */
final class KikoChecksTest {
    @TempDir static Path directory;

    @BeforeAll static void startMinecraft() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @TestFactory List<DynamicTest> checks() {
        return KikoChecks.suites(directory).stream()
            .map(s -> DynamicTest.dynamicTest(s.name(), s.check()::run))
            .toList();
    }

    @AfterAll static void shutdownMinecraft() {
        Util.shutdownExecutors();
    }
}
