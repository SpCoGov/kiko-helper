package top.spco.kiko.config;

import com.electronwill.nightconfig.core.CommentedConfig;
import com.electronwill.nightconfig.core.UnmodifiableConfig;
import com.electronwill.nightconfig.core.io.ParsingException;
import com.electronwill.nightconfig.toml.TomlParser;
import com.electronwill.nightconfig.toml.TomlWriter;
import java.io.IOException;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * TOML 配置文件解析（自动剥离 UTF-8 BOM 并屏蔽解析异常中的敏感凭据原文）与安全写入辅助类。
 */
public final class KikoToml {
    private KikoToml() {}

    public static CommentedConfig read(Path file) throws IOException {
        return parse(file, Files.readString(file));
    }

    public static CommentedConfig parse(Path file, String contents) throws IOException {
        try {
            return new TomlParser().parse(contents.startsWith("\uFEFF") ? contents.substring(1) : contents);
        } catch (ParsingException _) {
            // 解析异常原始消息可能回显行内 API 密钥，此处仅提示文件路径。
            throw new IOException("TOML 格式无效，请检查 " + file);
        }
    }

    public static String format(UnmodifiableConfig values) {
        var output = new StringWriter();
        var writer = new TomlWriter();
        writer.setWriteTableInlinePredicate(table -> false);
        writer.write(values, output);
        return output.toString();
    }

    public static void writeNew(Path file, String contents) throws IOException {
        Path directory = Files.createDirectories(file.toAbsolutePath().getParent());
        Path temporary = Files.createTempFile(directory, ".kiko-", ".tmp");
        try {
            Files.writeString(temporary, contents);
            Files.move(temporary, file);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}
