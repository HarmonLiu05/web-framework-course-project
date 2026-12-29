package edu.academic.workspace.infrastructure.web;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
class FrontendAssets {
    private static final CacheControl IMMUTABLE = CacheControl.maxAge(Duration.ofDays(365)).cachePublic().immutable();
    private static final MediaType HTML = MediaType.parseMediaType("text/html;charset=UTF-8");
    private static final MediaType CSS = MediaType.parseMediaType("text/css;charset=UTF-8");
    private static final MediaType JS = MediaType.parseMediaType("text/javascript;charset=UTF-8");

    private final Map<String, Asset> assets = new HashMap<>();
    private final byte[] index;

    FrontendAssets() throws IOException, NoSuchAlgorithmException {
        String frontend = versionAssets(Map.of("/app.js", JS, "/styles.css", CSS));
        String markdown = versionAssets(Map.of(
            "/vendor/markdown/markdown-it-15.2.2.min.js", JS,
            "/vendor/markdown/katex-0.19.4.min.js", JS,
            "/vendor/markdown/texmath-1.0.0.js", JS));
        index = new String(read("/index.html"), StandardCharsets.UTF_8)
            .replace("@frontend-assets@", frontend)
            .replace("@markdown-assets@", markdown)
            .getBytes(StandardCharsets.UTF_8);
    }

    @GetMapping({"/", "/index.html"})
    ResponseEntity<byte[]> index() {
        return ResponseEntity.ok().contentType(HTML).cacheControl(CacheControl.noStore()).body(index);
    }

    @GetMapping("/assets/{*path}")
    ResponseEntity<byte[]> asset(@PathVariable String path) {
        Asset asset = assets.get("/assets" + path);
        if (asset == null) return ResponseEntity.notFound().cacheControl(CacheControl.noStore()).build();
        return ResponseEntity.ok().contentType(asset.type()).cacheControl(IMMUTABLE).body(asset.content());
    }

    private String versionAssets(Map<String, MediaType> types) throws IOException, NoSuchAlgorithmException {
        MessageDigest version = MessageDigest.getInstance("SHA-256");
        MessageDigest file = MessageDigest.getInstance("SHA-256");
        Map<String, Asset> group = new HashMap<>();
        for (String path : types.keySet().stream().sorted().toList()) {
            byte[] content = read(path);
            version.update(file.digest(path.getBytes(StandardCharsets.UTF_8)));
            version.update(file.digest(content));
            group.put(path, new Asset(types.get(path), content));
        }
        String prefix = "/assets/" + HexFormat.of().formatHex(version.digest());
        group.forEach((path, asset) -> assets.put(prefix + path, asset));
        return prefix;
    }

    private static byte[] read(String path) throws IOException {
        return new ClassPathResource("static" + path).getContentAsByteArray();
    }

    private record Asset(MediaType type, byte[] content) {}
}
