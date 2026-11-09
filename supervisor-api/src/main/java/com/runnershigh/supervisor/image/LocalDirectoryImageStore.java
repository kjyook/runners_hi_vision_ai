package com.runnershigh.supervisor.image;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import java.util.regex.Pattern;

/**
 * 개발용: 로컬 폴더에 {imageRef}.jpg|.png|.webp 로 저장·조회한다.
 * 참조값은 안전한 문자만 허용해 경로 조작을 막고, 임시 파일에 쓴 뒤 옮겨 반쯤 쓴 파일이 보이지 않게 한다.
 */
public class LocalDirectoryImageStore implements ImageStore {

    private static final Pattern SAFE_REF = Pattern.compile("[A-Za-z0-9._-]{1,200}");
    private static final Map<String, String> EXT_TO_TYPE = new LinkedHashMap<>();
    private static final String TEMP_PREFIX = ".upload-";
    private static final String TEMP_SUFFIX = ".tmp";

    static {
        EXT_TO_TYPE.put(".jpg", "image/jpeg");
        EXT_TO_TYPE.put(".jpeg", "image/jpeg");
        EXT_TO_TYPE.put(".png", "image/png");
        EXT_TO_TYPE.put(".webp", "image/webp");
    }

    private final Path baseDir;

    public LocalDirectoryImageStore(Path baseDir) {
        this.baseDir = baseDir.toAbsolutePath().normalize();
    }

    @Override
    public Optional<StoredImage> load(String imageRef) {
        if (!safe(imageRef)) {
            return Optional.empty();
        }
        for (Map.Entry<String, String> type : EXT_TO_TYPE.entrySet()) {
            Path file = baseDir.resolve(imageRef + type.getKey()).normalize();
            if (file.startsWith(baseDir) && Files.isRegularFile(file)) {
                try {
                    return Optional.of(new StoredImage(Files.readAllBytes(file), type.getValue()));
                } catch (IOException e) {
                    return Optional.empty();
                }
            }
        }
        return Optional.empty();
    }

    @Override
    public boolean writable() {
        return true;
    }

    @Override
    public void save(String imageRef, byte[] bytes, String contentType) {
        if (!safe(imageRef)) {
            throw new IllegalArgumentException("잘못된 이미지 참조값");
        }
        String ext = switch (contentType) {
            case "image/jpeg" -> ".jpg";
            case "image/png" -> ".png";
            case "image/webp" -> ".webp";
            default -> throw new IllegalArgumentException("지원하지 않는 이미지 형식: " + contentType);
        };
        try {
            Files.createDirectories(baseDir);
            Path target = baseDir.resolve(imageRef + ext).normalize();
            if (!target.startsWith(baseDir)) {
                throw new IllegalArgumentException("잘못된 이미지 경로");
            }
            Path tmp = Files.createTempFile(baseDir, TEMP_PREFIX, TEMP_SUFFIX);
            Files.write(tmp, bytes);
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException("이미지를 저장하지 못했습니다", e);
        }
    }

    @Override
    public void delete(String imageRef) {
        if (!safe(imageRef)) {
            return;
        }
        try {
            for (String ext : EXT_TO_TYPE.keySet()) {
                Path file = baseDir.resolve(imageRef + ext).normalize();
                if (file.startsWith(baseDir)) {
                    Files.deleteIfExists(file);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("이미지를 지우지 못했습니다", e);
        }
    }

    @Override
    public List<String> listStoredBefore(Instant before, int limit) {
        List<String> refs = new ArrayList<>();
        if (!Files.isDirectory(baseDir)) {
            return refs;
        }
        try (Stream<Path> files = Files.list(baseDir)) {
            for (Path file : (Iterable<Path>) files::iterator) {
                if (refs.size() >= limit) {
                    break;
                }
                String ref = refOf(file.getFileName().toString());
                if (ref != null && Files.isRegularFile(file)
                        && Files.getLastModifiedTime(file).toInstant().isBefore(before)) {
                    refs.add(ref);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("이미지 목록을 읽지 못했습니다", e);
        }
        return refs;
    }

    @Override
    public int purgeTempFilesBefore(Instant before) {
        if (!Files.isDirectory(baseDir)) {
            return 0;
        }
        int deleted = 0;
        try (Stream<Path> files = Files.list(baseDir)) {
            for (Path file : (Iterable<Path>) files::iterator) {
                String name = file.getFileName().toString();
                if (name.startsWith(TEMP_PREFIX) && name.endsWith(TEMP_SUFFIX)
                        && Files.getLastModifiedTime(file).toInstant().isBefore(before)
                        && Files.deleteIfExists(file)) {
                    deleted++;
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("임시 파일을 정리하지 못했습니다", e);
        }
        return deleted;
    }

    /** "{ref}.jpg" → ref. 지원하는 확장자가 아니거나 안전하지 않은 이름이면 null */
    private static String refOf(String fileName) {
        for (String ext : EXT_TO_TYPE.keySet()) {
            if (fileName.endsWith(ext)) {
                String ref = fileName.substring(0, fileName.length() - ext.length());
                return safe(ref) ? ref : null;
            }
        }
        return null;
    }

    private static boolean safe(String ref) {
        return ref != null && SAFE_REF.matcher(ref).matches() && !ref.contains("..");
    }
}
