package top.spco.kiko;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;

/** 每个测试进程只负责自己新建的目录，关闭时不跟随符号链接。 */
public final class TestWorkspace implements AutoCloseable {
    private final Path root;

    public TestWorkspace(String suite) throws IOException {
        root = Files.createTempDirectory("kiko-" + suite + "-").toRealPath();
    }

    public Path root() {
        return root;
    }

    @Override public void close() throws IOException {
        try (var paths = Files.walk(root)) {
            for (var path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }
}
