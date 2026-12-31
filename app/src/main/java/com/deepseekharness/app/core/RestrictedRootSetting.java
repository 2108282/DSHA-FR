package com.deepseekharness.app.core;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;

/** 私有启动选项。只接受与启动脚本相同的精确字节，不随偏好备份或容器迁移。 */
final class RestrictedRootSetting {
    private static final String NAME = "dsha-root-mode-v1";

    private RestrictedRootSetting() {}

    static boolean read(File directory) {
        Path mode = directory.toPath().resolve(NAME);
        try {
            if (Files.notExists(mode, LinkOption.NOFOLLOW_LINKS)) return true;
            BasicFileAttributes attrs = Files.readAttributes(mode, BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS);
            if (attrs.isRegularFile() && attrs.size() <= 10) {
                String value = new String(Files.readAllBytes(mode), StandardCharsets.US_ASCII);
                if ("restricted".equals(value)) return true;
                if ("legacy".equals(value)) return false;
            }
            throw new IllegalStateException("受限 Root 模式设置损坏，请在详细配置中恢复受限模式");
        } catch (IOException | SecurityException e) {
            throw new IllegalStateException("无法读取受限 Root 模式，请检查应用私有存储", e);
        }
    }

    static void write(File directory, boolean restricted) throws IOException {
        Path mode = directory.toPath().resolve(NAME);
        Path pending = Files.createTempFile(directory.toPath(), NAME, ".tmp");
        try {
            try (FileOutputStream out = new FileOutputStream(pending.toFile())) {
                out.write((restricted ? "restricted" : "legacy").getBytes(StandardCharsets.US_ASCII));
                out.getFD().sync();
            }
            Files.move(pending, mode, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(pending);
        }
    }
}
