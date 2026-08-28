package dev.almalexy.sengokupatch;

import cpw.mods.jarhandling.SecureJar;
import cpw.mods.modlauncher.api.IEnvironment;
import cpw.mods.modlauncher.api.IModuleLayerManager;
import cpw.mods.modlauncher.api.ITransformationService;
import cpw.mods.modlauncher.api.ITransformer;
import cpw.mods.modlauncher.api.ITransformerVotingContext;
import cpw.mods.modlauncher.api.TargetType;
import cpw.mods.modlauncher.api.TransformerVoteResult;
import cpw.mods.modlauncher.serviceapi.ILaunchPluginService;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.CopyOption;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

public final class SengokuPatchTransformationService implements ITransformationService, ILaunchPluginService {
    private static final String TARGETS_RESOURCE = "sengoku_patch/targets.txt";
    private static final String MAPPED_OVERRIDES_LIST_RESOURCE = "sengoku_patch/mapped_overrides.txt";
    private static final String MAPPED_OVERRIDES_PREFIX = "sengoku_patch/mapped_overrides/";
    private static final String GAME_LAYER_CLASSES_RESOURCE = "sengoku_patch/game_layer_classes.jar";
    private static final String PATCH_MARKER = "sengoku-neoforge-patch-2026-08-28-v10";
    private static final String MAPPED_SENGOKU_JAR = "sengokuFabric-2.1.5+1.21.1-Fabric_mapped_moj_1.21.1.jar";

    private static Path extractedGameLayerJar;

    private List<ITransformer<?>> transformers = Collections.emptyList();
    private Map<String, String> replacementResources;
    private volatile boolean mappedJarPatched;
    private volatile boolean gameLayerFallbackAdded;

    @Override
    public String name() {
        return "sengoku_neoforge_patch";
    }

    @Override
    public void initialize(IEnvironment environment) {
    }

    @Override
    public void onLoad(IEnvironment environment, Set<String> otherServices) {
        Map<String, String> targets = loadTargets();
        this.replacementResources = targets;
        this.mappedJarPatched = patchConnectorMappedJarIfPresent();
        if (!this.mappedJarPatched) {
            startConnectorMappedJarWatcher();
        }
        this.transformers = List.of(new ReplacementTransformer(targets));
    }

    @Override
    public List<ITransformationService.Resource> beginScanning(IEnvironment environment) {
        if (this.mappedJarPatched) {
            return List.of();
        }
        this.gameLayerFallbackAdded = true;
        System.out.println("[sengoku-neoforge-patch] Connector mapped jar is absent before scan, adding connectorfix classes to game layer");
        return List.of(connectorFixGameLayerResource());
    }

    @Override
    public List<ITransformationService.Resource> completeScan(IModuleLayerManager layerManager) {
        if (this.gameLayerFallbackAdded) {
            System.out.println("[sengoku-neoforge-patch] Connector mapped jar patch is deferred until the next launch because game-layer fallback is active");
            return List.of();
        }

        this.mappedJarPatched = patchConnectorMappedJarIfPresent() || this.mappedJarPatched;
        if (this.mappedJarPatched) {
            return List.of();
        }
        return List.of(connectorFixGameLayerResource());
    }

    @Override
    public List<? extends ITransformer<?>> transformers() {
        if (this.transformers.isEmpty()) {
            this.transformers = List.of(new ReplacementTransformer(loadTargets()));
        }
        return this.transformers;
    }

    @Override
    public EnumSet<Phase> handlesClass(Type classType, boolean isEmpty) {
        return handlesClass(classType, isEmpty, "unknown");
    }

    @Override
    public EnumSet<Phase> handlesClass(Type classType, boolean isEmpty, String reason) {
        if (isEmpty || classType == null) {
            return EnumSet.noneOf(Phase.class);
        }
        if (getReplacementResources().containsKey(classType.getClassName())) {
            return EnumSet.of(Phase.BEFORE);
        }
        return EnumSet.noneOf(Phase.class);
    }

