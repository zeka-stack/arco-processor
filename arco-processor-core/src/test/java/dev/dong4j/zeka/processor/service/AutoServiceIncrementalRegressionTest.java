package dev.dong4j.zeka.processor.service;

import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** SPI 处理器回归：通过真实 javac 的两次编译和 ServiceLoader 验证增量产物。 */
class AutoServiceIncrementalRegressionTest {
    /** 编译器只读写用例临时目录，不触碰开发者的 classes 或 Maven 本地仓库。 */
    @TempDir
    Path directory;

    /** 两个方向都验证，不能让接口遍历顺序掩盖某个未变化接口提前结束处理的问题。 */
    @ParameterizedTest
    @ValueSource(strings = {"Alpha", "Beta"})
    void unchangedInterfaceDoesNotPreventAnotherInterfaceFromAddingProvider(String unchanged) throws Exception {
        compile(Map.of("Alpha", contract("Alpha"), "Beta", contract("Beta"),
            "AlphaProvider", provider("AlphaProvider", "Alpha"), "BetaProvider", provider("BetaProvider", "Beta")));
        String changed = "Alpha".equals(unchanged) ? "Beta" : "Alpha";
        compile(Map.of(unchanged + "Provider", provider(unchanged + "Provider", unchanged),
            changed + "ExtraProvider", provider(changed + "ExtraProvider", changed)));

        assertEquals(List.of("spi.incremental." + unchanged + "Provider"), entries(unchanged));
        assertEquals(List.of("spi.incremental." + changed + "ExtraProvider", "spi.incremental." + changed + "Provider"),
            entries(changed));
        assertLoadedProviders(unchanged, List.of(unchanged + "Provider"));
        assertLoadedProviders(changed, List.of(changed + "ExtraProvider", changed + "Provider"));
    }

    /** 一个业务实现可以注册到多个接口；重复编译不能重复写入条目。 */
    @Test
    void providerCanImplementMultipleInterfacesAcrossRepeatedCompilations() throws Exception {
        String shared = "package spi.incremental; "
            + "@dev.dong4j.zeka.processor.annotation.AutoService({Alpha.class, Beta.class}) "
            + "public class SharedProvider implements Alpha, Beta { public String id() { return \"shared\"; } }";
        compile(Map.of("Alpha", contract("Alpha"), "Beta", contract("Beta"), "SharedProvider", shared));
        compile(Map.of("SharedProvider", shared));
        for (String contract : List.of("Alpha", "Beta")) {
            assertEquals(List.of("spi.incremental.SharedProvider"), entries(contract));
            assertLoadedProviders(contract, List.of("shared"));
        }
    }

    /** 手工提供的服务实现必须与新增注解实现合并，文件保持稳定排序和去重。 */
    @Test
    void manualResourceAndExistingProvidersArePreserved() throws Exception {
        compile(Map.of("Alpha", contract("Alpha"), "AlphaProvider", provider("AlphaProvider", "Alpha"),
            "ManualProvider", "package spi.incremental; public class ManualProvider implements Alpha { "
                + "public String id() { return \"manual\"; } }"));
        Path manual = directory.resolve("generated/META-INF/services/spi.incremental.Alpha");
        Files.createDirectories(manual.getParent());
        Files.writeString(manual, "spi.incremental.ManualProvider\nspi.incremental.AlphaProvider\n", StandardCharsets.UTF_8);
        compile(Map.of("AlphaExtraProvider", provider("AlphaExtraProvider", "Alpha")));
        assertEquals(List.of("spi.incremental.AlphaExtraProvider", "spi.incremental.AlphaProvider",
            "spi.incremental.ManualProvider"), entries("Alpha"));
        assertLoadedProviders("Alpha", List.of("AlphaExtraProvider", "AlphaProvider", "manual"));
    }

    /** 用公开服务接口准备最小业务扩展，不依赖处理器内部状态或反射修改。 */
    private static String contract(String name) {
        return "package spi.incremental; public interface " + name + " { String id(); }";
    }

    /** 保留业务使用的原始 AutoService 注解，实际触发生产处理器。 */
    private static String provider(String name, String contract) {
        return "package spi.incremental; @dev.dong4j.zeka.processor.annotation.AutoService(" + contract + ".class) "
            + "public class " + name + " implements " + contract + " { public String id() { return \"" + name + "\"; } }";
    }

    /** 每次新建处理器模拟独立增量编译，class output 同时加入类路径以保留上次产物。 */
    private void compile(Map<String, String> sources) throws Exception {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "Regression requires the project's JDK, not a JRE");
        Path sourceDirectory = Files.createDirectories(directory.resolve("sources/spi/incremental"));
        Path classes = Files.createDirectories(directory.resolve("classes"));
        Path generated = Files.createDirectories(directory.resolve("generated"));
        List<File> files = new ArrayList<>();
        for (Map.Entry<String, String> source : sources.entrySet()) {
            Path file = sourceDirectory.resolve(source.getKey() + ".java");
            Files.writeString(file, source.getValue(), StandardCharsets.UTF_8);
            files.add(file.toFile());
        }
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try (var manager = compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8)) {
            var task = compiler.getTask(null, manager, diagnostics,
                List.of("--release", "17", "-classpath", System.getProperty("java.class.path") + File.pathSeparator + classes,
                    "-d", classes.toString(), "-s", generated.toString()), null, manager.getJavaFileObjectsFromFiles(files));
            task.setProcessors(List.of(new AutoServiceProcessor()));
            assertTrue(task.call(), () -> diagnostics.getDiagnostics().toString());
        }
    }

    /** 文件内容是处理器的交付契约，既要包含新增项，也要保留上次实现且去重排序。 */
    private List<String> entries(String contract) throws Exception {
        return Files.readAllLines(directory.resolve("classes/META-INF/services/spi.incremental." + contract), StandardCharsets.UTF_8);
    }

    /** 从相同产物加载并调用真实实现，避免只有文本正确但运行时扩展仍不可用。 */
    @SuppressWarnings({"rawtypes", "unchecked"})
    private void assertLoadedProviders(String contract, List<String> expected) throws Exception {
        try (URLClassLoader loader = new URLClassLoader(new URL[]{directory.resolve("classes").toUri().toURL()}, getClass().getClassLoader())) {
            Class type = loader.loadClass("spi.incremental." + contract);
            List<String> ids = new ArrayList<>();
            for (Object provider : ServiceLoader.load(type, loader)) {
                ids.add((String) type.getMethod("id").invoke(provider));
            }
            assertEquals(expected, ids);
        }
    }
}
