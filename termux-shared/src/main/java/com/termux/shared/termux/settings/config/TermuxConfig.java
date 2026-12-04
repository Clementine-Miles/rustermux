package com.termux.shared.termux.settings.config;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import com.termux.shared.termux.TermuxConstants;

import org.tomlj.TomlPosition;
import org.tomlj.TomlTable;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Logger;

/** One authoritative user configuration, with immutable snapshots for its consumers. */
public final class TermuxConfig {
    static final int MAX_BYTES = 128 * 1024;
    private static final String DEFAULT_ASSET = "rustermux/default-config.toml";
    private static TermuxConfig instance;

    private final Path home;
    private final Path file;
    private final Path lastGoodFile;
    private final Supplier<String> bundledSource;
    private TomlDocument template;
    private String bundledWarning;
    private final Supplier<LegacySettings> migration;
    private final Snapshot defaults;
    private final Executor worker;
    private final Executor dispatcher;
    private final List<Runnable> observers = new CopyOnWriteArrayList<>();
    private final AtomicReference<Publication> published;

    private boolean hasLoadedSavedConfig;
    private Publication latestIo;

    public static synchronized TermuxConfig get(Context context) {
        if (instance == null) {
            Context app = context.getApplicationContext();
            File files = app.getFilesDir();
            Path home = (files == null ? app.getDataDir().toPath().resolve("files") : files.toPath()).resolve("home");
            File checkpointDirectory = app.getNoBackupFilesDir();
            Path lastGood = checkpointDirectory == null ? null
                : checkpointDirectory.toPath().resolve("rustermux-last-good.toml");
            Handler main = new Handler(Looper.getMainLooper());
            Executor worker = Executors.newSingleThreadExecutor(task -> new Thread(task, "configuration-io"));
            instance = new TermuxConfig(home, () -> readBundled(app), () -> LegacySettings.read(home,
                app.getSharedPreferences(TermuxConstants.TERMUX_DEFAULT_PREFERENCES_FILE_BASENAME_WITHOUT_EXTENSION,
                    Context.MODE_PRIVATE).getAll()), lastGood, worker, main::post);
            instance.loadAtStartup();
        }
        return instance;
    }

    private static String readBundled(Context context) {
        try (InputStream input = context.getAssets().open(DEFAULT_ASSET)) {
            return readUtf8(input);
        } catch (IOException e) {
            return null;
        }
    }

    TermuxConfig(Path home, String bundled, Supplier<LegacySettings> migration) {
        this(home, bundled, migration, null);
    }

    TermuxConfig(Path home, String bundled, Supplier<LegacySettings> migration, Path lastGoodFile) {
        this(home, bundled, migration, lastGoodFile, Runnable::run, Runnable::run);
    }

    TermuxConfig(Path home, String bundled, Supplier<LegacySettings> migration, Path lastGoodFile,
                 Executor worker, Executor dispatcher) {
        this(home, () -> bundled, migration, lastGoodFile, worker, dispatcher);
    }

    private TermuxConfig(Path home, Supplier<String> bundledSource, Supplier<LegacySettings> migration, Path lastGoodFile,
                         Executor worker, Executor dispatcher) {
        this.home = home;
        this.file = home.resolve(".config/rustermux/config.toml");
        this.lastGoodFile = lastGoodFile;
        this.migration = migration;
        this.worker = worker;
        this.dispatcher = dispatcher;
        this.bundledSource = bundledSource;
        this.defaults = new Snapshot(Collections.emptyMap());
        latestIo = new Publication(0, new Update(defaults, null, 0, true));
        published = new AtomicReference<>(latestIo);
    }

