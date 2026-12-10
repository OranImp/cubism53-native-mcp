package cubism53.mcp;

import com.live2d.cubism.CEAppCtrl;
import com.live2d.cubism.doc.model.CModelSource;
import com.live2d.cubism.doc.model.exporter.CModelExportSettingDialogData;
import com.live2d.cubism.doc.model.exporter.CModelJsonFormat;
import com.live2d.cubism.doc.model.exporter.dD;
import com.live2d.cubism.doc.model.extension.textureInput.CTextureInput_TextureAtlasRegion;
import com.live2d.cubism.doc.model.extension.textureInput.CTextureInput_ModelImage;
import com.live2d.cubism.doc.model.drawable.artMesh.CArtMeshSource;
import com.live2d.cubism.doc.model.extension.textureInput.inputFilter.CLayerInputData;
import com.live2d.cubism.doc.model.texture.LayeredImageWrapper;
import com.live2d.cubism.doc.model.texture.modelImage.CModelImage;
import com.live2d.cubism.doc.model.texture.modelImage.CModelImageGroup;
import com.live2d.cubism.doc.model.texture.textureAtlas.CTextureAtlas;
import com.live2d.cubism.doc.modeling.CModelingDocument;
import com.live2d.cubism.doc.modeling.editor.Editor_Texture;
import com.live2d.cubism.doc.resources.ACLayerEntry;
import com.live2d.cubism.doc.resources.CLayer;
import com.live2d.cubism.doc.resources.CLayerGroup;
import com.live2d.cubism.doc.resources.CLayeredImage;
import com.live2d.cubism.process.psd.CEPsdImport_Import;
import com.live2d.type.CAffine;
import com.live2d.undo.GroupUndo;
import com.live2d.undo.LambdaUndo;
import com.live2d.undo.SimpleUndo;
import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.WinBase;
import com.sun.jna.platform.win32.WinNT;
import java.awt.image.BufferedImage;
import java.awt.geom.Rectangle2D;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.regex.Pattern;
import javax.imageio.ImageIO;
import kotlin.Unit;
import org.json.simple.parser.ContainerFactory;
import org.json.simple.parser.JSONParser;
import org.json.simple.parser.ParseException;

import static cubism53.mcp.NativeBridge.*;

/** Native file, material and texture-atlas operations for the pinned Cubism build. */
final class NativeBridgeAssets {
    private static final int MIB = 1024 * 1024;
    private static final int JSON_LIMIT = 16 * MIB;
    private static final int ATTACHMENT_LIMIT = 32 * MIB;
    private static final int PNG_EDGE_LIMIT = 8192;
    private static final long PNG_LIMIT = 512L * MIB;
    private static final long PSD_LIMIT = 2L * 1024 * MIB;
    private static final Pattern DEVICE_NAME = Pattern.compile(
        "(?i)(CON|PRN|AUX|NUL|CONIN\\$|CONOUT\\$|COM[1-9\u00b9\u00b2\u00b3]|LPT[1-9\u00b9\u00b2\u00b3])");

    private NativeBridgeAssets() {}

    static Path input(Path workspace, Object value, String suffix) throws IOException {
        Path requested = workspace.resolve(nonblank(value, "path")).normalize();
        if (requested.equals(workspace) || !requested.startsWith(workspace))
            throw new IllegalArgumentException("A workspace " + suffix + " file is required");
        Path parent = realParent(workspace, requested.getParent());
        Path path = parent.resolve(requested.getFileName()).toRealPath();
        if (!path.startsWith(workspace) || !Files.isRegularFile(path) || !hasSuffix(path, suffix))
            throw new IllegalArgumentException("A workspace " + suffix + " file is required");
        return path;
    }

    private static byte[] readJsonBytes(Path path, int maximum) throws IOException {
        try (var stream = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            var bytes = stream.readNBytes(maximum + 1);
            if (bytes.length > maximum) throw new IOException("JSON input exceeds the byte limit: " + path.getFileName());
            return bytes;
        }
    }

    static String readJsonText(Path path) throws IOException {
        return decodeJsonText(readJsonBytes(path, JSON_LIMIT));
    }

    private static String decodeJsonText(byte[] bytes) throws IOException {
        String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        int depth = 0;
        boolean quoted = false;
        for (int index = 0; index < text.length(); index++) {
            char c = text.charAt(index);
            if (quoted) {
                if (c == '\\') index++;
                else if (c == '"') quoted = false;
            } else if (c == '"') {
                quoted = true;
            } else if (c == '[' || c == '{') {
                if (++depth > 64) throw new IOException("JSON input exceeds the nesting limit");
            } else if (c == ']' || c == '}') {
                if (--depth < 0) throw new IOException("Invalid JSON input");
            }
        }
        return text;
    }