    @Override
    public boolean processClass(Phase phase, ClassNode classNode, Type classType) {
        return processClass(phase, classNode, classType, "unknown");
    }

    @Override
    public boolean processClass(Phase phase, ClassNode classNode, Type classType, String reason) {
        if (phase != Phase.BEFORE || classType == null) {
            return false;
        }

        String resource = getReplacementResources().get(classType.getClassName());
        if (resource == null) {
            return false;
        }

        copyClassNode(loadReplacementClass(resource), classNode);
        return true;
    }

    private static Map<String, String> loadTargets() {
        ClassLoader loader = SengokuPatchTransformationService.class.getClassLoader();
        try (InputStream input = loader.getResourceAsStream(TARGETS_RESOURCE)) {
            if (input == null) {
                throw new IllegalStateException("Missing " + TARGETS_RESOURCE);
            }

            Map<String, String> targets = new LinkedHashMap<>();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    String target = line.trim();
                    if (!target.isEmpty() && target.charAt(0) == '\uFEFF') {
                        target = target.substring(1);
                    }
                    if (target.isEmpty() || target.startsWith("#")) {
                        continue;
                    }

                    String className = target.replace('/', '.');
                    String resource = "sengoku_patch/replacements/" + target + ".class";
                    targets.put(className, resource);
                }
            }