    /** The bundled asset is needed to create a new configuration, not to read an existing one. */
    private TomlDocument defaultTemplate() {
        if (template != null) return template;
        TomlDocument document = null;
        String bundled = bundledSource.get();
        if (bundled != null) {
            try {
                document = new TomlDocument(bundled);
                if (!document.parsed.contains(ConfigKeys.VERSION.path)) throw new IOException("Missing bundled version.");
                Snapshot bundledValues = decode(document, defaults, true).snapshot;
                for (ConfigKeys.Key<?> key : ConfigKeys.SCHEMA.values()) {
                    if (!Objects.equals(bundledValues.get(key), defaults.get(key))) {
                        throw new IOException("Bundled default disagrees with the schema: " + key.path);
                    }
                }
            } catch (IOException | RuntimeException e) {
                document = null;
            }
        }
        bundledWarning = document == null ? "Bundled configuration unavailable; using compiled schema defaults." : null;
        template = document == null ? minimalTemplate() : document;
        return template;
    }

    public File file() {
        return file.toFile();
    }

    /** The latest applied values. Objects reachable from this snapshot are immutable. */
    public Snapshot snapshot() {
        return state().snapshot();
    }

    /** The latest load or write diagnostic, or null after a clean operation. */
    public String diagnostic() {
        return state().diagnostic();
    }

    /** Atomically reads the snapshot, its reload generation, and its diagnostic. */
    public Update state() {
        return published.get().update;
    }

    /** Startup settings must be visible before integrations such as the Activity Manager bridge start. */
    synchronized void loadAtStartup() {
        publish(load(false, true));
    }

    /** Synchronous host-test entry point. UI callers use reloadAsync. */
    public synchronized boolean reload() {
        return publish(load(false, false)).succeeded();
    }

    private synchronized Publication load(boolean deliberate, boolean deferCheckpoint) {
        try {
            String source;
            String migrationWarning = null;
            try {
                if (Files.exists(file.getParent(), LinkOption.NOFOLLOW_LINKS)) requireConfigDirectory();
                source = readFile(file);
            } catch (NoSuchFileException absent) {
                Initialization initialized = initialize();
                source = initialized.contents;
                migrationWarning = initialized.warning;
            }
            Validated result = decode(new TomlDocument(source), defaults, false);
            String warning = joinWarnings(bundledWarning, joinWarnings(migrationWarning, result.warning));
            Publication publication = finish(result.snapshot, warning, true, deliberate);
            hasLoadedSavedConfig = true;
            if (deferCheckpoint && lastGoodFile != null) {
                String saved = source;
                worker.execute(() -> {
                    synchronized (this) {
                        if (latestIo == publication) checkpoint(saved);
                    }
                });
            } else {
                checkpoint(source);
            }
            return publication;
        } catch (IOException | RuntimeException e) {
            return finish(lastGoodSnapshot(), "Could not reload " + file + ". " + e.getMessage(), false, false);
        }
    }

    /** Reads and validates off the UI thread, in order with writes. */
    public void reloadAsync(Consumer<Update> completion) {
        execute(() -> load(true, false), completion);
    }

    /** Commits a UI edit only if that key is unchanged since the originating snapshot. */
    public <T> void setAsync(ConfigKeys.Key<T> key, T expected, T value, Consumer<Update> completion) {
        execute(() -> write(key, Objects.requireNonNull(expected), value), completion);
    }

    public void addObserver(Runnable observer) {
        observers.add(observer);
    }

    public void removeObserver(Runnable observer) {
        observers.remove(observer);
    }

    private void execute(Supplier<Publication> operation, Consumer<Update> completion) {
        worker.execute(() -> {
            Publication result = operation.get();
            dispatcher.execute(() -> {
                Update update = publish(result);
                try {
                    completion.accept(update);
                } finally {
                    if (update.succeeded() && isCurrent(update)) {
                        for (Runnable observer : observers) {
                            try {
                                observer.run();
                            } catch (RuntimeException failure) {
                                Logger.getLogger(TermuxConfig.class.getName()).warning("Configuration observer failed: " +
                                    failure.getClass().getSimpleName());
                            }
                        }
                    }
                }
            });
        });
    }