    static Path output(Path workspace, Object value, String suffix) throws IOException {
        Path path = workspace.resolve(nonblank(value, "destination")).normalize();
        if (path.equals(workspace) || !path.startsWith(workspace) || !hasSuffix(path, suffix))
            throw new IllegalArgumentException("A workspace destination" + (suffix.isEmpty() ? "" : " ending in " + suffix) + " is required");
        for (Path part : workspace.relativize(path)) requireBasename(part.toString());
        Path destination = realParent(workspace, path.getParent()).resolve(path.getFileName());
        if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS))
            throw new FileAlreadyExistsException(destination.toString());
        return destination;
    }

    private static Path realParent(Path workspace, Path parent) throws IOException {
        Path current = workspace;
        if (workspace.equals(parent)) return current;
        for (var part : workspace.relativize(parent)) {
            current = current.resolve(part);
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                current = current.toRealPath();
                if (!current.startsWith(workspace) || !Files.isDirectory(current))
                    throw new IllegalArgumentException("Path parent is outside the workspace or is not a directory");
            }
        }
        return current;
    }

    private static boolean hasSuffix(Path path, String suffix) {
        return path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(suffix);
    }

    static void requireBasename(String name) {
        int dot = name.indexOf('.');
        String stem = dot == -1 ? name : name.substring(0, dot);
        if (name.isBlank() || name.endsWith(".") || name.endsWith(" ")
                || name.chars().anyMatch(c -> c < 32 || "\\/:*?\"<>|".indexOf(c) >= 0)
                || DEVICE_NAME.matcher(stem.stripTrailing()).matches())
            throw new IllegalArgumentException("Invalid file basename: " + name);
    }

    // Windows directory handles held without FILE_SHARE_DELETE prevent replacement by a junction
    // between validation and the native writer or final move.
    static final class DirectoryGuard implements AutoCloseable {
        private final List<WinNT.HANDLE> handles = new ArrayList<>();

        void lock(Path directory) throws IOException {
            if (com.sun.jna.Platform.isWindows()) {
                var kernel = Kernel32.INSTANCE;
                var handle = kernel.CreateFile(directory.toString(), WinNT.FILE_LIST_DIRECTORY,
                    WinNT.FILE_SHARE_READ | WinNT.FILE_SHARE_WRITE, null, WinNT.OPEN_EXISTING,
                    WinNT.FILE_FLAG_BACKUP_SEMANTICS | WinNT.FILE_FLAG_OPEN_REPARSE_POINT, null);
                if (WinBase.INVALID_HANDLE_VALUE.equals(handle))
                    throw new IOException("Cannot secure output directory " + directory + " (Win32 error " + kernel.GetLastError() + ")");
                handles.add(handle);
            }
            if (!Files.readAttributes(directory, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isDirectory()
                    || !directory.equals(directory.toRealPath()))
                throw new IOException("Output directory changed or resolves through a link: " + directory);
        }

        @Override public void close() {
            for (int index = handles.size() - 1; index >= 0; index--)
                Kernel32.INSTANCE.CloseHandle(handles.get(index));
        }
    }

    static DirectoryGuard prepareOutput(Path workspace, Path path) throws IOException {
        if (path.equals(workspace) || !path.startsWith(workspace))
            throw new IllegalArgumentException("A workspace destination is required");
        var guard = new DirectoryGuard();
        try {
            var parent = path.getRoot();
            guard.lock(parent);
            for (var part : path.getParent()) {
                parent = parent.resolve(part);
                if (parent.startsWith(workspace) && !parent.equals(workspace)) {
                    try { Files.createDirectory(parent); }
                    catch (FileAlreadyExistsException existing) { /* Validate the directory below. */ }
                }
                guard.lock(parent);
            }
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS))
                throw new FileAlreadyExistsException(path.toString());
            return guard;
        } catch (IOException | RuntimeException | Error error) {
            guard.close();
            throw error;
        }
    }

    static void writeNew(Path workspace, Path path, String contents) throws IOException {
        publishFile(workspace, path, ".json", temporary -> Files.writeString(temporary, contents, StandardCharsets.UTF_8));
    }

    @FunctionalInterface
    interface FileWriter {
        void write(Path path) throws IOException;
    }

    static void publishFile(Path workspace, Path path, String suffix, FileWriter writer) throws IOException {
        try (var guard = prepareOutput(workspace, path)) {
            Path temporary = Files.createTempFile(path.getParent(), ".cubism-output-", suffix);
            try {
                writer.write(temporary);
                if (Files.size(temporary) == 0) throw new IOException("Cubism produced an empty output file");
                Files.move(temporary, path);
            } finally {
                Files.deleteIfExists(temporary);
            }
        }
    }

    static Object saveNew(Path workspace, Path path, Callable<Object> save) throws Exception {
        try (var guard = prepareOutput(workspace, path)) {
            // The native archive writer replaces its target after serialization. Claim the
            // basename before entering Cubism so a competing creator cannot lose its file.
            Files.createFile(path);
            try {
                return save.call();
            } finally {
                if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && Files.size(path) == 0)
                    Files.deleteIfExists(path);
            }
        }
    }

    static Map<String,Object> saved(Path path, boolean nativeResult, java.io.File documentFile,
                                    boolean modified, String refusal) throws IOException {
        long bytes = Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) ? Files.size(path) : 0;
        boolean saved = nativeResult && bytes > 0 && documentFile != null
            && Files.isSameFile(path, documentFile.toPath()) && !modified;
        var response = map("saved", saved, "path", path.toString(), "bytes", bytes);
        if (!saved) response.put("reason", refusal == null ? "native_write_unconfirmed" : refusal);
        return response;
    }

    record PngInput(Path path, BufferedImage pixels) {}

    static InputStream pngStream(Path path) throws IOException {
        if (Files.size(path) > PNG_LIMIT) throw new IllegalArgumentException("PNG exceeds the input byte limit");
        return new LimitedInput(Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS), PNG_LIMIT);
    }

    static PngInput readPng(Path workspace, Object value) throws IOException {
        var path = input(workspace, value, ".png");
        return new PngInput(path, readPng(path));
    }

    private static BufferedImage readPng(Path path) throws IOException {
        try (var channel = Files.newByteChannel(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
             var file = java.nio.channels.Channels.newInputStream(channel);
             var bounded = new LimitedInput(file, PNG_LIMIT);
             var stream = new javax.imageio.stream.MemoryCacheImageInputStream(bounded)) {
            long encodedBytes = channel.size();
            if (encodedBytes > PNG_LIMIT) throw new IllegalArgumentException("PNG exceeds the input byte limit");
            var readers = ImageIO.getImageReadersByFormatName("PNG");
            if (!readers.hasNext()) throw new IOException("PNG reader unavailable");
            var reader = readers.next();
            try {
                reader.setInput(stream, true, true);
                int width = reader.getWidth(0), height = reader.getHeight(0);
                if (width < 1 || height < 1 || width > PNG_EDGE_LIMIT || height > PNG_EDGE_LIMIT)
                    throw new IllegalArgumentException("PNG dimensions must be between 1 and " + PNG_EDGE_LIMIT);
                var runtime = Runtime.getRuntime();
                long available = runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory());
                // Allow for 16-bit RGBA input, the converted ARGB image, and decoder buffers.
                if ((long) width * height * 16 + encodedBytes + 64 * MIB > available)
                    throw new IllegalArgumentException("PNG exceeds the available editor heap");
                return argb(reader.read(0));
            } finally {
                reader.dispose();
            }
        }
    }

    private static final class LimitedInput extends java.io.FilterInputStream {
        private long remaining;

        LimitedInput(InputStream stream, long maximum) {
            super(stream);
            remaining = maximum;
        }

        @Override public int read() throws IOException {
            int value = in.read();
            if (value != -1 && --remaining < 0) throw new IOException("Asset exceeds the input byte limit");
            return value;
        }

        @Override public int read(byte[] bytes, int offset, int count) throws IOException {
            int read = in.read(bytes, offset, (int) Math.min(count, remaining + 1));
            if (read > 0 && (remaining -= read) < 0) throw new IOException("Asset exceeds the input byte limit");
            return read;
        }
    }

    private static BufferedImage argb(BufferedImage input) {
        if (input.getType() == BufferedImage.TYPE_INT_ARGB) return input;
        try {
            int width = input.getWidth(), height = input.getHeight();
            var result = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
            var row = new int[width];
            for (int y = 0; y < height; y++) {
                input.getRGB(0, y, width, 1, row, 0, width);
                result.setRGB(0, y, width, 1, row, 0, width);
            }
            return result;
        } finally { input.flush(); }
    }

    static Object replaceResized(CModelingDocument doc, PngInput png, Map<String,Object> request) throws Exception {
        var source = doc.getModelSource();
        var item = findObject(source, (String) request.get("object_guid"));
        if (!(item instanceof CArtMeshSource mesh)) throw new IllegalArgumentException("ArtMesh required");
        var extension = mesh.getTextureInputExtension();
        if (!(extension.getCurrentTextureInputData() instanceof CTextureInput_ModelImage input))
            throw new IllegalArgumentException("Resizable replacement requires model-image texture mode");
        var previous = input.getModelImage();
        var pixels = png.pixels;
        var offsets = (List<?>) request.get("origin_offset");
        if (offsets.size() != 2) throw new IllegalArgumentException("Origin offset requires [x,y]");
        int dx = integer(offsets.get(0), "origin_offset x");
        int dy = integer(offsets.get(1), "origin_offset y");
        var manager = source.getTextureManager();
        var placement = (Map<?,?>) request.get("atlas_placement");
        if (!manager.getTextureAtlases().isEmpty() && placement == null)
            throw new IllegalArgumentException("Provide an atlas placement for the replacement material");
        var page = placement == null ? null : atlasPage(source, placement.get("page_guid"));
        var cacheParam = com.live2d.graphics.cachedImage.CachedImageParam.Companion.a();
        var oldImage = input.getCachedImage(cacheParam);
        var originalUv = mesh.getUvs().clone();
        var sampled = originalUv.clone();
        oldImage.f().createInverse().transform(sampled, 0, sampled, 0, sampled.length / 2);
        for (int i = 0; i < sampled.length; i += 2) {
            sampled[i] = sampled[i] * oldImage.b().getWidth() - dx;
            sampled[i + 1] = sampled[i + 1] * oldImage.b().getHeight() - dy;
            if (sampled[i] < -.001f || sampled[i + 1] < -.001f || sampled[i] > pixels.getWidth() + .001f || sampled[i + 1] > pixels.getHeight() + .001f)
                throw new IllegalArgumentException("The replacement would crop existing mesh samples");
        }
        var transform = new CAffine(previous.getModelImageLocalToCanvasTransform());
        transform.translate((float) dx, (float) dy);
        var undo = new GroupUndo("Native bridge: resize mesh texture");
        undo.plusAssign(new SimpleUndo("Replacement material and atlas", manager, new com.live2d.core.a()));
        var oldGuid = previous.getGuid();
        var newGuid = new com.live2d.type.CModelImageGuid();
        try {
            var resource = new com.live2d.graphics.CImageResource(pixels, false);
            var material = CModelImage.Companion.a(source, previous.getName() + " (resized)", resource, "Native original artwork", newGuid);
            var transformPort = com.live2d.cubism.doc.model.extension.textureInput.inputFilter.ModelImageFilterEnv.Companion.d();
            var output = material.getInputFilter().getExternalOutputs().get(transformPort.getId());
            output.getFilter().setInput(transformPort, new com.live2d.graphics.filter.concreteConnector.ConstValueConnector<>(transform));
            material.reset();
            if (page != null) {
                page.getModelImages().add(new CTextureAtlas.ModelImageEntry(page, newGuid, placementTransform(material, placement)));
                validateAtlas(atlasMaterials(source), page);
            }
            var newImage = material.getCachedImage(cacheParam);
            for (int i = 0; i < sampled.length; i += 2) {
                sampled[i] /= newImage.b().getWidth();
                sampled[i + 1] /= newImage.b().getHeight();
            }
            newImage.f().transform(sampled, 0, sampled, 0, sampled.length / 2);
            undo.plusAssign(new LambdaUndo<>("Replace ArtMesh image input", input,
                edit -> { input.replaceModelInput(newGuid); mesh.setUvs(sampled.clone()); return Unit.INSTANCE; },
                edit -> { input.replaceModelInput(oldGuid); mesh.setUvs(originalUv.clone()); return Unit.INSTANCE; }, null));
            refreshResized(source, mesh, sampled);
        } catch (RuntimeException | Error error) {
            undo.undo();
            refreshResized(source, mesh, originalUv);
            refresh(doc);
            throw error;
        }
        undo.addUndoRedoListener(event -> {
            var current = mesh.getTextureInputExtension().getModelImageInput();
            refreshResized(source, mesh, newGuid.equals(current.getModelImageGuid()) ? sampled : originalUv);
            return Unit.INSTANCE;
        });
        finishEdit(doc, undo);
        return map("object_guid", mesh.getGuid().getUuidString(), "old_material_guid", oldGuid.getUuidString(),
            "material_guid", newGuid.getUuidString(), "width", pixels.getWidth(), "height", pixels.getHeight(),
            "origin_offset", List.of(dx, dy));
    }

    private static void refreshResized(CModelSource source, CArtMeshSource mesh, float[] uvs) {
        refreshTextures(source);
        mesh.setUvs(uvs.clone());
        mesh.setMeshUpdatedFlag__testImpl();
    }

    static Object importPsd(CEAppCtrl app, PsdInput input) throws Exception {
        Path path = input.path;
        var raw = input.image;
        var source = CEPsdImport_Import.a.a(raw, path.toFile(), psdOption(), new GroupUndo("Native bridge: import PSD"));
        var doc = com.live2d.cubism.appCtrlImpl.ar.a.a(app, source.getName(), source, null, true, null, false);
        var result = describe(doc);
        result.put("source_psd_guid", raw.getGuid().getUuidString());
        result.put("layers", layerMaterials(source, raw));
        return result;
    }

    private static CEPsdImport_Import.a psdOption() throws ReflectiveOperationException {
        // Kotlin's singleton and the nested option type share the obfuscated name "a".
        return (CEPsdImport_Import.a) Class.forName("com.live2d.cubism.process.psd.CEPsdImport_Import$a")
            .getField("a").get(null);
    }

    private record LayerDescriptor(String key, List<String> path, String id) {
        Map<String,Object> info() { return map("key", key, "path", path, "layer_id", id); }
    }

    private record LayerRow(String key, List<String> path, CLayer layer) {
        String id() { return layer.getLayerIdentifier().getLayerId(); }
        LayerDescriptor descriptor() { return new LayerDescriptor(key, List.copyOf(path), id()); }
        Map<String,Object> info() { return map("key", key, "path", path, "layer_id", id()); }
    }

    private static List<LayerRow> layers(CLayeredImage raw) {
        var result = new ArrayList<LayerRow>();
        collectLayers(raw.getRootLayer(), List.of(), result);
        return result;
    }

    private static void collectLayers(CLayerGroup parent, List<String> path, List<LayerRow> result) {
        for (var entry : parent.getChildren()) {
            var childPath = new ArrayList<>(path);
            childPath.add(entry.getName());
            if (entry instanceof CLayerGroup group) collectLayers(group, childPath, result);
            else if (entry instanceof CLayer layer) result.add(new LayerRow("layer-" + result.size(), childPath, layer));
        }
    }

    private record IndexedMesh(int index, String guid) {}

    private static List<Object> layerMaterials(CModelSource source, CLayeredImage raw) {
        var byMaterial = new HashMap<com.live2d.type.CModelImageGuid,List<IndexedMesh>>();
        int index = 0;
        for (var mesh : source.getAllArtMeshes()) {
            var input = mesh.getTextureInputExtension().getModelImageInput();
            if (input != null)
                byMaterial.computeIfAbsent(input.getModelImageGuid(), key -> new ArrayList<>())
                    .add(new IndexedMesh(index, mesh.getGuid().getUuidString()));
            index++;
        }
        var byLayer = new HashMap<CLayer,Set<com.live2d.type.CModelImageGuid>>();
        for (var group : source.getTextureManager().getModelImageGroups()) {
            for (var image : group.getModelImages()) {
                var environment = image.getInputFilterEnv();
                if (!environment.getHasCurrentImageGuid()) continue;
                var selector = environment.getLayerInputData();
                if (selector == null) continue;
                // Match the native layer lookup across all selector revisions, including inactive inputs.
                for (var inputs : selector.getImageToLayerInput().values())
                    for (var input : inputs)
                        byLayer.computeIfAbsent(input.getLayer(), key -> new HashSet<>()).add(image.getGuid());
            }
        }
        var result = new ArrayList<Object>();
        for (var row : layers(raw)) {
            var materials = byLayer.getOrDefault(row.layer, Set.of());
            var meshes = materials.stream().flatMap(guid -> byMaterial.getOrDefault(guid, List.of()).stream())
                .sorted(Comparator.comparingInt(IndexedMesh::index)).map(IndexedMesh::guid).toList();
            result.add(map("layer", row.info(), "material_guids", materials.stream().map(guid -> guid.getUuidString()).sorted().toList(),
                "art_mesh_guids", meshes));
        }
        return result;
    }

    private record HistoryLayer(String source, String key, LayerRow row) {
        Map<String,Object> info() {
            var result = row.info();
            result.put("key", key);
            result.put("source_psd_guid", source);
            return result;
        }
    }

    private record Match(HistoryLayer oldLayer, LayerDescriptor incoming) {
        Object info() { return map("existing", oldLayer.info(), "incoming", incoming.info()); }
    }

    private record ReimportPlan(String id, LayeredImageWrapper previous, List<Match> matches,
            List<LayerDescriptor> added, List<HistoryLayer> missing, List<Object> conflicts) {
        Map<String,Object> info() {
            return map("plan_id", id, "source_psd_guid", previous.getImage().getGuid().getUuidString(),
                "updates", matches.stream().map(Match::info).toList(), "additions", added.stream().map(LayerDescriptor::info).toList(),
                "missing", missing.stream().map(HistoryLayer::info).toList(), "conflicts", conflicts);
        }
    }

    private static LayeredImageWrapper sourcePsd(CModelSource source, Object guid) {
        var manager = source.getTextureManager();
        var images = manager.getRawImages();
        if (guid instanceof String id) {
            return images.stream().filter(raw -> id.equals(raw.getImage().getGuid().getUuidString())).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Source PSD GUID not found: " + id));
        }
        var candidates = images.stream().filter(raw -> !raw.isReplaced()).toList();
        if (candidates.size() == 1) return candidates.get(0);
        var byGuid = new HashMap<com.live2d.type.CLayeredImageGuid,LayeredImageWrapper>();
        for (var raw : candidates) byGuid.put(raw.getImage().getGuid(), raw);
        var replaced = new HashSet<com.live2d.type.CLayeredImageGuid>();
        for (var material : manager.getAllModelImages()) {
            var env = material.getInputFilterEnv();
            if (!env.getHasLayerInputData() || !env.getHasCurrentImageGuid()) continue;
            var active = byGuid.get(env.getCurrentImageGuid());
            if (active == null) continue;
            var selectors = env.getLayerInputData().getImageToLayerInput();
            if (!selectors.containsKey(active.getImage().getGuid())) continue;
            for (var id : selectors.keySet()) {
                var older = byGuid.get(id);
                if (older != null && older.getImportedTimeMSec() < active.getImportedTimeMSec())
                    replaced.add(id);
            }
        }
        var remaining = candidates.stream().filter(raw -> !replaced.contains(raw.getImage().getGuid())).toList();
        if (remaining.size() == 1) return remaining.get(0);
        var descriptions = remaining.stream().map(raw -> raw.getImage().getName() + " (" +
            raw.getImage().getGuid().getUuidString() + ")").toList();
        throw new IllegalArgumentException("Select source_psd_guid from " + descriptions);
    }

    record PsdInput(Path path, byte[] hash, CLayeredImage image) {}

    static final class PsdPreview {
        private final byte[] hash;
        private final List<LayerDescriptor> layers;

        PsdPreview(byte[] hash, CLayeredImage image) {
            this.hash = hash;
            this.layers = NativeBridgeAssets.layers(image).stream().map(LayerRow::descriptor).toList();
        }
    }

    private static final long PSD_PREVIEW_BUDGET = 4L * MIB;
    private record CachedPsd(PsdPreview preview, long size) {}
    private static final LinkedHashMap<String,CachedPsd> psdPreviews = new LinkedHashMap<>(8, .75f, true);
    private static long psdPreviewBytes;

    private static PsdPreview cachedPsd(byte[] hash) {
        synchronized (psdPreviews) {
            var cached = psdPreviews.get(HexFormat.of().formatHex(hash));
            return cached == null ? null : cached.preview;
        }
    }

    private static void cachePsd(PsdPreview preview) {
        // Count strings conservatively together with descriptor, list and reference overhead.
        long size = 128;
        for (var layer : preview.layers) {
            size += 128 + 2L * layer.key.length();
            if (layer.id != null) size += 48 + 2L * layer.id.length();
            for (var name : layer.path) size += 56 + 2L * name.length();
            if (size > PSD_PREVIEW_BUDGET) return;
        }
        synchronized (psdPreviews) {
            String key = HexFormat.of().formatHex(preview.hash);
            if (psdPreviews.containsKey(key)) return;
            psdPreviews.put(key, new CachedPsd(preview, size));
            psdPreviewBytes += size;
            while (psdPreviews.size() > 4 || psdPreviewBytes > PSD_PREVIEW_BUDGET) {
                var entries = psdPreviews.values().iterator();
                psdPreviewBytes -= entries.next().size;
                entries.remove();
            }
        }
    }

    private record PsdSnapshot(Path path, Path copy, byte[] hash, long modified) implements AutoCloseable {
        CLayeredImage readImage() throws IOException {
            try (var stream = new java.io.DataInputStream(Files.newInputStream(copy))) {
                if (stream.readInt() != 0x38425053 || stream.readUnsignedShort() != 1)
                    throw new IllegalArgumentException("Expected a PSD document");
                stream.skipNBytes(6);
                int channels = stream.readUnsignedShort(), height = stream.readInt(), width = stream.readInt();
                int depth = stream.readUnsignedShort();
                if (channels < 1 || channels > 56 || width < 1 || height < 1 || width > 30_000 || height > 30_000
                        || !(depth == 1 || depth == 8 || depth == 16 || depth == 32))
                    throw new IllegalArgumentException("Invalid PSD header dimensions or channel format");
                var runtime = Runtime.getRuntime();
                long available = runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory());
                long canvasBytes = (long) width * height * channels * Math.max(1, depth / 8);
                if (canvasBytes + (long) width * height * 4 + 64 * MIB > available)
                    throw new IllegalArgumentException("PSD canvas exceeds the available editor heap");
            }
            var parsed = com.live2d.graphics.psd.CPsdDocument.a.a(copy.toFile(), false, false);
            String name = path.getFileName().toString();
            var image = new CLayeredImage(parsed, path.toFile(), name.substring(0, name.length() - 4));
            image.setPsdFileLastModified(modified);
            return image;
        }

        @Override public void close() throws IOException { Files.deleteIfExists(copy); }
    }

    private static PsdSnapshot copyPsd(Path path) throws Exception {
        long modified = Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toMillis();
        var digest = MessageDigest.getInstance("SHA-256");
        Path snapshot = Files.createTempFile("cubism-reimport-", ".psd");
        try {
            try (var stream = new DigestInputStream(psdStream(path), digest);
                 var destination = Files.newOutputStream(snapshot, LinkOption.NOFOLLOW_LINKS)) {
                stream.transferTo(destination);
            }
            return new PsdSnapshot(path, snapshot, digest.digest(), modified);
        } catch (Exception | Error error) {
            try { Files.deleteIfExists(snapshot); }
            catch (IOException cleanup) { error.addSuppressed(cleanup); }
            throw error;
        }
    }

    static PsdInput snapshotPsd(Path workspace, Object value) throws Exception {
        try (var snapshot = copyPsd(input(workspace, value, ".psd"))) {
            return new PsdInput(snapshot.path, snapshot.hash, snapshot.readImage());
        }
    }

    static PsdPreview previewPsd(Path workspace, Object value) throws Exception {
        Path path = input(workspace, value, ".psd");
        boolean hasPreviews;
        synchronized (psdPreviews) { hasPreviews = !psdPreviews.isEmpty(); }
        if (hasPreviews) {
            var digest = MessageDigest.getInstance("SHA-256");
            try (var stream = new DigestInputStream(psdStream(path), digest)) {
                stream.transferTo(OutputStream.nullOutputStream());
            }
            var cached = cachedPsd(digest.digest());
            if (cached != null) return cached;
        }
        try (var snapshot = copyPsd(path)) {
            var cached = cachedPsd(snapshot.hash);
            if (cached != null) return cached;
            var image = snapshot.readImage();
            try {
                var preview = new PsdPreview(snapshot.hash, image);
                cachePsd(preview);
                return preview;
            } finally {
                image.dispose();
            }
        }
    }

    private static InputStream psdStream(Path path) throws IOException {
        if (Files.size(path) > PSD_LIMIT) throw new IllegalArgumentException("PSD exceeds the input byte limit");
        return new LimitedInput(Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS), PSD_LIMIT);
    }

    static Object planPsdReimport(CModelingDocument doc, PsdPreview preview, Map<String,Object> request) throws Exception {
        return plan(doc, preview.hash, preview.layers, request).info();
    }

    private static ReimportPlan plan(CModelingDocument doc, byte[] hash,
                                     List<LayerDescriptor> newLayers, Map<String,Object> request) throws Exception {
        var model = doc.getModelSource();
        var previous = sourcePsd(model, request.get("source_psd_guid"));
        var digest = MessageDigest.getInstance("SHA-256");
        digest.update(hash);
        String current = previous.getImage().getGuid().getUuidString();
        var activeLayerIds = new HashSet<com.live2d.type.CLayerGuid>();
        var linkedSources = new HashMap<String,Set<String>>();
        var materialSnapshot = new TreeMap<String,Object>();
        var replacedSources = new HashSet<String>();
        var oldLayers = new ArrayList<HistoryLayer>();
        var manager = model.getTextureManager();
        for (var material : manager.getAllModelImages()) {
            var env = material.getInputFilterEnv();
            if (!env.getHasLayerInputData() || !env.getHasCurrentImageGuid()) continue;
            var selector = env.getLayerInputData();
            var active = env.getCurrentImageGuid();
            var inputs = selector.get(active);
            if (inputs == null) continue;
            var sources = selector.getImageToLayerInput().keySet().stream()
                .map(id -> id.getUuidString()).sorted().toList();
            for (String source : sources) linkedSources.computeIfAbsent(source, ignored -> new HashSet<>()).addAll(sources);
            var layerIds = inputs.stream().map(input -> input.getLayer().getGuid()).toList();
            activeLayerIds.addAll(layerIds);
            materialSnapshot.put(material.getGuid().getUuidString(),
                map("active", active.getUuidString(), "sources", sources,
                    "layers", layerIds.stream().map(id -> id.getUuidString()).toList()));
        }
        var provenSources = new HashSet<String>();
        var visit = new ArrayDeque<String>();
        visit.add(current);
        while (!visit.isEmpty()) {
            String source = visit.removeFirst();
            if (provenSources.add(source)) visit.addAll(linkedSources.getOrDefault(source, Set.of()));
        }
        for (var raw : manager.getRawImages()) {
            String source = raw.getImage().getGuid().getUuidString();
            if (raw.isReplaced()) replacedSources.add(source);
            for (var row : layers(raw.getImage())) {
                if (source.equals(current) || activeLayerIds.contains(row.layer.getGuid()))
                    oldLayers.add(new HistoryLayer(source, source.equals(current) ? row.key : source + ":" + row.key, row));
            }
        }
        var proven = oldLayers.stream().filter(layer -> provenSources.contains(layer.source)).toList();
        var unproven = oldLayers.stream()
            .filter(layer -> !provenSources.contains(layer.source) && replacedSources.contains(layer.source)).toList();
        var explicit = (Map<?,?>) request.get("layer_map");
        var matches = new ArrayList<Match>();
        var added = new ArrayList<LayerDescriptor>();
        var conflicts = new ArrayList<Object>();
        var used = new HashSet<HistoryLayer>();
        var explicitlyMatched = new HashSet<String>();
        var incomingKeys = new HashSet<String>();
        for (var row : newLayers) incomingKeys.add(row.key);
        for (Object key : explicit.keySet())
            if (!incomingKeys.contains(key)) throw new IllegalArgumentException("Unknown incoming layer key: " + key);
        var historyKeys = new HashMap<String,HistoryLayer>();
        for (var row : oldLayers) {
            historyKeys.putIfAbsent(row.key, row);
            historyKeys.putIfAbsent(row.source + ":" + row.row.key, row);
        }
        for (var newRow : newLayers) {
            if (!explicit.containsKey(newRow.key)) continue;
            explicitlyMatched.add(newRow.key);
            Object target = explicit.get(newRow.key);
            if ("new".equals(target)) {
                added.add(newRow);
            } else {
                var oldRow = historyKeys.get(target);
                if (oldRow == null) throw new IllegalArgumentException("Unknown existing layer key: " + target);
                if (!used.add(oldRow)) throw new IllegalArgumentException("Two explicit mappings use the same existing layer");
                matches.add(new Match(oldRow, newRow));
            }
        }
        var provenIndex = new LayerIndex(proven);
        var uncertainIndex = new LayerIndex(unproven);
        for (var newRow : newLayers) {
            if (explicitlyMatched.contains(newRow.key)) continue;
            var candidates = provenIndex.match(newRow);
            if (candidates.isEmpty()) {
                var uncertain = uncertainIndex.match(newRow);
                if (uncertain.isEmpty()) added.add(newRow);
                else conflicts.add(map("incoming", newRow.info(), "reason", "unverified_psd_source",
                    "existing_candidates", uncertain.stream().map(HistoryLayer::info).toList()));
            } else if (candidates.size() == 1 && used.add(candidates.get(0))) {
                matches.add(new Match(candidates.get(0), newRow));
            } else {
                conflicts.add(map("incoming", newRow.info(), "existing_candidates", candidates.stream().map(HistoryLayer::info).toList()));
            }
        }
        var missing = proven.stream().filter(row -> !used.contains(row)).toList();
        var modelState = map("document", doc.getDocumentUID(), "modified", doc.getLastModifiedTime(), "undo", doc.getUndoManager().getCurrentPos(),
            "source", current, "materials", materialSnapshot, "layers", oldLayers.stream().map(HistoryLayer::info).toList(),
            "matches", matches.stream().map(Match::info).toList(), "additions", added.stream().map(LayerDescriptor::info).toList(),
            "conflicts", conflicts);
        digest.update(org.json.simple.JSONValue.toJSONString(modelState).getBytes(StandardCharsets.UTF_8));
        return new ReimportPlan(HexFormat.of().formatHex(digest.digest()), previous, matches, added, missing, conflicts);
    }

    private static final class LayerIndex {
        private final Map<String,List<HistoryLayer>> ids = new HashMap<>();
        private final Map<List<String>,List<HistoryLayer>> paths = new HashMap<>();

        LayerIndex(List<HistoryLayer> layers) {
            for (var layer : layers) {
                String id = layer.row.id();
                if (id != null && !id.isBlank() && !"0".equals(id))
                    ids.computeIfAbsent(id, ignored -> new ArrayList<>()).add(layer);
                paths.computeIfAbsent(layer.row.path, ignored -> new ArrayList<>()).add(layer);
            }
        }

        List<HistoryLayer> match(LayerDescriptor incoming) {
            var sameId = ids.get(incoming.id());
            return sameId == null ? paths.getOrDefault(incoming.path, List.of()) : sameId;
        }
    }

    static Object reimportPsd(CModelingDocument doc, PsdInput input, Map<String,Object> request) throws Exception {
        var incoming = input.image;
        var rows = layers(incoming);
        ReimportPlan plan;
        try {
            plan = plan(doc, input.hash, rows.stream().map(LayerRow::descriptor).toList(), request);
            if (!plan.id.equals(request.get("plan_id"))) throw new IllegalArgumentException("PSD plan is stale; run preflight again");
            if (!plan.conflicts.isEmpty()) throw new IllegalArgumentException("Resolve PSD layer conflicts with explicit mappings first");
        } catch (Exception | Error error) {
            incoming.dispose();
            throw error;
        }
        var source = doc.getModelSource();
        var manager = source.getTextureManager();
        var newGuid = incoming.getGuid();
        var byKey = new HashMap<String,CLayer>();
        for (var row : rows) byKey.put(row.key, row.layer);
        var replacements = new HashMap<com.live2d.type.CLayerGuid,CLayer>();
        for (var match : plan.matches) replacements.put(match.oldLayer.row.layer.getGuid(), byKey.get(match.incoming.key));
        var undo = new GroupUndo("Native bridge: reimport PSD");
        List<String> changed = new ArrayList<>();
        try {
            var wrapper = new LayeredImageWrapper(incoming, System.currentTimeMillis(), incoming.getPsdFileLastModified(), false);
            undo.plusAssign(manager.getHandler().a(wrapper, 0));
            boolean wasReplaced = plan.previous.isReplaced();
            // The pinned build exposes a synthetic Kotlin setter to reflection.
            var setReplaced = LayeredImageWrapper.class.getMethod("setReplaced", boolean.class);
            undo.plusAssign(new LambdaUndo<>("Mark previous PSD revision", plan.previous,
                edit -> markPsdRevision(setReplaced, plan.previous, true),
                edit -> markPsdRevision(setReplaced, plan.previous, wasReplaced), null));
            for (var material : List.copyOf(manager.getAllModelImages())) {
                var env = material.getInputFilterEnv();
                if (!env.getHasLayerInputData() || !env.getHasCurrentImageGuid()) continue;
                var selector = env.getLayerInputData();
                var active = env.getCurrentImageGuid();
                var oldInputs = selector.get(active);
                if (oldInputs == null || oldInputs.stream().noneMatch(entry -> replacements.containsKey(entry.getLayer().getGuid())))
                    continue;
                var inputs = oldInputs.stream().map(entry -> {
                    var replacement = replacements.get(entry.getLayer().getGuid());
                    return replacement == null ? entry : new CLayerInputData(replacement, new CAffine(entry.getAffine()), entry.getClippingOnTexturePx());
                }).toList();
                undo.plusAssign(new LambdaUndo<>("Replace PSD layer selection", selector,
                    edit -> { selector.put(newGuid, inputs); env.setCurrentImageGuid(newGuid); material.reset(); return Unit.INSTANCE; },
                    edit -> { selector.remove(newGuid); env.setCurrentImageGuid(active); material.reset(); return Unit.INSTANCE; }, null));
                changed.add(material.getGuid().getUuidString());
            }
            if (!plan.added.isEmpty()) {
                var group = CModelImageGroup.Companion.a(incoming.getName(), newGuid);
                undo.plusAssign(manager.getHandler().a(group, 0));
                Set<ACLayerEntry> skip = new HashSet<>();
                for (var match : plan.matches) skip.add(byKey.get(match.incoming.key));
                CEPsdImport_Import.a.a(source, incoming, incoming.getName(), skip, group,
                    source.getHandler().c(), psdOption(), undo);
            }
            refreshTextures(source);
        } catch (Exception | Error error) {
            undo.undo();
            refreshTextures(source);
            refresh(doc);
            throw error;
        }
        undo.addUndoRedoListener(event -> { refreshTextures(source); return Unit.INSTANCE; });
        finishEdit(doc, undo);
        var result = plan.info();
        result.put("new_source_psd_guid", newGuid.getUuidString());
        result.put("updated_material_guids", changed);
        result.put("layers", layerMaterials(source, incoming));
        return result;
    }

    private static Unit markPsdRevision(java.lang.reflect.Method setter, LayeredImageWrapper image, boolean replaced) {
        try {
            setter.invoke(image, replaced);
            return Unit.INSTANCE;
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Could not update the PSD revision marker", error);
        }
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    static Object nativeEditionChecks() throws ReflectiveOperationException {
        return Class.forName("com.live2d.cubism.view.b.a").getField("a").get(null);
    }

    static Object saveModel(CModelingDocument doc, Path workspace, Path path) throws Exception {
        var source = doc.getModelSource();
        Object validator = nativeEditionChecks();
        Class<?> checks = validator.getClass();
        // A null prompt suppresses the native warning while preserving the native edition check.
        if ((boolean) checks.getMethod("a", CModelSource.class, String.class).invoke(validator, source, null))
            return saved(path, false, doc.getFile(), doc.isModifiedAfterSaving(), "native_edit_restriction");
        return saveNew(workspace, path, () -> {
            if (source.getTextureManager().getHandler().b().isEmpty())
                return saved(path, doc.saveDocument(path.toFile(), false), doc.getFile(), doc.isModifiedAfterSaving(), null);
            // Keep historical PSD sources and call the normal native save callback.
            var constructor = Class.forName("com.live2d.cubism.doc.modeling.b")
                .getDeclaredConstructor(CModelingDocument.class, java.io.File.class, boolean.class);
            constructor.setAccessible(true);
            var callback = (kotlin.jvm.functions.Function1) constructor.newInstance(doc, path.toFile(), false);
            com.live2d.util.ak.a.b(callback);
            doc.getCompletePack().updateProject();
            doc.getCompletePack().repaintCanvas(com.live2d.cubism.CEUpdateManager.b.a);
            return saved(path, true, doc.getFile(), doc.isModifiedAfterSaving(), null);
        });
    }

    record PhysicsExport(String json, int sourceGroupCount) {}

    static PhysicsExport preparePhysics(CModelingDocument doc) throws Exception {
        var source = doc.getModelSource();
        var settings = source.getPhysicsSettingsSourceSet();
        var verified = settings.createVerifiedSettingSet(source, false);
        var serializer = Class.forName("com.live2d.cubism.doc.gameData.a.a");
        String json = (String) serializer.getMethod("a", CModelSource.class, verified.getClass())
            .invoke(serializer.getConstructor().newInstance(), source, verified);
        return new PhysicsExport(json, settings.getSources().size());
    }

    static Object writePhysics(PhysicsExport export, Path workspace, Path path) throws IOException {
        if (!(org.json.simple.JSONValue.parse(export.json) instanceof Map<?,?> result))
            throw new IllegalStateException("Cubism did not generate a valid physics export");
        writeNew(workspace, path, export.json);
        return map("path", path.toString(), "groups", result.get("PhysicsSettings"),
            "source_group_count", export.sourceGroupCount, "bytes", Files.size(path));
    }

    enum RuntimeFormat {
        SDK_50("5.0", CModelExportSettingDialogData.FormatVersion.VERSION_50),
        SDK_53("5.3", CModelExportSettingDialogData.FormatVersion.VERSION_53);

        final String version;
        final int mocVersion;
        final CModelExportSettingDialogData.FormatVersion nativeFormat;

        RuntimeFormat(String version, CModelExportSettingDialogData.FormatVersion nativeFormat) {
            this.version = version;
            this.mocVersion = nativeFormat.a().a();
            this.nativeFormat = nativeFormat;
        }

        static RuntimeFormat from(Map<String,Object> request) {
            Object target = request.getOrDefault("target_version", "5.3");
            for (var format : values()) if (format.version.equals(target)) return format;
            throw new IllegalArgumentException("Unsupported SDK target: " + target);
        }
    }

    record RuntimeExport(String name, RuntimeFormat format, List<String> artPathWarnings, RuntimeAssets assets, List<?> files) {}

    record RuntimeCheck(String name, RuntimeFormat format, String revision, Set<String> parameters, Set<String> parts,
                        List<String> blockers, List<String> warnings, List<Map<String,Object>> compatibility) {}

    static RuntimeCheck runtimeCheck(CModelingDocument doc, Map<String,Object> request, boolean preflight) {
        checkRevision(doc, request);
        String name = request.get("name") == null ? doc.getModelSource().getName() : nonblank(request.get("name"), "name");
        if (!preflight) requireBasename(name);
        var source = doc.getModelSource();
        var format = RuntimeFormat.from(request);
        var compatibility = new ArrayList<Map<String,Object>>();
        var blockers = runtimeBlockers(source, format, compatibility);
        var artPathWarnings = omittedArtPaths(source, compatibility);
        if (preflight || "export_runtime_package".equals(request.get("operation"))) blockers.addAll(artPathWarnings);
        if (!preflight && !blockers.isEmpty()) throw new IllegalArgumentException("Runtime preflight failed: " + blockers);
        var parts = new HashSet<String>();
        for (var part : source.getAllParts()) parts.add(part.getId().toString());
        return new RuntimeCheck(name, format, revision(doc), parameterIds(source), Set.copyOf(parts),
            List.copyOf(blockers), List.copyOf(artPathWarnings), List.copyOf(compatibility));
    }

    static RuntimeExport prepareRuntime(CModelingDocument doc, RuntimeCheck check, RuntimeAssets assets) throws Exception {
        if (!check.revision.equals(revision(doc))) throw new IllegalArgumentException("Document revision changed; inspect the document before retrying");
        var source = doc.getModelSource();
        String name = check.name;
        var options = new CModelExportSettingDialogData();
        options.setVersion(check.format.nativeFormat);
        var exporter = new com.live2d.cubism.doc.model.exporter.w();
        var mocSettings = options.toMocSetting();
        var info = source.getModelInfo();
        mocSettings.setPixelsPerUnit(info.getPixelsPerUnit());
        mocSettings.setOriginX(info.getOriginInPixels().getX());
        mocSettings.setOriginY(info.getOriginInPixels().getY());
        exporter.a(mocSettings);
        var context = new com.live2d.core.a();
        var exportSource = context.a(() -> source.deepCopy(context));
        try {
            exportSource.setup();
            rebuildAtlasInputs(exportSource);
            exportSource.getTextureManager().changeModelTextureInput_toAtlas();
            var result = exporter.a(exportSource, null);
            if (result.b().isEmpty())
                throw new IOException("Cubism produced no atlas textures for " + exportSource.getAllArtMeshes().stream()
                    .map(mesh -> mesh.getId() + ":" + (mesh.getTextureInputExtension().getTextureAtlasInput() != null)).toList());
            var companion = com.live2d.cubism.doc.model.exporter.b.a;
            var exportVariant = Class.forName("com.live2d.cubism.doc.model.exporter.b$b");
            var standardField = exportVariant.getDeclaredField("a");
            standardField.setAccessible(true);
            var standard = standardField.get(null);
            var packageFiles = companion.getClass().getDeclaredMethod("a", String.class, CModelSource.class, dD.class,
                CModelJsonFormat.class, int.class, boolean.class, boolean.class, boolean.class, boolean.class,
                boolean.class, boolean.class, boolean.class, exportVariant);
            packageFiles.setAccessible(true);
            var files = (List<?>) packageFiles.invoke(companion, name, source, result, options.getVersion().b(),
                options.getExportTextureScale(), assets.physics == null, true, false, true, true, false, true, standard);
            return new RuntimeExport(name, check.format, check.warnings, assets, List.copyOf(files));
        } finally { exportSource.dispose(); }
    }

    static Object writeRuntime(RuntimeExport export, Path workspace, Path destination, long deadline) throws Exception {
        try (var guard = prepareOutput(workspace, destination)) {
            return writeRuntime(export, destination, deadline);
        }
    }

    private static Object writeRuntime(RuntimeExport export, Path destination, long deadline) throws Exception {
        String name = export.name;
        var assets = export.assets;
        requireBasename(name);
        Path staging = Files.createTempDirectory(destination.getParent(), ".cubism-export-");
        var manifest = new ArrayList<Map<String,Object>>();
        try {
            for (var entry : export.files) {
                var pair = (kotlin.Pair<?,?>) entry;
                Path file = packagePath(staging, (String) pair.getFirst());
                byte[] bytes = (byte[]) pair.getSecond();
                Files.createDirectories(file.getParent());
                Files.write(file, bytes, StandardOpenOption.CREATE_NEW);
            }
            Path model = staging.resolve(name + ".model3.json");
            if (!(org.json.simple.JSONValue.parse(readJsonText(model)) instanceof Map<?,?> root)
                    || !(root.get("FileReferences") instanceof Map<?,?> references))
                throw new IOException("Native export has no valid Model3 file references");
            if (!(references.get("Moc") instanceof String moc) || !(references.get("Textures") instanceof List<?> textures) || textures.isEmpty())
                throw new IOException("Native export is missing the MOC3 or atlas textures: " + references.keySet());
            if (!assets.files.isEmpty()) {
                for (var item : assets.files.entrySet()) {
                    var file = packagePath(staging, item.getKey());
                    Files.createDirectories(file.getParent());
                    Files.write(file, item.getValue(), StandardOpenOption.CREATE_NEW);
                }
                var outputReferences = new LinkedHashMap<String,Object>();
                references.forEach((key, value) -> outputReferences.put((String) key, value));
                if (!assets.motions.isEmpty()) outputReferences.put("Motions", assets.motions);
                if (!assets.expressions.isEmpty()) outputReferences.put("Expressions", assets.expressions);
                if (assets.physics != null) outputReferences.put("Physics", assets.physics);
                var modelJson = new LinkedHashMap<String,Object>();
                root.forEach((key, value) -> modelJson.put((String) key, value));
                modelJson.put("FileReferences", outputReferences);
                Files.writeString(model, org.json.simple.JSONValue.toJSONString(modelJson), StandardCharsets.UTF_8);
                verifyExportReferences(staging, outputReferences);
            } else verifyExportReferences(staging, references);
            try (var stream = Files.newInputStream(packagePath(staging, moc), LinkOption.NOFOLLOW_LINKS)) {
                if (!Arrays.equals(stream.readNBytes(4), new byte[]{'M', 'O', 'C', '3'}))
                    throw new IOException("Native export has an invalid MOC3 header");
                int version = stream.read();
                if (version != export.format.mocVersion)
                    throw new IOException("Native MOC version " + version + " differs from requested SDK format " + export.format.version);
            }
            try (var paths = Files.walk(staging)) {
                for (var file : paths.filter(Files::isRegularFile).sorted().toList())
                    manifest.add(map("path", staging.relativize(file).toString().replace('\\', '/'), "bytes", Files.size(file)));
            }
            if (deadline != 0 && deadline - System.nanoTime() <= 0)
                throw new IOException("Export timed out before publishing. Retry with execution=job.");
            publishDirectory(staging, destination);
        } finally { removeStaging(staging); }
        var resultInfo = map("directory", destination.toString(), "model3", destination.resolve(name + ".model3.json").toString(),
            "files", manifest, "sdk_version", export.format.version, "moc_version", export.format.mocVersion);
        if (!export.artPathWarnings.isEmpty()) resultInfo.put("warnings", export.artPathWarnings);
        return resultInfo;
    }

    static Object preflightRuntime(RuntimeCheck check, RuntimeAssets assets, List<Map<String,Object>> diagnostics) {
        var blockers = new ArrayList<>(check.blockers);
        for (var diagnostic : diagnostics) blockers.add((String) diagnostic.get("message"));
        var result = map("sdk_version", check.format.version, "ready", blockers.isEmpty(), "blockers", blockers,
            "attachments", List.copyOf(assets.files.keySet()), "diagnostics", diagnostics);
        if (!check.compatibility.isEmpty()) result.put("compatibility", check.compatibility);
        return result;
    }

    static Set<String> parameterIds(CModelSource source) {
        var parameters = new HashSet<String>();
        for (var parameter : source.getAllParameters()) parameters.add(parameter.getId().toString());
        return Set.copyOf(parameters);
    }

    static Object exportExpression(Set<String> parameters, Path workspace, Path path, Map<String,Object> request) throws IOException {
        var values = new ArrayList<Object>();
        for (Object value : (List<?>) request.get("parameters")) {
            var row = (Map<?,?>) value;
            if (row.get("blend") == null) throw new IllegalArgumentException("Specify an expression blend mode");
            values.add(map("Id", row.get("id"), "Value", row.get("value"), "Blend", row.get("blend")));
        }
        if (values.isEmpty()) throw new IllegalArgumentException("Provide at least one expression parameter");
        double fadeIn = expressionFade(request.get("fade_in_seconds"));
        double fadeOut = expressionFade(request.get("fade_out_seconds"));
        var data = map("Type", "Live2D Expression", "FadeInTime", fadeIn, "FadeOutTime", fadeOut, "Parameters", values);
        new NativeBridgeSdk(path, parameters, Set.of()).expression(data);
        writeNew(workspace, path, org.json.simple.JSONValue.toJSONString(data));
        return map("path", path.toString(), "parameter_count", values.size(), "fade_in_seconds", fadeIn, "fade_out_seconds", fadeOut);
    }

    private static double expressionFade(Object value) {
        if (!(value instanceof Number number) || !Float.isFinite(number.floatValue()) || number.doubleValue() < 0)
            throw new IllegalArgumentException("Expression fade time must be finite and non-negative");
        return number.doubleValue();
    }

    private static List<String> omittedArtPaths(CModelSource source, List<Map<String,Object>> compatibility) {
        var paths = source.getAllArtPaths();
        if (paths.isEmpty()) return List.of();
        var masks = new HashSet<com.live2d.type.CDrawableGuid>();
        for (var drawable : source.getDrawableSourceSet().getSources()) {
            if (drawable.isVisibleInHierarchy()) masks.addAll(drawable.getClipGuidList());
        }
        for (var part : source.getAllParts()) {
            if (part.getUseOffscreen() && part.isVisibleInHierarchy()) masks.addAll(part.getClipGuidList());
        }
        // The pinned SDK exporter removes ArtPath sources before writing the MOC.
        return paths.stream().filter(path -> path.isVisibleInHierarchy() || masks.contains(path.getGuid()))
            .map(path -> {
                String message = "Cubism SDK export omits ArtPath " + path.getId() + " (" + path.getLocalName() + ")";
                compatibility.add(map("object_guid", path.getGuid().getUuidString(), "feature", "art_path", "message", message));
                return message;
            }).toList();
    }

    private static List<String> runtimeBlockers(CModelSource source, RuntimeFormat format,
                                                List<Map<String,Object>> compatibility) {
        var blockers = new ArrayList<String>();
        var atlases = source.getTextureManager().getTextureAtlases();
        if (atlases.isEmpty()) blockers.add("Create and populate a texture atlas before exporting");
        var placed = new HashSet<com.live2d.type.CModelImageGuid>();
        var pageIds = new HashSet<com.live2d.type.CTextureAtlasGuid>();
        var materials = atlasMaterials(source);
        for (var page : atlases) {
            try { validateAtlas(materials, page); }
            catch (IllegalArgumentException error) { blockers.add(page.getName() + ": " + error.getMessage()); }
            for (var entry : page.getModelImages()) placed.add(entry.getModelImageGuid());
            pageIds.add(page.getGuid());
        }
        var drawableIds = new HashSet<com.live2d.type.CDrawableGuid>();
        for (var drawable : source.getDrawableSourceSet().getSources()) drawableIds.add(drawable.getGuid());
        for (var drawable : source.getDrawableSourceSet().getSources()) {
            for (var mask : NativeBridgeModel.masks(drawable)) {
                if (!drawableIds.contains(mask)) {
                    String message = "Missing clipping reference on " + drawable.getId() + ": " + mask.getUuidString();
                    blockers.add(message);
                    compatibility.add(map("object_guid", drawable.getGuid().getUuidString(), "feature", "clipping",
                        "mask_guid", mask.getUuidString(), "message", message));
                }
            }
        }
        for (var part : source.getAllParts()) {
            if (format == RuntimeFormat.SDK_50 && part.getUseOffscreen()) {
                String message = "Offscreen part requires SDK 5.3: " + part.getId();
                blockers.add(message);
                compatibility.add(map("object_guid", part.getGuid().getUuidString(), "feature", "offscreen",
                    "required_format", "5.3", "message", message));
            }
            for (var mask : NativeBridgeModel.masks(part)) {
                if (!drawableIds.contains(mask)) {
                    String message = "Missing clipping reference on part " + part.getId();
                    blockers.add(message);
                    compatibility.add(map("object_guid", part.getGuid().getUuidString(), "feature", "clipping",
                        "mask_guid", mask.getUuidString(), "message", message));
                }
            }
        }
        for (var mesh : source.getAllArtMeshes()) {
            var blendMode = mesh.getColorComposition();
            if (format == RuntimeFormat.SDK_50 && switch (blendMode) {
                case NORMAL, ADD, MULTIPLY -> false;
                default -> true;
            }) {
                String message = "ArtMesh blend mode " + blendMode.name() + " requires SDK 5.3: " + mesh.getId();
                blockers.add(message);
                compatibility.add(map("object_guid", mesh.getGuid().getUuidString(), "feature", "blend_mode",
                    "value", blendMode.name(), "required_format", "5.3", "message", message));
            }
            var material = mesh.getTextureInputExtension().getModelImageInput();
            if (material == null ? mesh.getTextureInputExtension().getTextureInputs().stream()
                    .noneMatch(input -> input instanceof CTextureInput_TextureAtlasRegion region && pageIds.contains(region.getTextureAtlasGuid()))
                    : !placed.contains(material.getModelImageGuid()))
                blockers.add("ArtMesh material has no atlas placement: " + mesh.getId());
        }
        return blockers;
    }

    record PhysicsPreflightInput(Path path, Object parsed) {}

    static Object preflightPhysics(CModelSource source, PhysicsPreflightInput input, boolean replace) {
        var blockers = new ArrayList<Object>();
        Path path = input.path;
        if (!(input.parsed instanceof Map<?,?> data))
            throw new NativeBridgeSdk.InvalidAttachment(path, "$", "Invalid JSON attachment");
        var parameters = new HashSet<String>();
        for (var parameter : source.getAllParameters()) parameters.add(parameter.getId().toString());
        try { new NativeBridgeSdk(path, parameters, Set.of()).physics(data); }
        catch (NativeBridgeSdk.InvalidAttachment error) { blockers.add(error.diagnostic()); }
        var missing = new LinkedHashSet<String>();
        var names = new LinkedHashSet<String>();
        var existing = source.getPhysicsSettingsSourceSet().getSources();
        if (data.get("PhysicsDictionary") instanceof List<?> rows) {
            var existingIds = existing.stream().map(group -> group.getId().toString()).collect(java.util.stream.Collectors.toSet());
            var existingNames = existing.stream().map(group -> group.getName()).collect(java.util.stream.Collectors.toSet());
            for (Object value : rows) if (value instanceof Map<?,?> row
                    && (existingIds.contains(row.get("Id")) || existingNames.contains(row.get("Name"))))
                names.add(String.valueOf(row.get("Name")));
        }
        if (data.get("PhysicsSettings") instanceof List<?> rows) for (Object value : rows) {
            if (!(value instanceof Map<?,?> row)) continue;
            collectMissingPhysics(row.get("Input"), "Source", parameters, missing);
            collectMissingPhysics(row.get("Output"), "Destination", parameters, missing);
        }
        if (!existing.isEmpty() && !replace)
            blockers.add(map("field", "replace", "message", "Existing physics groups: explicit replace required"));
        return map("ready", blockers.isEmpty(), "blockers", blockers, "missing_parameter_ids", missing.stream().toList(),
            "conflicting_groups", names.stream().toList(), "replaced_group_guids",
            replace ? existing.stream().map(group -> group.getGuid().getUuidString()).toList() : List.of());
    }

    private static void collectMissingPhysics(Object value, String kind, Set<String> known, Set<String> missing) {
        if (value instanceof List<?> rows) for (Object item : rows)
            if (item instanceof Map<?,?> row && row.get(kind) instanceof Map<?,?> ref
                    && ref.get("Id") instanceof String id && !known.contains(id)) missing.add(id);
    }

    record RuntimeAssets(Map<String,byte[]> files, Map<String,List<Object>> motions, List<Object> expressions, String physics) {}

    static RuntimeAssets runtimeAssets(RuntimeCheck check, Path workspace, Map<String,Object> request,
                                       List<Map<String,Object>> diagnostics) {
        var files = new LinkedHashMap<String,byte[]>();
        var motions = new LinkedHashMap<String,List<Object>>();
        var expressions = new ArrayList<Object>();
        var names = new HashSet<String>();
        var fileNames = new TreeMap<String,String>(String.CASE_INSENSITIVE_ORDER);
        var snapshots = new AttachmentSnapshots(check.parameters, check.parts);
        for (var value : (List<?>) request.getOrDefault("motions", List.of())) {
            var row = (Map<?,?>) value;
            try {
                String group = nonblank(row.get("group"), "motion group");
                var path = input(workspace, row.get("path"), ".motion3.json");
                var bytes = snapshots.read(path, AttachmentType.MOTION);
                String file = addAttachment(files, fileNames, "motions", path, bytes);
                motions.computeIfAbsent(group, ignored -> new ArrayList<>()).add(map("File", file));
            } catch (IOException | IllegalArgumentException error) {
                diagnostics.add(attachmentError(row.get("path"), error));
            }
        }
        for (var value : (List<?>) request.getOrDefault("expressions", List.of())) {
            var row = (Map<?,?>) value;
            try {
                String name = nonblank(row.get("name"), "expression name");
                if (!names.add(name.toLowerCase(Locale.ROOT))) throw new IllegalArgumentException("Duplicate expression name: " + name);
                var path = input(workspace, row.get("path"), ".exp3.json");
                var bytes = snapshots.read(path, AttachmentType.EXPRESSION);
                expressions.add(map("Name", name, "File", addAttachment(files, fileNames, "expressions", path, bytes)));
            } catch (IOException | IllegalArgumentException error) {
                diagnostics.add(attachmentError(row.get("path"), error));
            }
        }
        String physics = null;
        if (request.get("physics_path") != null) {
            try {
                var path = input(workspace, request.get("physics_path"), ".physics3.json");
                var bytes = snapshots.read(path, AttachmentType.PHYSICS);
                physics = addAttachment(files, fileNames, "physics", path, bytes);
            } catch (IOException | IllegalArgumentException error) {
                diagnostics.add(attachmentError(request.get("physics_path"), error));
            }
        }
        return new RuntimeAssets(files, motions, expressions, physics);
    }

    private static Map<String,Object> attachmentError(Object file, Exception error) {
        if (error instanceof NativeBridgeSdk.InvalidAttachment invalid) return invalid.diagnostic();
        return map("file", file, "field", "$", "message", error.getMessage());
    }

    private enum AttachmentType { MOTION, EXPRESSION, PHYSICS }

    private record AttachmentKey(Path path, AttachmentType type) {}

    private static final class AttachmentSnapshots {
        private int remaining = ATTACHMENT_LIMIT;
        private final Set<String> parameters;
        private final Set<String> parts;
        private final Map<AttachmentKey,byte[]> validated = new HashMap<>();
        private final Map<AttachmentKey,Exception> invalid = new HashMap<>();

        AttachmentSnapshots(Set<String> parameters, Set<String> parts) {
            this.parameters = parameters;
            this.parts = parts;
        }

        byte[] read(Path path, AttachmentType type) throws IOException {
            var key = new AttachmentKey(path, type);
            var cached = validated.get(key);
            if (cached != null) return cached;
            var failure = invalid.get(key);
            if (failure instanceof IOException error) throw error;
            if (failure instanceof IllegalArgumentException error) throw error;
            try {
                byte[] bytes = readJsonBytes(path, Math.min(JSON_LIMIT, remaining));
                remaining -= bytes.length;
                var data = parse(path, bytes);
                var sdk = new NativeBridgeSdk(path, parameters, parts);
                switch (type) {
                    case MOTION -> sdk.motion(data);
                    case EXPRESSION -> sdk.expression(data);
                    case PHYSICS -> sdk.physics(data);
                }
                validated.put(key, bytes);
                return bytes;
            } catch (IOException | IllegalArgumentException error) {
                invalid.put(key, error);
                throw error;
            }
        }

        private static Map<?,?> parse(Path path, byte[] bytes) throws IOException {
            Object parsed;
            try {
                parsed = new JSONParser().parse(decodeJsonText(bytes), new ContainerFactory() {
                    @Override public Map<String,Object> createObjectContainer() {
                        return new LinkedHashMap<>() {
                            @Override public Object put(String key, Object value) {
                                if (containsKey(key))
                                    throw new NativeBridgeSdk.InvalidAttachment(path, "$", "Duplicate JSON key: " + key);
                                return super.put(key, value);
                            }
                        };
                    }

                    @Override public List<Object> creatArrayContainer() { return new ArrayList<>(); }
                });
            } catch (ParseException | NumberFormatException error) {
                throw new NativeBridgeSdk.InvalidAttachment(path, "$", "Invalid JSON attachment");
            }
            if (!(parsed instanceof Map<?,?> data))
                throw new NativeBridgeSdk.InvalidAttachment(path, "$", "Invalid JSON attachment");
            return data;
        }
    }

    private static String addAttachment(Map<String,byte[]> files, Map<String,String> names, String folder, Path path, byte[] bytes) {
        String basename = path.getFileName().toString();
        requireBasename(basename);
        String file = folder + "/" + basename;
        var existing = names.putIfAbsent(file, file);
        if (existing != null) {
            if (existing.equals(file) && Arrays.equals(files.get(existing), bytes)) return file;
            throw new IllegalArgumentException("Attachment file name conflict: " + file);
        }
        files.put(file, bytes);
        return file;
    }

    static void removeStaging(Path staging) throws IOException {
        if (Files.isDirectory(staging, LinkOption.NOFOLLOW_LINKS)) {
            try (var paths = Files.walk(staging)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }

    static void publishDirectory(Path staging, Path destination) throws IOException, InterruptedException {
        for (int attempt = 0; ; attempt++) {
            try {
                Files.move(staging, destination);
                return;
            } catch (AccessDeniedException error) {
                // Windows file scanners can briefly hold the new directory open.
                if (attempt == 4 || Files.exists(destination, LinkOption.NOFOLLOW_LINKS)
                    || !Files.isDirectory(staging, LinkOption.NOFOLLOW_LINKS)) throw error;
                Thread.sleep(75);
            }
        }
    }

    private static void verifyExportReferences(Path directory, Map<?,?> references) throws IOException {
        for (var entry : references.entrySet()) {
            if (entry.getValue() instanceof String path) verifyReference(directory, path);
            if ("Textures".equals(entry.getKey()) && entry.getValue() instanceof List<?> textures)
                for (var texture : textures) verifyReference(directory, (String) texture);
            if ("Expressions".equals(entry.getKey()) && entry.getValue() instanceof List<?> expressions)
                for (var expression : expressions) verifyReference(directory, (String) ((Map<?,?>) expression).get("File"));
            if ("Motions".equals(entry.getKey()) && entry.getValue() instanceof Map<?,?> groups) {
                for (var group : groups.values())
                    for (var motion : (List<?>) group) {
                        var fields = (Map<?,?>) motion;
                        verifyReference(directory, (String) fields.get("File"));
                        if (fields.get("Sound") instanceof String sound) verifyReference(directory, sound);
                    }
            }
        }
    }

    private static void verifyReference(Path directory, String reference) throws IOException {
        var path = packagePath(directory, reference);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Missing native file reference: " + reference);
    }

    private static Path packagePath(Path directory, String member) throws IOException {
        if (member == null) throw new IOException("Native package member path is missing");
        try {
            Path relative = directory.getFileSystem().getPath(member);
            if (relative.getRoot() != null) throw new IllegalArgumentException();
            for (var part : relative) requireBasename(part.toString());
            Path target = directory.resolve(relative);
            if (target.equals(directory) || !target.startsWith(directory)) throw new IllegalArgumentException();
            return target;
        } catch (IllegalArgumentException error) {
            throw new IOException("Unsafe native package member path: " + member, error);
        }
    }

    static Object editAtlas(CModelingDocument doc, Map<String,Object> request) throws Exception {
        var source = doc.getModelSource();
        String action = (String) request.get("action");
        if ("inspect".equals(action)) return atlasInfo(source);
        var manager = source.getTextureManager();
        var materialsByGuid = atlasMaterials(source);
        var pagesByGuid = new LinkedHashMap<String,CTextureAtlas>();
        for (var page : manager.getTextureAtlases()) pagesByGuid.put(page.getGuid().getUuidString(), page);
        var placements = new ArrayList<AtlasPlacement>();
        boolean preflight = Boolean.TRUE.equals(request.get("preflight"));
        if (preflight && !Set.of("place", "resize_page").contains(action))
            throw new IllegalArgumentException("Atlas preflight applies to place and resize_page");
        if ("place".equals(action)) {
            var seen = new HashSet<String>();
            for (Object item : (List<?>) request.get("placements")) {
                var row = (Map<?,?>) item;
                var material = requireAtlasItem(materialsByGuid, row.get("material_guid"), "material_guid");
                var page = requireAtlasItem(pagesByGuid, row.get("page_guid"), "page_guid");
                if (!seen.add(material.getGuid().getUuidString()))
                    throw new IllegalArgumentException("Material appears twice in placements");
                placements.add(new AtlasPlacement(material, page, placementTransform(material, row)));
            }
            if (placements.isEmpty()) throw new IllegalArgumentException("At least one placement is required");
        }
        if (Set.of("resize_page", "place").contains(action)) {
            var conflicts = inspectAtlasEdits(pagesByGuid, materialsByGuid, placements, request, action);
            if (preflight) return map("ready", conflicts.isEmpty(), "conflicts", conflicts);
            if (!conflicts.isEmpty()) throw new IllegalArgumentException("Atlas placement conflicts: " + conflicts);
        }
        var undo = new GroupUndo("Native bridge: " + action + " texture atlas");
        try {
            switch (action) {
                case "create_page" -> {
                    var page = new CTextureAtlas(source, nonblank(request.get("name"), "name"),
                        atlasSize(request.get("width")), atlasSize(request.get("height")));
                    undo.plusAssign(manager.getHandler().a(page, -1));
                }
                case "resize_page" -> {
                    var page = requireAtlasItem(pagesByGuid, request.get("page_guid"), "page_guid");
                    undo.plusAssign(new SimpleUndo("Resize texture atlas", page, new com.live2d.core.a()));
                    page.setWidth(atlasSize(request.get("width")));
                    page.setHeight(atlasSize(request.get("height")));
                }
                case "auto_layout" -> {
                    var page = requireAtlasItem(pagesByGuid, request.get("page_guid"), "page_guid");
                    var assignedElsewhere = new HashSet<com.live2d.type.CModelImageGuid>();
                    for (var other : manager.getTextureAtlases()) {
                        if (other == page) continue;
                        for (var entry : other.getModelImages()) assignedElsewhere.add(entry.getModelImageGuid());
                    }
                    var materials = manager.getAllModelImages().stream()
                        .filter(material -> !assignedElsewhere.contains(material.getGuid())).toList();
                    undo.plusAssign(new SimpleUndo("Automatically place atlas materials", page, new com.live2d.core.a()));
                    page.getModelImages().clear();
                    autoLayout(source, page, materials);
                }
                case "place" -> {
                    var moved = new HashSet<com.live2d.type.CModelImageGuid>();
                    var targets = new HashSet<CTextureAtlas>();
                    for (var placement : placements) {
                        moved.add(placement.material.getGuid());
                        targets.add(placement.page);
                    }
                    for (var page : pagesByGuid.values()) {
                        boolean loses = page.getModelImages().stream().anyMatch(entry -> moved.contains(entry.getModelImageGuid()));
                        if (loses || targets.contains(page)) {
                            undo.plusAssign(new SimpleUndo("Place atlas materials", page, new com.live2d.core.a()));
                            if (loses) page.getModelImages().removeIf(entry -> moved.contains(entry.getModelImageGuid()));
                        }
                    }
                    for (var placement : placements)
                        placement.page.getModelImages().add(new CTextureAtlas.ModelImageEntry(
                            placement.page, placement.material.getGuid(), placement.transform));
                }
                default -> throw new IllegalArgumentException("Unknown atlas action: " + action);
            }
            for (var page : manager.getTextureAtlases()) validateAtlas(materialsByGuid, page);
            refreshTextures(source);
        } catch (Exception | Error error) {
            undo.undo();
            refreshTextures(source);
            refresh(doc);
            throw error;
        }
        undo.addUndoRedoListener(event -> { refreshTextures(source); return Unit.INSTANCE; });
        finishEdit(doc, undo);
        return atlasInfo(source);
    }

    private static void autoLayout(CModelSource source, CTextureAtlas page, List<CModelImage> materials) throws Exception {
        if (materials.isEmpty()) return;
        var editor = Editor_Texture.a;
        // This is the native initial atlas placement operation, underneath the editor dialog.
        var layout = editor.getClass().getDeclaredMethod("a", CTextureAtlas.class, CModelSource.class, int.class, int.class, List.class);
        layout.setAccessible(true);
        layout.invoke(editor, page, source, page.getWidth(), page.getHeight(), materials);
        if (page.getModelImages().size() != materials.size())
            throw new IllegalStateException("Cubism did not lay out all atlas materials");
    }

    private static CTextureAtlas atlasPage(CModelSource source, Object value) {
        String guid = nonblank(value, "page_guid");
        return source.getTextureManager().getTextureAtlases().stream().filter(page -> guid.equals(page.getGuid().getUuidString()))
            .findFirst().orElseThrow(() -> new IllegalArgumentException("Texture atlas page not found: " + guid));
    }

    private static Map<String,CModelImage> atlasMaterials(CModelSource source) {
        var result = new HashMap<String,CModelImage>();
        for (var material : source.getTextureManager().getAllModelImages())
            result.put(material.getGuid().getUuidString(), material);
        return result;
    }

    private static <T> T requireAtlasItem(Map<String,T> index, Object value, String name) {
        String guid = nonblank(value, name);
        var item = index.get(guid);
        if (item == null) throw new IllegalArgumentException("Unknown " + name + ": " + guid);
        return item;
    }

    private record AtlasPlacement(CModelImage material, CTextureAtlas page, CAffine transform) {}
    private record AtlasRectangle(String guid, Rectangle2D bound) {}

    private static List<Object> inspectAtlasEdits(Map<String,CTextureAtlas> pages, Map<String,CModelImage> materials,
                                                   List<AtlasPlacement> placements, Map<String,Object> request, String action) {
        CTextureAtlas resized = "resize_page".equals(action) ? requireAtlasItem(pages, request.get("page_guid"), "page_guid") : null;
        int width = resized == null ? 0 : atlasSize(request.get("width"));
        int height = resized == null ? 0 : atlasSize(request.get("height"));
        var moved = new HashSet<String>();
        var additions = new HashMap<CTextureAtlas,List<AtlasRectangle>>();
        for (var placement : placements) {
            String guid = placement.material.getGuid().getUuidString();
            moved.add(guid);
            additions.computeIfAbsent(placement.page, key -> new ArrayList<>())
                .add(new AtlasRectangle(guid, atlasBounds(placement.material, placement.transform)));
        }
        var conflicts = new ArrayList<Object>();
        for (var page : pages.values()) {
            var rectangles = new ArrayList<AtlasRectangle>();
            for (var entry : page.getModelImages()) {
                String guid = entry.getModelImageGuid().getUuidString();
                if (!moved.contains(guid)) rectangles.add(new AtlasRectangle(guid, atlasBounds(materials, entry)));
            }
            rectangles.addAll(additions.getOrDefault(page, List.of()));
            conflicts.addAll(atlasConflicts(page, rectangles, page == resized ? width : page.getWidth(),
                page == resized ? height : page.getHeight()));
        }
        return conflicts;
    }

    private static int atlasSize(Object size) {
        if (!(size instanceof Number value) || value.doubleValue() != value.intValue() || value.intValue() <= 0)
            throw new IllegalArgumentException("Atlas dimensions must be positive integers");
        return value.intValue();
    }

    private static CAffine placementTransform(CModelImage material, Map<?,?> placement) {
        int rotation = ((Number) placement.get("rotation")).intValue();
        if (rotation != 0 && rotation != 90 && rotation != 180 && rotation != 270)
            throw new IllegalArgumentException("Atlas rotation must be 0, 90, 180 or 270");
        var transform = java.awt.geom.AffineTransform.getQuadrantRotateInstance(rotation / 90);
        var bounds = transform.createTransformedShape(new Rectangle2D.Double(0, 0, material.getWidth(), material.getHeight())).getBounds2D();
        transform.preConcatenate(java.awt.geom.AffineTransform.getTranslateInstance(
            ((Number) placement.get("x")).doubleValue() - bounds.getX(), ((Number) placement.get("y")).doubleValue() - bounds.getY()));
        return new CAffine(transform);
    }

    private static Rectangle2D atlasBounds(Map<String,CModelImage> materials, CTextureAtlas.ModelImageEntry entry) {
        return atlasBounds(requireAtlasItem(materials, entry.getModelImageGuid().getUuidString(), "material_guid"),
            entry.calcModelImageLocalToAtlasTransform());
    }

    private static Rectangle2D atlasBounds(CModelImage material, CAffine transform) {
        return transform.createTransformedShape(new Rectangle2D.Double(0, 0, material.getWidth(), material.getHeight())).getBounds2D();
    }

    private static List<Object> atlasConflicts(CTextureAtlas page, List<AtlasRectangle> placements, int width, int height) {
        var conflicts = new ArrayList<Object>();
        String pageGuid = page.getGuid().getUuidString();
        var sweep = new ArrayList<Integer>();
        for (int i = 0; i < placements.size(); i++) if (!placements.get(i).bound.isEmpty()) sweep.add(i);
        sweep.sort(Comparator.comparingDouble(i -> placements.get(i).bound.getMinX()));
        var byEnd = new PriorityQueue<Integer>(Comparator.comparingDouble(i -> placements.get(i).bound.getMaxX()));
        var active = new LinkedHashSet<Integer>();
        var overlaps = new HashMap<Integer,List<Integer>>();
        for (int i : sweep) {
            var bounds = placements.get(i).bound;
            while (!byEnd.isEmpty() && placements.get(byEnd.peek()).bound.getMaxX() <= bounds.getMinX())
                active.remove(byEnd.remove());
            for (int j : active) {
                if (bounds.intersects(placements.get(j).bound))
                    overlaps.computeIfAbsent(Math.max(i, j), key -> new ArrayList<>()).add(Math.min(i, j));
            }
            active.add(i);
            byEnd.add(i);
        }
        for (int i = 0; i < placements.size(); i++) {
            var placement = placements.get(i);
            var bound = placement.bound;
            if (bound.getMinX() < -0.01 || bound.getMinY() < -0.01
                    || bound.getMaxX() > width + 0.01 || bound.getMaxY() > height + 0.01)
                conflicts.add(map("kind", "outside", "page_guid", pageGuid, "material_guid", placement.guid));
            var neighbors = overlaps.get(i);
            if (neighbors == null) continue;
            neighbors.sort(Integer::compareTo);
            for (int j : neighbors)
                conflicts.add(map("kind", "overlap", "page_guid", pageGuid, "material_guid", placement.guid,
                    "other_material_guid", placements.get(j).guid));
        }
        return conflicts;
    }

    private static void validateAtlas(Map<String,CModelImage> materials, CTextureAtlas page) {
        var rectangles = page.getModelImages().stream().map(entry -> new AtlasRectangle(
            entry.getModelImageGuid().getUuidString(), atlasBounds(materials, entry))).toList();
        var conflicts = atlasConflicts(page, rectangles, page.getWidth(), page.getHeight());
        if (!conflicts.isEmpty()) throw new IllegalArgumentException("Atlas placement conflicts: " + conflicts);
    }

    private static Object atlasInfo(CModelSource source) {
        var manager = source.getTextureManager();
        var pages = new ArrayList<Object>();
        var materials = atlasMaterials(source);
        var assigned = new HashSet<com.live2d.type.CModelImageGuid>();
        for (var page : manager.getTextureAtlases()) {
            var entries = new ArrayList<Object>();
            for (var entry : page.getModelImages()) {
                var bounds = atlasBounds(materials, entry);
                assigned.add(entry.getModelImageGuid());
                entries.add(map("material_guid", entry.getModelImageGuid().getUuidString(), "x", bounds.getX(), "y", bounds.getY(),
                    "width", bounds.getWidth(), "height", bounds.getHeight(),
                    "matrix", entry.calcModelImageLocalToAtlasTransform().copy().getMatrix()));
            }
            pages.add(map("guid", page.getGuid().getUuidString(), "name", page.getName(), "width", page.getWidth(),
                "height", page.getHeight(), "placements", entries));
        }
        return map("pages", pages, "unplaced_materials", manager.getAllModelImages().stream()
            .filter(material -> !assigned.contains(material.getGuid()))
            .map(material -> map("guid", material.getGuid().getUuidString(), "name", material.getName(),
                "width", material.getWidth(), "height", material.getHeight())).toList());
    }

    private static void refreshTextures(CModelSource source) {
        var manager = source.getTextureManager();
        rebuildAtlasInputs(source);
        for (var page : manager.getTextureAtlases()) {
            page.setDirty_cachedAtlasImage(true);
            page.updateTexture(true, true, null);
        }
        manager.reinitModelTextureInput();
    }

    private static void rebuildAtlasInputs(CModelSource source) {
        var manager = source.getTextureManager();
        var regions = new HashMap<com.live2d.type.CModelImageGuid,CTextureAtlas.ModelImageEntry>();
        var pages = new HashMap<com.live2d.type.CModelImageGuid,CTextureAtlas>();
        for (var page : manager.getTextureAtlases()) {
            for (var entry : page.getModelImages()) {
                regions.putIfAbsent(entry.getModelImageGuid(), entry);
                pages.putIfAbsent(entry.getModelImageGuid(), page);
            }
        }
        for (var mesh : source.getAllArtMeshes()) {
            var extension = mesh.getTextureInputExtension();
            var material = extension.getModelImageInput();
            if (material == null) continue;
            for (var input : List.copyOf(extension.getTextureInputs())) {
                if (input instanceof CTextureInput_TextureAtlasRegion) extension.removeTextureInput(input);
            }
            var region = regions.get(material.getModelImageGuid());
            if (region == null) continue;
            var toAtlas = region.calcModelImageLocalToAtlasTransform();
            if (toAtlas.getDeterminant() == 0) throw new IllegalArgumentException("Atlas transform is singular for " + mesh.getId());
            var atlasInput = new CTextureInput_TextureAtlasRegion(extension, pages.get(material.getModelImageGuid()));
            var toCanvas = new CAffine();
            toCanvas.concatenate(material.getModelImageLocalToCanvasTransform());
            toCanvas.concatenate(toAtlas.createInverse());
            atlasInput.setAtlasLocalToCanvasTransform(toCanvas);
            atlasInput.setOptionalTransformOnCanvas(new CAffine(material.getOptionalTransformOnCanvas()));
            extension.addTextureInput(atlasInput);
        }
    }
}
