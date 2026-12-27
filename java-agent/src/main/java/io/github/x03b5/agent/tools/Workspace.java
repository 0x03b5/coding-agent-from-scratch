package io.github.x03b5.agent.tools;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;

/**
 * 工作目录沙箱，将所有文件与命令工具的活动严格限制在规范化后的 {@code workspaceRoot} 内。
 * 能够拦截 {@code ..} 路径穿越、目录外绝对路径以及指向目录外的符号链接（含新建文件时的祖先链接与悬空链接）。
 */
public final class Workspace {
    private static final int MAX_SYMLINK_DEPTH = 32;
    private final Path root;

    public Workspace(Path workspaceRoot) throws IOException {
        Objects.requireNonNull(workspaceRoot, "工作目录不能为空");
        Path normalized = workspaceRoot.toAbsolutePath().normalize();
        if (!Files.exists(normalized)) {
            throw new IllegalArgumentException("工作目录不存在：" + workspaceRoot);
        }
        Path real = normalized.toRealPath();
        if (!Files.isDirectory(real)) {
            throw new IllegalArgumentException("工作目录不是有效目录：" + workspaceRoot);
        }
        this.root = real;
    }

    public static Workspace current() throws IOException {
        return new Workspace(Path.of("."));
    }

    public Path root() {
        return root;
    }

    /**
     * 将输入路径解析并规范化为工作目录内的真实路径。任何逃逸出工作目录的路径都会抛出 {@link IllegalArgumentException}。
     */
    public Path resolve(String rawPath) throws IOException {
        if (rawPath == null || rawPath.isBlank()) {
            throw new IllegalArgumentException("路径不能为空");
        }
        Path input;
        try {
            input = Path.of(rawPath);
        } catch (InvalidPathException e) {
            throw new IllegalArgumentException("非法路径：" + rawPath);
        }
        Path candidate = root.resolve(input).normalize();
        Path resolved = resolveCanonical(candidate, 0);
        if (!resolved.startsWith(root)) {
            throw new IllegalArgumentException("路径超出工作目录范围：" + rawPath);
        }
        return resolved;
    }

    /** 返回用于展示的相对路径（根目录返回 "."）。 */
    public String relativePath(Path resolved) {
        Path rel = root.relativize(resolved);
        String text = rel.toString();
        return text.isEmpty() ? "." : text;
    }

    private Path resolveCanonical(Path path, int depth) throws IOException {
        if (depth > MAX_SYMLINK_DEPTH) {
            throw new IllegalArgumentException("符号链接层级过深：" + path);
        }
        Path normalized = path.toAbsolutePath().normalize();
        if (Files.exists(normalized)) {
            return normalized.toRealPath();
        }
        // 目标尚不存在（例如 write_file 新建文件或悬空链接）时，向上定位最深的已存在节点并校验其真实路径。
        Deque<Path> suffix = new ArrayDeque<>();
        Path current = normalized;
        while (current != null && !Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
            Path fileName = current.getFileName();
            if (fileName != null) {
                suffix.addFirst(fileName);
            }
            current = current.getParent();
        }
        if (current == null) {
            return normalized;
        }
        Path resolvedBase;
        if (Files.isSymbolicLink(current)) {
            Path target = Files.readSymbolicLink(current);
            Path parent = current.getParent();
            Path parentReal = parent == null ? current.getRoot() : resolveCanonical(parent, depth + 1);
            resolvedBase = resolveCanonical(parentReal.resolve(target), depth + 1);
        } else {
            resolvedBase = current.toRealPath();
        }
        Path result = resolvedBase;
        for (Path part : suffix) {
            result = result.resolve(part);
        }
        return result.normalize();
    }
}