    /** Operation completion describes that I/O. A newer publication can already be visible. */
    public boolean isCurrent(Update operation) {
        return state() == operation;
    }

    private Update publish(Publication result) {
        // Synchronous startup/test operations can publish while an earlier callback waits.
        published.updateAndGet(previous -> previous.sequence < result.sequence ? result : previous);
        return result.update;
    }

    private Publication finish(Snapshot snapshot, String diagnostic, boolean succeeded, boolean reloaded) {
        Update previous = latestIo.update;
        if (previous.snapshot().values.equals(snapshot.values)) snapshot = previous.snapshot();
        long generation = previous.reloadGeneration() + (reloaded ? 1 : 0);
        return latestIo = new Publication(latestIo.sequence + 1, new Update(snapshot, diagnostic, generation, succeeded));
    }

    /** Synchronous test entry point. UI callers use setAsync. */
    public synchronized <T> boolean set(ConfigKeys.Key<T> key, T value) {
        return publish(write(key, null, value)).succeeded();
    }

    synchronized <T> boolean setIfCurrent(ConfigKeys.Key<T> key, T expected, T value) {
        return publish(write(key, Objects.requireNonNull(expected), value)).succeeded();
    }

    private synchronized <T> Publication write(ConfigKeys.Key<T> key, T expected, T value) {
        Snapshot previous = latestIo.update.snapshot();
        T validValue = key.decoder.apply(value);
        if (key == ConfigKeys.VERSION || validValue == null) {
            return finish(previous, "Invalid value for " + key.path + ".", false, false);
        }
        try {
            if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) initialize();
            requireConfigDirectory();
            try (FileChannel channel = lockChannel(); FileLock ignored = channel.lock()) {
                String source = readFile(file);
                TomlDocument existing = new TomlDocument(source);
                Snapshot onDisk = decode(existing, defaults, false).snapshot;
                if (expected != null && !Objects.equals(expected, onDisk.get(key))) {
                    throw new IOException(key.path + " changed since this edit began. Reload and try again.");
                }
                TomlDocument updated = existing.set(key, validValue);
                Validated result = decode(updated, defaults, false);
                if (!source.equals(updated.text)) install(file, updated.text, true, source);
                else requireUnchanged(file, source);
                hasLoadedSavedConfig = true;
                checkpoint(updated.text);
                return finish(result.snapshot, joinWarnings(bundledWarning, result.warning), true, false);
            }
        } catch (IOException | RuntimeException e) {
            return finish(previous, "Could not save " + key.path + " in " + file + ". " + e.getMessage(), false, false);
        }
    }

    public File customFont(String path) throws IOException {
        return checkFont(home, resolveHomePath(path)).toFile();
    }

    public String workingDirectory(String path) {
        return resolveHomePath(path).toString();
    }

    private Path resolveHomePath(String path) {
        if ("~".equals(path)) return home;
        if (path.startsWith("~/")) return home.resolve(path.substring(2)).normalize();
        return home.resolve(path).normalize();
    }

    private void checkpoint(String source) {
        if (lastGoodFile != null) {
            try {
                String previous;
                try {
                    previous = readFile(lastGoodFile);
                } catch (IOException e) {
                    previous = null;
                }
                if (!source.equals(previous)) install(lastGoodFile, source, true, null);
            } catch (IOException | RuntimeException ignored) {
                // This private recovery copy is best-effort. The authoritative file is unaffected.
            }
        }
    }

    private Snapshot lastGoodSnapshot() {
        if (!hasLoadedSavedConfig && lastGoodFile != null) {
            try {
                Snapshot recovered = decode(new TomlDocument(readFile(lastGoodFile)), defaults, false).snapshot;
                hasLoadedSavedConfig = true;
                return recovered;
            } catch (IOException | RuntimeException ignored) {
                // Safe bundled values are available even if the previous configuration is unavailable.
            }
        }
        return latestIo.update.snapshot();
    }

    private Initialization initialize() throws IOException {
        Files.createDirectories(home);
        createConfigDirectory(home.resolve(".config"));
        createConfigDirectory(file.getParent());
        requireConfigDirectory();
        try (FileChannel channel = lockChannel(); FileLock ignored = channel.lock()) {
            try {
                return new Initialization(readFile(file), null);
            } catch (NoSuchFileException absent) {
                // The lock coordinates app writers. An independent editor need not take it.
            }
            boolean migrated = hasLoadedSavedConfig || (lastGoodFile != null && Files.exists(lastGoodFile));
            LegacySettings legacy = migrated ? new LegacySettings() : migration.get();
            TomlDocument document = defaultTemplate();
            for (Map.Entry<ConfigKeys.Key<?>, Object> entry : legacy.values.entrySet()) {
                document = document.set(entry.getKey(), entry.getValue());
            }
            try {
                install(file, document.text, false, null);
            } catch (FileAlreadyExistsException raced) {
                return new Initialization(readFile(file), null);
            }
            return new Initialization(document.text, legacy.warning());
        }
    }

    private static TomlDocument minimalTemplate() {
        try {
            return new TomlDocument("version = " + ConfigKeys.VERSION.fallback + "\n");
        } catch (IOException impossible) {
            throw new IllegalStateException("Compiled configuration version is invalid", impossible);
        }
    }

    private FileChannel lockChannel() throws IOException {
        return FileChannel.open(file.getParent().resolve(".config.lock"),
            StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
    }

    private void requireConfigDirectory() throws IOException {
        if (!Files.isDirectory(home.resolve(".config"), LinkOption.NOFOLLOW_LINKS) ||
            !Files.isDirectory(file.getParent(), LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Use regular directories for ~/.config/rustermux.");
        }
    }

    private static void createConfigDirectory(Path path) throws IOException {
        try {
            Files.createDirectory(path);
        } catch (FileAlreadyExistsException e) {
            if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Use a regular configuration directory at " + path + ".", e);
            }
        }
    }

    private static void requireUnchanged(Path path, String expected) throws IOException {
        if (!expected.equals(readFile(path))) {
            throw new IOException("The file changed while saving. Reload it and try again.");
        }
    }

    private static void install(Path target, String contents, boolean replace, String expected) throws IOException {
        byte[] bytes = contents.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_BYTES) throw new IOException("Configuration exceeds " + MAX_BYTES + " bytes.");
        Path temporary = Files.createTempFile(target.getParent(), ".config-", ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            if (replace) {
                if (expected != null) requireUnchanged(target, expected);
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } else {
                // Android's app sandbox prohibits hard links. This same-directory move
                // checks the target and refuses an existing file in the filesystem provider.
                Files.move(temporary, target);
            }
            try (FileChannel parent = FileChannel.open(target.getParent(), StandardOpenOption.READ)) {
                parent.force(true);
            } catch (IOException ignored) {
                // The replacement itself is atomic; some filesystems do not support directory fsync.
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    static String readFile(Path path) throws IOException {
        if (!Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isRegularFile()) {
            throw new IOException("Expected a regular file at " + path + ".");
        }
        try (InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            return readUtf8(input);
        }
    }

    static String readUtf8(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int length;
        while ((length = input.read(buffer)) != -1) {
            if (output.size() + length > MAX_BYTES) throw new IOException("Configuration exceeds " + MAX_BYTES + " bytes.");
            output.write(buffer, 0, length);
        }
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(output.toByteArray())).toString();
        } catch (CharacterCodingException e) {
            throw new IOException("Use valid UTF-8 text.", e);
        }
    }

    private Validated decode(TomlDocument document, Snapshot base, boolean bundled) throws IOException {
        requireVersion(document);
        Map<ConfigKeys.Key<?>, Object> values = new LinkedHashMap<>(base.values);
        List<String> unknown = new ArrayList<>();
        for (String path : document.parsed.dottedKeySet(true)) {
            if (path.startsWith(ConfigKeys.ANSI_COLORS.path + ".")) continue;
            Object raw = document.parsed.get(path);
            ConfigKeys.Key<?> key = ConfigKeys.SCHEMA.get(path);
            if (key != null) {
                Object decoded = key.decoder.apply(raw);
                if (decoded == null) throw invalid(document, path);
                values.put(key, decoded);
            } else if (!(raw instanceof TomlTable && isKnownSection(path))) {
                if (isKnownSection(path)) throw invalid(document, path);
                unknown.add(path);
            }
        }
        Snapshot snapshot = new Snapshot(values);
        SessionShortcut.validateBindings(snapshot);
        if (!bundled) validateFont(snapshot);
        String warning = document.parsed.contains(ConfigKeys.VERSION.path) ? null : "Missing version; using version 1.";
        if (!unknown.isEmpty()) {
            Collections.sort(unknown);
            warning = joinWarnings(warning, "Unknown settings ignored: "
                + String.join(", ", unknown.subList(0, Math.min(8, unknown.size()))) + (unknown.size() > 8 ? ", …" : "."));
        }
        return new Validated(snapshot, warning);
    }

    private static boolean isKnownSection(String path) {
        for (String key : ConfigKeys.SCHEMA.keySet()) {
            if (key.startsWith(path + ".")) return true;
        }
        return false;
    }

    private void validateFont(Snapshot snapshot) throws IOException {
        if (!"custom".equals(snapshot.get(ConfigKeys.FONT))) return;
        checkFont(home, resolveHomePath(snapshot.get(ConfigKeys.FONT_PATH)));
    }

    static Path checkFont(Path home, Path font) throws IOException {
        try {
            Path actual = font.toRealPath();
            if (!actual.startsWith(home.toRealPath()) || !Files.isRegularFile(actual) ||
                Files.size(actual) < 12 || Files.size(actual) > 64L * 1024 * 1024) throw new IOException();
            try (DataInputStream input = new DataInputStream(Files.newInputStream(actual, LinkOption.NOFOLLOW_LINKS))) {
                int tag = input.readInt();
                if (tag != 0x00010000 && tag != 0x4f54544f && tag != 0x74746366 && tag != 0x74727565) {
                    throw new IOException();
                }
            }
            return actual;
        } catch (IOException e) {
            throw new IOException("fonts.custom-path must point to a readable TrueType or OpenType font under the Termux home directory.", e);
        }
    }

    private static void requireVersion(TomlDocument document) throws IOException {
        if (!document.parsed.contains(ConfigKeys.VERSION.path)) return;
        Object version = document.parsed.get(ConfigKeys.VERSION.path);
        if (ConfigKeys.VERSION.decoder.apply(version) == null) {
            throw new IOException("Unsupported config version at " + document.parsed.inputPositionOf("version") + ". Expected version = 1.");
        }
    }

    private static IOException invalid(TomlDocument document, String path) {
        TomlPosition position = document.parsed.inputPositionOf(path);
        return new IOException("Invalid value for " + path + " at " + position + ". Compare the bundled defaults.");
    }

    private static String joinWarnings(String first, String second) {
        if (first == null) return second;
        if (second == null) return first;
        return first + " " + second;
    }

    public static final class Snapshot {
        private final Map<ConfigKeys.Key<?>, Object> values;

        private Snapshot(Map<ConfigKeys.Key<?>, Object> values) {
            this.values = Collections.unmodifiableMap(values);
        }

        @SuppressWarnings("unchecked")
        public <T> T get(ConfigKeys.Key<T> key) {
            return (T) values.getOrDefault(key, key.fallback);
        }

    }

    /** The outcome and values from one serialized operation. */
    public record Update(Snapshot snapshot, String diagnostic, long reloadGeneration, boolean succeeded) {}

    private record Publication(long sequence, Update update) {}
    private record Initialization(String contents, String warning) {}
    private record Validated(Snapshot snapshot, String warning) {}
}
