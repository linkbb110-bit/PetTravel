package com.nfu.pettravel.ai.knowledge.managed;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.jar.JarFile;

/** PDF 解析放在内存受限的子 JVM 内，超出时限时终止进程，隔离 Web 服务及任务调度线程。 */
public final class IsolatedPdfText {
    private static final int TIMEOUT_SECONDS = 12;
    private static final int OUTPUT_LIMIT = 4 * KnowledgeFileParser.MAX_TEXT;
    private static final String BOOT_LAUNCHER = "org.springframework.boot.loader.launch.JarLauncher";

    private IsolatedPdfText() { }

    static String extract(byte[] bytes) throws IOException {
        ProcessBuilder launch = new ProcessBuilder(command()).redirectError(ProcessBuilder.Redirect.DISCARD);
        // 解析进程仅通过管道接收文件，移除数据库、模型、对象存储等运行凭据。
        launch.environment().keySet().removeIf(name ->
                !Set.of("SYSTEMROOT", "TEMP", "TMP").contains(name.toUpperCase(Locale.ROOT)));
        Process process = launch.start();
        var pipes = Executors.newFixedThreadPool(2, action -> {
            Thread thread = new Thread(action, "knowledge-pdf-pipe");
            thread.setDaemon(true);
            return thread;
        });
        try {
            var input = pipes.submit(() -> {
                try (var stream = process.getOutputStream()) { stream.write(bytes); }
                return null;
            });
            var output = pipes.submit(() -> {
                try (var stream = process.getInputStream()) { return stream.readNBytes(OUTPUT_LIMIT + 1); }
            });
            if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS) || process.exitValue() != 0) {
                throw new IOException("PDF parser exceeded its budget or rejected the file");
            }
            input.get(1, TimeUnit.SECONDS);
            byte[] text = output.get(1, TimeUnit.SECONDS);
            if (text.length > OUTPUT_LIMIT) throw new IOException("PDF parser output too large");
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(text)).toString();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("PDF parser interrupted", interrupted);
        } catch (ExecutionException | TimeoutException transport) {
            throw new IOException("PDF parser pipe failed", transport);
        } finally {
            if (process.isAlive()) process.destroyForcibly();
            pipes.shutdownNow();
        }
    }

    private static List<String> command() throws IOException {
        boolean windows = System.getProperty("os.name").toLowerCase(Locale.ROOT).startsWith("windows");
        String java = Path.of(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java").toString();
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        List<String> command = new ArrayList<>(List.of(java, "-Xms16m", "-Xmx96m", "-Xss512k", "-Djava.awt.headless=true"));
        if (isExecutableBootJar(classpath)) {
            command.add("-Dloader.main=" + IsolatedPdfText.class.getName());
            command.addAll(List.of("-cp", classpath, "org.springframework.boot.loader.launch.PropertiesLauncher"));
        } else {
            command.addAll(List.of("-cp", classpath, IsolatedPdfText.class.getName()));
        }
        return command;
    }

    private static boolean isExecutableBootJar(String classpath) throws IOException {
        if (classpath.contains(java.io.File.pathSeparator) || !classpath.endsWith(".jar")) return false;
        try (var jar = new JarFile(classpath)) {
            var manifest = jar.getManifest();
            return manifest != null && BOOT_LAUNCHER.equals(manifest.getMainAttributes().getValue("Main-Class"));
        }
    }

    public static void main(String[] args) throws IOException {
        PrintStream response = System.out;
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        byte[] data = System.in.readNBytes(KnowledgeFileParser.MAX_BYTES + 1);
        if (data.length == 0 || data.length > KnowledgeFileParser.MAX_BYTES) throw new IOException("Invalid PDF input size");
        String text = KnowledgeFileParser.pdf(data);
        response.write(text.getBytes(StandardCharsets.UTF_8));
        response.flush();
    }
}
