import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.SimpleRemapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.zip.ZipEntry;

public final class SyncReplacements {
    private static final Map<String, String> DOOR_REMAP = Map.ofEntries(
            Map.entry("net/minecraft/world/level/block/DoubleDoorBlock", "com/shioh/sengoku/block/connectorfix/DoubleDoorBlock"),
            Map.entry("net/minecraft/world/level/block/DoubleDoorBlock$1", "com/shioh/sengoku/block/connectorfix/DoubleDoorBlock$1"),
            Map.entry("net/minecraft/world/level/block/TripleDoorBlock", "com/shioh/sengoku/block/connectorfix/TripleDoorBlock"),
            Map.entry("net/minecraft/world/level/block/TripleDoorBlock$1", "com/shioh/sengoku/block/connectorfix/TripleDoorBlock$1"),
            Map.entry("net/minecraft/world/level/block/TripleDoorBlock$Part", "com/shioh/sengoku/block/connectorfix/TripleDoorBlock$Part")
    );

    private static final Set<String> DOOR_REFERENCE_TARGETS = Set.of(
            "com/shioh/sengoku/block/ShojiDoubleDoorBlock",
            "com/shioh/sengoku/block/ShojiTripleDoorBlock",
            "com/shioh/sengoku/block/ShojiTripleDoorBlock$1",
            "com/shioh/sengoku/mixin/DoorBlockMixin",
            "com/shioh/sengoku/mixin/DoorInteractGoalMixin",
            "com/shioh/sengoku/mixin/InteractWithDoorMixin",
            "com/shioh/sengoku/mixin/WalkNodeEvaluatorMixin",
            "com/shioh/sengoku/mixin/FlowingFluidMixin"
    );

    public static void main(String[] args) throws IOException {
        if (args.length != 1) {
            throw new IllegalArgumentException("Usage: SyncReplacements <attempt4Root>");
        }

        Path attempt4Root = Path.of(args[0]);
        Path mainClasses = attempt4Root.resolve("build/classes/java/main");
        Path clientClasses = attempt4Root.resolve("build/classes/java/client");
        Path patchRoot = Path.of(System.getProperty("user.dir"));
        Path resourcesRoot = patchRoot.resolve("src/main/resources/sengoku_patch");
        Path targetsFile = resourcesRoot.resolve("targets.txt");
        Path replacementsRoot = resourcesRoot.resolve("replacements");
        Path gameLayerJar = resourcesRoot.resolve("game_layer_classes.jar");

        List<String> targets = readTargets(targetsFile);
        Map<String, byte[]> connectorfixForGameLayer = new LinkedHashMap<>();
        int synced = 0;

        for (String target : targets) {
            String sourceInternal = DOOR_REMAP.containsValue(target)
                    ? DOOR_REMAP.entrySet().stream().filter(e -> e.getValue().equals(target)).map(Map.Entry::getKey).findFirst().orElseThrow()
                    : target;
            Path sourceFile = findSource(mainClasses, clientClasses, sourceInternal);
            if (sourceFile == null) {
                throw new IllegalStateException("Missing source class for target " + target + " (looked for " + sourceInternal + ")");
            }

            byte[] input = Files.readAllBytes(sourceFile);
            byte[] output;
            if (DOOR_REMAP.containsValue(target) || DOOR_REFERENCE_TARGETS.contains(target)) {
                output = remap(input, DOOR_REMAP);
            } else {
                output = input;
            }

            String actualInternal = readInternalName(output);
            if (!target.equals(actualInternal)) {
                throw new IllegalStateException("Internal name mismatch for " + target + ": got " + actualInternal);
            }

            Path dest = replacementsRoot.resolve(target + ".class");
            Files.createDirectories(dest.getParent());
            Files.write(dest, output);
            synced++;

            if (DOOR_REMAP.containsValue(target)) {
                connectorfixForGameLayer.put(target, output);
            }
        }

        writeGameLayerJar(gameLayerJar, connectorfixForGameLayer);

        Set<String> targetSet = new LinkedHashSet<>(targets);
        try (var stream = Files.walk(replacementsRoot)) {
            stream.filter(Files::isRegularFile)
                    .filter(path -> path.toString().endsWith(".class"))
                    .forEach(path -> {
                        String rel = replacementsRoot.relativize(path).toString().replace('\\', '/');
                        String internal = rel.substring(0, rel.length() - ".class".length());
                        if (!targetSet.contains(internal)) {
                            try {
                                Files.delete(path);
                                System.out.println("syncReplacements: removed orphan " + internal);
                            } catch (IOException e) {
                                throw new UncheckedIOException(e);
                            }
                        }
                    });
        }

        System.out.println("syncReplacements: synced " + synced + " classes from " + attempt4Root);
        System.out.println("syncReplacements: rebuilt " + gameLayerJar.getFileName() + " with " + connectorfixForGameLayer.size() + " connectorfix classes");
    }

