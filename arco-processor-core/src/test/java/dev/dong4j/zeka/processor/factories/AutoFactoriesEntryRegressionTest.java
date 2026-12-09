package dev.dong4j.zeka.processor.factories;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import javax.tools.ToolProvider;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 从空的编译输出检查 Boot 3 的登记文件，避免已有资源掩盖处理器漏登记。 */
class AutoFactoriesEntryRegressionTest {
    @TempDir
    Path directory;

    /** 让 javac 通过服务文件发现处理器；被忽略的配置也参与同一次真实编译。 */
    @Test
    void registersConfigurationAndHonorsAutoIgnore() throws Exception {
        Path source = directory.resolve("Configurations.java");
        Path classes = Files.createDirectory(directory.resolve("classes"));
        Files.writeString(source, """
            package example.fixture;
            import org.springframework.boot.autoconfigure.AutoConfiguration;
            import dev.dong4j.zeka.processor.annotation.AutoIgnore;

            @AutoConfiguration class IncludedConfiguration {}
            @AutoIgnore @AutoConfiguration class IgnoredConfiguration {}
            """);
        ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
        int result = ToolProvider.getSystemJavaCompiler().run(null, diagnostics, diagnostics,
            "--release", "17", "-classpath", System.getProperty("java.class.path"),
            "-d", classes.toString(), source.toString());
        assertEquals(0, result, () -> diagnostics.toString(StandardCharsets.UTF_8));
        Path imports = classes.resolve("META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports");
        assertEquals(List.of("example.fixture.IncludedConfiguration"), Files.readAllLines(imports));
    }
}
