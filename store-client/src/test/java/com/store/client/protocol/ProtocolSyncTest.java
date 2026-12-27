package com.store.client.protocol;

import com.store.client.ClientMain;
import com.store.client.dto.Dtos;
import com.store.client.peer.PeerChat;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import javax.lang.model.element.Modifier;
import javax.tools.JavaCompiler;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.lang.reflect.RecordComponent;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The two projects share no code, only the JSON protocol, so every message type exists twice. This test reads the
 * server's source files and fails when a message, field or constant was changed in one project only.
 */
class ProtocolSyncTest {

    private static final Path SERVER_SOURCES = Path.of("store-server/src/main/java/com/store/server");

    /** Every class, record and enum of the server; nested ones as {@code Outer.Inner}. */
    private static final Map<String, ClassTree> SERVER_TYPES = new HashMap<>();
    /** The records declared in the server's Dtos class. */
    private static final Set<String> SERVER_DTOS = new TreeSet<>();

    @BeforeAll
    static void readServerSources() throws IOException {
        Path sources = Stream.of(Path.of("..").resolve(SERVER_SOURCES), SERVER_SOURCES)
                .filter(Files::isDirectory).findFirst()
                .orElseThrow(() -> new AssertionError("The server project must be checked out next to the client: "
                        + Path.of("..").resolve(SERVER_SOURCES).toAbsolutePath().normalize()));
        List<Path> files;
        try (Stream<Path> tree = Files.walk(sources)) {
            files = tree.filter(p -> p.toString().endsWith(".java")).toList();
        }
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "The tests need a JDK, not only a JRE");
        try (StandardJavaFileManager manager = compiler.getStandardFileManager(null, null, null)) {
            JavacTask task = (JavacTask) compiler.getTask(null, manager, null, List.of("-proc:none"), null,
                    manager.getJavaFileObjectsFromPaths(files));
            for (CompilationUnitTree unit : task.parse()) {
                unit.getTypeDecls().stream().filter(ClassTree.class::isInstance)
                        .forEach(t -> register("", (ClassTree) t));
            }
        }
        nestedTypes(serverType("Dtos")).forEach(t -> SERVER_DTOS.add(t.getSimpleName().toString()));
    }

    @TestFactory
    Stream<DynamicTest> everyClientEnumHasTheServerConstants() throws IOException {
        List<Class<?>> enums = new ArrayList<>(List.of(Dtos.ChatRequestResult.Status.class));
        try (Stream<Path> files = Files.list(clientDtoSources())) {
            files.map(p -> p.getFileName().toString().replace(".java", ""))
                    .filter(name -> !name.equals("Dtos"))
                    .forEach(name -> enums.add(clientClass(name)));
        }
        assertTrue(enums.size() > 10, "found only " + enums);
        return enums.stream().map(e -> DynamicTest.dynamicTest(nameOf(e), () -> assertEquals(
                enumConstants(serverType(nameOf(e))),
                Arrays.stream(e.getEnumConstants()).map(c -> ((Enum<?>) c).name())
                        .collect(Collectors.toCollection(TreeSet::new)),
                "server (expected) and client constants of " + nameOf(e))));
    }

    @TestFactory
    Stream<DynamicTest> everyClientRecordHasTheServerFields() {
        List<Class<?>> records = clientRecords();
        assertTrue(records.size() > 40, "found only " + records);
        return records.stream().map(r -> DynamicTest.dynamicTest(nameOf(r), () -> assertEquals(
                serverFields(nameOf(r)), clientFields(r),
                "server (expected) and client fields of " + nameOf(r))));
    }

    @Test
    void everyServerMessageExistsInTheClient() {
        Set<String> missing = new TreeSet<>(SERVER_DTOS);
        clientRecords().forEach(r -> missing.remove(r.getSimpleName()));
        assertTrue(SERVER_DTOS.size() > 30, "found only " + SERVER_DTOS);
        assertEquals(Set.of(), missing, "records in the server's Dtos that the client does not have");
    }

    @Test
    void theMessageEnvelopeIsTheOneTheClientReadsAndWrites() {
        assertEquals(Set.of("kind", "requestId", "type", "payload"), serverFields("Request").keySet());
        assertEquals(Set.of("kind", "requestId", "status", "payload", "error"), serverFields("Response").keySet());
        assertEquals(Set.of("kind", "event", "payload", "timestamp"), serverFields("ServerEvent").keySet());
    }

    @Test
    void sharedLimitsAndDefaultsAreEqual() {
        assertEquals(serverConstant("ServerMain", "DEFAULT_PORT"), ClientMain.DEFAULT_PORT);
        assertEquals(serverConstant("ChatSession", "MAX_MESSAGE_LENGTH"), PeerChat.MAX_MESSAGE_LENGTH,
                "a longer message could be sent but not saved in a transcript");
    }

    // ------------------------------------------------------------------ server side

    private static void register(String prefix, ClassTree type) {
        String name = prefix + type.getSimpleName();
        assertNull(SERVER_TYPES.put(name, type), "two server types are called " + name);
        nestedTypes(type).forEach(t -> register(name + ".", t));
    }

    private static Stream<ClassTree> nestedTypes(ClassTree type) {
        return type.getMembers().stream().filter(ClassTree.class::isInstance).map(ClassTree.class::cast);
    }

    private static ClassTree serverType(String name) {
        if (SERVER_TYPES.containsKey(name)) {
            return SERVER_TYPES.get(name);
        }
        List<String> matches = SERVER_TYPES.keySet().stream().filter(k -> k.endsWith("." + name)).toList();
        assertEquals(1, matches.size(), "server types called " + name + ": " + matches);
        return SERVER_TYPES.get(matches.get(0));
    }

    private static Stream<VariableTree> variables(ClassTree type) {
        return type.getMembers().stream().filter(VariableTree.class::isInstance).map(VariableTree.class::cast);
    }

    private static Set<String> enumConstants(ClassTree type) {
        assertEquals(Tree.Kind.ENUM, type.getKind());
        return variables(type).filter(v -> v.getType().toString().equals(type.getSimpleName().toString()))
                .map(v -> v.getName().toString()).collect(Collectors.toCollection(TreeSet::new));
    }

    /** Field name to type name, for a record or a class that is sent as JSON. */
    private static Map<String, String> serverFields(String typeName) {
        Map<String, String> fields = new TreeMap<>();
        variables(serverType(typeName))
                .filter(v -> !v.getModifiers().getFlags().contains(Modifier.STATIC))
                .forEach(v -> fields.put(v.getName().toString(), simpleName(v.getType().toString())));
        if (typeName.equals("Customer")) {
            fields.put("type", "CustomerType");   // both are added by the server's CustomerJsonAdapter
            fields.put("track", "String");
        }
        return fields;
    }

    private static Object serverConstant(String typeName, String constant) {
        return variables(serverType(typeName)).filter(v -> v.getName().contentEquals(constant)).findFirst()
                .map(v -> ((LiteralTree) v.getInitializer()).getValue())
                .orElseThrow(() -> new AssertionError(typeName + " has no constant " + constant));
    }

    // ------------------------------------------------------------------ client side

    private static List<Class<?>> clientRecords() {
        List<Class<?>> records = new ArrayList<>();
        for (Class<?> type : Dtos.class.getDeclaredClasses()) {
            records.add(type);
            Arrays.stream(type.getDeclaredClasses()).filter(Class::isRecord).forEach(records::add);
        }
        return records;
    }

    private static Map<String, String> clientFields(Class<?> type) {
        Map<String, String> fields = new TreeMap<>();
        for (RecordComponent c : type.getRecordComponents()) {
            fields.put(c.getName(), simpleName(c.getGenericType().getTypeName()));
        }
        return fields;
    }

    private static Path clientDtoSources() {
        Path sources = Path.of("src/main/java/com/store/client/dto");
        return Files.isDirectory(sources) ? sources : Path.of("store-client").resolve(sources);
    }

    private static Class<?> clientClass(String simpleName) {
        try {
            return Class.forName(Dtos.class.getPackageName() + "." + simpleName);
        } catch (ClassNotFoundException e) {
            throw new AssertionError(e);
        }
    }

    /** {@code ChatPeer}, or {@code SalesReport.Row} for a type nested in a message. */
    private static String nameOf(Class<?> type) {
        Class<?> outer = type.getDeclaringClass();
        return (outer == null || outer == Dtos.class ? "" : outer.getSimpleName() + ".") + type.getSimpleName();
    }

    /** {@code java.util.List<com.store.client.dto.Dtos$ChatPeer>} becomes {@code List<ChatPeer>}. */
    private static String simpleName(String type) {
        return type.replaceAll("(?:\\w+[.$])+", "");
    }
}