    private static List<String> readTargets(Path targetsFile) throws IOException {
        Set<String> targets = new LinkedHashSet<>();
        for (String raw : Files.readAllLines(targetsFile, StandardCharsets.UTF_8)) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            if (line.startsWith("\uFEFF")) {
                line = line.substring(1);
            }
            targets.add(line);
        }
        return new ArrayList<>(targets);
    }

    private static Path findSource(Path mainClasses, Path clientClasses, String internalName) {
        Path main = mainClasses.resolve(internalName + ".class");
        if (Files.isRegularFile(main)) {
            return main;
        }
        Path client = clientClasses.resolve(internalName + ".class");
        if (Files.isRegularFile(client)) {
            return client;
        }
        return null;
    }

    private static byte[] remap(byte[] input, Map<String, String> mapping) {
        ClassReader reader = new ClassReader(input);
        ClassWriter writer = new ClassWriter(0);
        ClassRemapper remapper = new ClassRemapper(writer, new SimpleRemapper(mapping));
        reader.accept(remapper, 0);
        return writer.toByteArray();
    }

    private static String readInternalName(byte[] classBytes) {
        if (classBytes.length < 10) {
            return null;
        }
        int offset = 8;
        int cpCount = ((classBytes[offset] & 0xFF) << 8) | (classBytes[offset + 1] & 0xFF);
        offset += 2;
        Object[] cp = new Object[cpCount];
        int index = 1;
        while (index < cpCount) {
            int tag = classBytes[offset++] & 0xFF;
            switch (tag) {
                case 1 -> {
                    int len = ((classBytes[offset] & 0xFF) << 8) | (classBytes[offset + 1] & 0xFF);
                    offset += 2;
                    cp[index] = new String(classBytes, offset, len, StandardCharsets.UTF_8);
                    offset += len;
                }
                case 7 -> {
                    cp[index] = new Object[]{"Class", ((classBytes[offset] & 0xFF) << 8) | (classBytes[offset + 1] & 0xFF)};
                    offset += 2;
                }
                case 8, 16, 19, 20 -> offset += 2;
                case 3, 4, 9, 10, 11, 17, 18 -> offset += 4;
                case 12 -> offset += 4;
                case 15 -> offset += 3;
                case 5, 6 -> {
                    offset += 8;
                    index++;
                }
                default -> throw new IllegalStateException("Unknown constant pool tag " + tag);
            }
            index++;
        }
        offset += 2;
        int thisClass = ((classBytes[offset] & 0xFF) << 8) | (classBytes[offset + 1] & 0xFF);
        Object[] ref = (Object[]) cp[thisClass];
        return (String) cp[(Integer) ref[1]];
    }

    private static void writeGameLayerJar(Path gameLayerJar, Map<String, byte[]> connectorfixClasses) throws IOException {
        Files.createDirectories(gameLayerJar.getParent());
        if (Files.exists(gameLayerJar)) {
            Files.delete(gameLayerJar);
        }
        try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(gameLayerJar))) {
            for (Map.Entry<String, byte[]> entry : connectorfixClasses.entrySet()) {
                String name = entry.getKey() + ".class";
                jar.putNextEntry(new ZipEntry(name));
                jar.write(entry.getValue());
                jar.closeEntry();
            }
        }
    }
}
