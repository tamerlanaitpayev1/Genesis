import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import javax.tools.FileObject;
import javax.tools.ForwardingJavaFileManager;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;

/**
 * Offline JDK 21 compiler for an explicitly indexed, already readable classpath.
 * Usage: LocalJavaCompiler classes.tsv sources.txt empty-output-directory
 * The Python caller resolves and checks workspace containment before indexing files.
 * This adapter changes no permissions, never scans dependency directories, delegates
 * platform/JRT classes to javac, and does not replace the runtime or test framework.
 */
public final class LocalJavaCompiler {
    private static final int MAX_ENTRIES = 50_000;
    private static final int MAX_CLASS_BYTES = 16 * 1024 * 1024;

    private LocalJavaCompiler() { }

    public static void main(String[] args) throws Exception {
        if (args.length != 3) throw new IllegalArgumentException("Expected classes.tsv sources.txt empty-output-directory");
        if (Runtime.version().feature() != 21) throw new IllegalStateException("JDK 21 is required");
        Path root = Path.of("").toAbsolutePath().normalize();
        Path index = within(root, args[0]);
        Path sourceList = within(root, args[1]);
        Path output = within(root, args[2]);
        Files.createDirectories(output);
        try (var existing = Files.list(output)) {
            if (existing.findAny().isPresent()) throw new IOException("Output directory must be empty: " + output);
        }

        Map<String, BinaryFile> classes = new LinkedHashMap<>();
        List<String> entries = Files.readAllLines(index, StandardCharsets.UTF_8);
        if (entries.size() > MAX_ENTRIES) throw new IOException("Too many dependency class entries");
        for (String line : entries) {
            if (line.isBlank()) continue;
            String[] fields = line.split("\t", -1);
            if (fields.length != 2 || !validBinaryName(fields[0])) throw new IOException("Invalid dependency index entry");
            Path path = within(root, fields[1]);
            if (!path.toString().endsWith(".class")) throw new IOException("Expected a class file: " + path);
            if (classes.putIfAbsent(fields[0], new BinaryFile(fields[0], path)) != null)
                throw new IOException("Duplicate binary name: " + fields[0]);
        }
        List<String> names = Files.readAllLines(sourceList, StandardCharsets.UTF_8);
        if (names.isEmpty() || names.size() > MAX_ENTRIES) throw new IOException("Invalid source list size");
        Map<Path, JavaFileObject> sources = new LinkedHashMap<>();
        for (String name : names) {
            if (name.isBlank()) throw new IOException("Empty source path");
            Path path = within(root, name);
            if (!path.toString().endsWith(".java")) throw new IOException("Expected Java source: " + path);
            if (sources.putIfAbsent(path, new SourceFile(path)) != null) throw new IOException("Duplicate source: " + path);
        }

        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) throw new IllegalStateException("A full JDK is required");
        try (StandardJavaFileManager standard = compiler.getStandardFileManager(null, Locale.ROOT, StandardCharsets.UTF_8)) {
            var manager = new IndexedManager(standard, classes, output);
            boolean success = compiler.getTask(new PrintWriter(System.out, true), manager, null,
                    List.of("-source", "21", "-target", "21", "-proc:none", "-implicit:none", "-encoding", "UTF-8"),
                    null, sources.values()).call();
            System.out.println("Explicit local compiler: sources=" + sources.size() + ", indexed classes="
                    + classes.size() + ", success=" + success);
            if (!success) System.exit(1);
        }
    }

    private static Path within(Path root, String value) throws IOException {
        Path path = root.resolve(value).toAbsolutePath().normalize();
        if (!path.startsWith(root) || path.equals(root)) throw new IOException("Path is outside the workspace: " + value);
        return path;
    }

    private static boolean validBinaryName(String name) {
        return name.matches("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)*(\\.package-info)?")
                || name.equals("package-info");
    }

    private static final class SourceFile extends SimpleJavaFileObject {
        private final Path path;
        SourceFile(Path path) { super(path.toUri(), Kind.SOURCE); this.path = path; }
        @Override public CharSequence getCharContent(boolean ignoreEncodingErrors) throws IOException {
            return Files.readString(path, StandardCharsets.UTF_8);
        }
    }

    private static final class BinaryFile extends SimpleJavaFileObject {
        private final String name;
        private final Path path;
        BinaryFile(String name, Path path) {
            super(URI.create("memory:///" + name.replace('.', '/') + ".class"), Kind.CLASS);
            this.name = name; this.path = path;
        }
        @Override public InputStream openInputStream() throws IOException {
            try (InputStream input = Files.newInputStream(path)) {
                byte[] bytes = input.readNBytes(MAX_CLASS_BYTES + 1);
                if (bytes.length > MAX_CLASS_BYTES) throw new IOException("Oversized class file: " + path);
                return new ByteArrayInputStream(bytes);
            }
        }
    }

    private static final class IndexedManager extends ForwardingJavaFileManager<StandardJavaFileManager> {
        private final Map<String, BinaryFile> classes;
        private final Path output;
        IndexedManager(StandardJavaFileManager standard, Map<String, BinaryFile> classes, Path output) {
            super(standard); this.classes = classes; this.output = output;
        }
        @Override public Iterable<JavaFileObject> list(Location location, String packageName,
                Set<JavaFileObject.Kind> kinds, boolean recurse) throws IOException {
            if (location != StandardLocation.CLASS_PATH) return super.list(location, packageName, kinds, recurse);
            if (!kinds.contains(JavaFileObject.Kind.CLASS)) return List.of();
            return classes.values().stream().filter(file -> {
                int dot = file.name.lastIndexOf('.');
                String pkg = dot < 0 ? "" : file.name.substring(0, dot);
                return pkg.equals(packageName) || (recurse && (packageName.isEmpty() || pkg.startsWith(packageName + ".")));
            }).map(file -> (JavaFileObject) file).toList();
        }
        @Override public String inferBinaryName(Location location, JavaFileObject file) {
            return file instanceof BinaryFile binary ? binary.name : super.inferBinaryName(location, file);
        }
        @Override public JavaFileObject getJavaFileForInput(Location location, String name, JavaFileObject.Kind kind) throws IOException {
            if (location == StandardLocation.CLASS_PATH) return kind == JavaFileObject.Kind.CLASS ? classes.get(name) : null;
            return super.getJavaFileForInput(location, name, kind);
        }
        @Override public JavaFileObject getJavaFileForOutput(Location location, String name, JavaFileObject.Kind kind,
                FileObject sibling) throws IOException {
            if (location != StandardLocation.CLASS_OUTPUT || kind != JavaFileObject.Kind.CLASS || !validBinaryName(name))
                throw new IOException("Only normal class output is permitted: " + location + " / " + name);
            Path target = output.resolve(name.replace('.', '/') + kind.extension).normalize();
            if (!target.startsWith(output)) throw new IOException("Output escaped its directory");
            Files.createDirectories(target.getParent());
            return new SimpleJavaFileObject(target.toUri(), kind) {
                @Override public OutputStream openOutputStream() throws IOException {
                    return Files.newOutputStream(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
                }
            };
        }
    }
}