            if (targets.isEmpty()) {
                throw new IllegalStateException("No Sengoku patch targets were loaded");
            }
            return targets;
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read " + TARGETS_RESOURCE, e);
        }
    }

    private Map<String, String> getReplacementResources() {
        if (this.replacementResources == null) {
            this.replacementResources = loadTargets();
        }
        return this.replacementResources;
    }

    private boolean patchConnectorMappedJarIfPresent() {
        return patchConnectorMappedJarIfPresent(true);
    }

    private synchronized boolean patchConnectorMappedJarIfPresent(boolean logMissing) {
        Path mappedJar = findConnectorMappedJar();

        if (mappedJar == null) {
            if (logMissing) {
                Path gameDir = gameDir();
                System.out.println("[sengoku-neoforge-patch] Connector mapped jar not found. Searched:");
                for (Path candidate : connectorMappedJarCandidates(gameDir)) {
                    System.out.println("[sengoku-neoforge-patch]   " + candidate);
                }
            }
            return false;
        }

        URI zipUri = URI.create("jar:" + mappedJar.toUri());
        try (FileSystem zip = FileSystems.newFileSystem(zipUri, Map.of("create", "false"))) {
            Path marker = zip.getPath("/META-INF/sengoku-neoforge-patch.marker");
            if (Files.isRegularFile(marker, new LinkOption[0])) {
                String markerText = Files.readString(marker, StandardCharsets.UTF_8).trim();
                if (PATCH_MARKER.equals(markerText)) {
                    System.out.println("[sengoku-neoforge-patch] Connector mapped jar already patched: " + mappedJar);
                    return true;
                }
            }

            int replaced = 0;
            Collection<String> resources = getReplacementResources().values();
            for (String resource : resources) {
                String pathInJar = resource.substring("sengoku_patch/replacements/".length());
                copyResourceToZip(zip, resource, pathInJar);
                replaced++;
            }

            int overridden = copyMappedOverridesToZip(zip);
            int added = copyNestedJarToZip(zip, GAME_LAYER_CLASSES_RESOURCE);
            Files.createDirectories(marker.getParent());
            Files.writeString(marker, PATCH_MARKER + System.lineSeparator(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);

            System.out.println("[sengoku-neoforge-patch] Patched Connector mapped Sengoku jar: " + mappedJar
                    + " (replaced " + replaced + " classes, overrides " + overridden
                    + ", added " + added + " connectorfix classes)");
            return true;
        } catch (IOException e) {
            throw new IllegalStateException("Failed to patch Connector mapped Sengoku jar: " + mappedJar, e);
        }
    }

    private static Path gameDir() {
        return Path.of(System.getProperty("user.dir")).toAbsolutePath();
    }

    private static List<Path> connectorMappedJarCandidates(Path gameDir) {
        return List.of(
                gameDir.resolve(".cache").resolve("connector").resolve(MAPPED_SENGOKU_JAR),
                gameDir.resolve("mods").resolve(".connector").resolve(MAPPED_SENGOKU_JAR)
        );
    }

    private static Path findConnectorMappedJar() {
        for (Path candidate : connectorMappedJarCandidates(gameDir())) {
            if (Files.isRegularFile(candidate, new LinkOption[0])) {
                return candidate;
            }
        }
        return null;
    }

    private static int copyMappedOverridesToZip(FileSystem zip) throws IOException {
        int copied = 0;
        for (String relativePath : loadMappedOverridePaths()) {
            copyResourceToZip(zip, MAPPED_OVERRIDES_PREFIX + relativePath, relativePath);
            copied++;
        }
        return copied;
    }

    private static List<String> loadMappedOverridePaths() {
        ClassLoader loader = SengokuPatchTransformationService.class.getClassLoader();
        try (InputStream input = loader.getResourceAsStream(MAPPED_OVERRIDES_LIST_RESOURCE)) {
            if (input == null) {
                throw new IllegalStateException("Missing " + MAPPED_OVERRIDES_LIST_RESOURCE);
            }

            List<String> paths = new java.util.ArrayList<>();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    String path = line.trim();
                    if (path.isEmpty() || path.startsWith("#")) {
                        continue;
                    }
                    paths.add(path.replace('\\', '/'));
                }
            }
            return paths;
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read " + MAPPED_OVERRIDES_LIST_RESOURCE, e);
        }
    }

    private void startConnectorMappedJarWatcher() {
        Thread watcher = new Thread(() -> {
            long deadline = System.nanoTime() + 90_000_000_000L;
            while (!this.mappedJarPatched && !this.gameLayerFallbackAdded && System.nanoTime() < deadline) {
                try {
                    if (patchConnectorMappedJarIfPresent(false)) {
                        this.mappedJarPatched = true;
                        return;
                    }
                } catch (RuntimeException ignored) {
                }

                try {
                    Thread.sleep(25L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }, "sengoku-neoforge-patch-connector-watch");
        watcher.setDaemon(true);
        watcher.start();
    }

    private static ITransformationService.Resource connectorFixGameLayerResource() {
        SecureJar jar = SecureJar.from(extractGameLayerJar());
        return new ITransformationService.Resource(IModuleLayerManager.Layer.GAME, List.of(jar));
    }

    private static synchronized Path extractGameLayerJar() {
        if (extractedGameLayerJar != null && Files.isRegularFile(extractedGameLayerJar, new LinkOption[0])) {
            return extractedGameLayerJar;
        }

        ClassLoader loader = SengokuPatchTransformationService.class.getClassLoader();
        try (InputStream input = loader.getResourceAsStream(GAME_LAYER_CLASSES_RESOURCE)) {
            if (input == null) {
                throw new IllegalStateException("Missing patch resource " + GAME_LAYER_CLASSES_RESOURCE);
            }

            Path temp = Files.createTempFile("sengoku-neoforge-patch-classes-", ".jar");
            Files.copy(input, temp, StandardCopyOption.REPLACE_EXISTING);
            temp.toFile().deleteOnExit();
            extractedGameLayerJar = temp;
            return temp;
        } catch (IOException e) {
            throw new IllegalStateException("Failed to extract " + GAME_LAYER_CLASSES_RESOURCE, e);
        }
    }

    private static void copyResourceToZip(FileSystem zip, String resource, String pathInJar) throws IOException {
        ClassLoader loader = SengokuPatchTransformationService.class.getClassLoader();
        try (InputStream input = loader.getResourceAsStream(resource)) {
            if (input == null) {
                throw new IllegalStateException("Missing patch resource " + resource);
            }

            Path target = zip.getPath("/" + pathInJar.replace('\\', '/'));
            Files.createDirectories(target.getParent());
            Files.copy(input, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static int copyNestedJarToZip(FileSystem zip, String nestedJarResource) throws IOException {
        ClassLoader loader = SengokuPatchTransformationService.class.getClassLoader();
        int copied = 0;

        try (InputStream input = loader.getResourceAsStream(nestedJarResource)) {
            if (input == null) {
                throw new IllegalStateException("Missing patch resource " + nestedJarResource);
            }

            try (ZipInputStream zin = new ZipInputStream(input)) {
                ZipEntry entry;
                while ((entry = zin.getNextEntry()) != null) {
                    if (entry.isDirectory()) {
                        continue;
                    }

                    String name = entry.getName().replace('\\', '/');
                    if (!name.endsWith(".class")) {
                        continue;
                    }

                    Path target = zip.getPath("/" + name);
                    Files.createDirectories(target.getParent());
                    Files.copy(zin, target, StandardCopyOption.REPLACE_EXISTING);
                    copied++;
                }
            }
        }

        return copied;
    }

    private static ClassNode loadReplacementClass(String resource) {
        ClassLoader loader = SengokuPatchTransformationService.class.getClassLoader();
        try (InputStream input = loader.getResourceAsStream(resource)) {
            if (input == null) {
                throw new IllegalStateException("Missing replacement class resource " + resource);
            }

            ClassNode node = new ClassNode(Opcodes.ASM9);
            new ClassReader(input).accept(node, 0);
            return node;
        } catch (IOException e) {
            throw new IllegalStateException("Failed to load replacement class resource " + resource, e);
        }
    }

    private static void copyClassNode(ClassNode from, ClassNode to) {
        to.version = from.version;
        to.access = from.access;
        to.name = from.name;
        to.signature = from.signature;
        to.superName = from.superName;
        to.interfaces = from.interfaces;
        to.sourceFile = from.sourceFile;
        to.sourceDebug = from.sourceDebug;
        to.module = from.module;
        to.outerClass = from.outerClass;
        to.outerMethod = from.outerMethod;
        to.outerMethodDesc = from.outerMethodDesc;
        to.visibleAnnotations = from.visibleAnnotations;
        to.invisibleAnnotations = from.invisibleAnnotations;
        to.visibleTypeAnnotations = from.visibleTypeAnnotations;
        to.invisibleTypeAnnotations = from.invisibleTypeAnnotations;
        to.attrs = from.attrs;
        to.innerClasses = from.innerClasses;
        to.nestHostClass = from.nestHostClass;
        to.nestMembers = from.nestMembers;
        to.permittedSubclasses = from.permittedSubclasses;
        to.recordComponents = from.recordComponents;
        to.fields = from.fields;
        to.methods = from.methods;
    }

    private static final class ReplacementTransformer implements ITransformer<ClassNode> {
        private final Map<String, String> replacementResources;
        private final Set<ITransformer.Target<ClassNode>> targets;

        private ReplacementTransformer(Map<String, String> replacementResources) {
            this.replacementResources = replacementResources;
            Set<ITransformer.Target<ClassNode>> targetSet = new LinkedHashSet<>();
            for (String className : replacementResources.keySet()) {
                targetSet.add(ITransformer.Target.targetClass(className));
            }
            this.targets = Collections.unmodifiableSet(targetSet);
        }

        @Override
        public ClassNode transform(ClassNode input, ITransformerVotingContext context) {
            String className = input.name.replace('/', '.');
            String resource = this.replacementResources.get(className);
            if (resource == null) {
                return input;
            }
            return loadReplacementClass(resource);
        }

        @Override
        public TransformerVoteResult castVote(ITransformerVotingContext context) {
            return TransformerVoteResult.YES;
        }

        @Override
        public Set<ITransformer.Target<ClassNode>> targets() {
            return this.targets;
        }

        @Override
        public TargetType<ClassNode> getTargetType() {
            return TargetType.CLASS;
        }
    }
}