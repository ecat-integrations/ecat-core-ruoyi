package com.ecat.integration.EcatCoreRuoyiIntegration;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 载荷解压器:把桥接 jar 内的单个 zip 条目流式解压到数据目录,按版本分目录复用。
 *
 * <p>为什么要解压:宿主(core LoadJarUtils)把集成 jar 内 *.jar 条目一律嵌套挂载,而桥接
 * 落在共享的 ecat-dependent 类加载器层,载荷必须以非 .jar 单文件进包才不会被挂进共享层;
 * JDK 的 jar 协议又只支持一层嵌套,zip 内的 jar 无法就地当 URL 用,所以解压成普通文件给
 * 私有 URLClassLoader 用。目录只经「临时目录解压完成→原子改名」落地:目标目录存在即完整,
 * 不存在就重解,不存在半成品被复用的形态。</p>
 *
 * <p>路径约定与 core IntegrationManager 一致(相对进程工作目录的 .ecat-data/ 下),集成运行
 * 期数据目录在宿主侧随数据面挂载持久化,升级换目录、旧版本目录不动。</p>
 */
final class RuoyiPayloadUnpacker {

    /** 数据目录下的载荷根(集成运行期数据约定位置,相对工作目录)。 */
    static final String PAYLOAD_DATA_DIR = ".ecat-data/integrations/ecat-core-ruoyi/payload";

    /** 解压中临时目录后缀:目标目录名 + 本后缀 + 随机串,可按前缀识别为未完成产物。 */
    static final String UNPACKING_SUFFIX = ".unpacking-";

    private RuoyiPayloadUnpacker() {
    }

    /**
     * 确保载荷已解压到约定数据目录并返回解压目录(生产入口)。
     *
     * @param bridgeLoader 桥接自身类加载器(载荷 zip 条目在其上可见)
     * @param location     载荷定位(条目名/版本/标记 jar 名)
     * @return 解压目录(含 markerJarName 与全部依赖 jar)
     * @throws IOException                解压过程 I/O 失败(临时目录已清理)
     * @throws IllegalStateException      条目在加载器上不可见 / zip 内缺标记 jar / 目标目录已存在却曾被判不完整
     */
    static Path unpack(ClassLoader bridgeLoader, AdminLocation location) throws IOException {
        return unpack(bridgeLoader, location, Paths.get(PAYLOAD_DATA_DIR));
    }

    /**
     * 确保载荷已解压到指定根目录下并返回解压目录(根目录显式传入=单测缝,生产走约定路径)。
     * 目标目录含标记 jar 即视为完整直接复用;否则解压到临时目录、校验标记 jar 后原子改名落地。
     */
    static Path unpack(ClassLoader bridgeLoader, AdminLocation location, Path root) throws IOException {
        Path target = root.resolve(location.unpackDirName());
        if (Files.isRegularFile(target.resolve(location.markerJarName()))) {
            return target;
        }
        if (Files.exists(target)) {
            // 目录只经临时目录原子改名落地,存在即完整;存在却缺标记 jar=被外部改动/半成品,不猜测修复
            throw new IllegalStateException("载荷解压目标目录已存在但缺标记 jar(不完整目录),拒绝复用: "
                    + target + "——请移除该目录后重启");
        }
        // 先确认条目可见再碰磁盘:载荷缺失时数据目录不得留下任何痕迹(含空根目录)
        try (InputStream in = bridgeLoader.getResourceAsStream(location.getPayloadZipEntry())) {
            if (in == null) {
                throw new IllegalStateException("桥接自身加载器上无载荷条目 "
                        + location.getPayloadZipEntry() + "(载荷缺失或条目名与 manifest 记录的 ruoyi 版本不一致),loader="
                        + bridgeLoader);
            }
            Files.createDirectories(root);
            deleteStaleTempDirs(root, location.unpackDirName());
            Path temp = Files.createTempDirectory(root, location.unpackDirName() + UNPACKING_SUFFIX);
            alignPermissionsWithParent(temp, root);
            try {
                extract(in, temp, location.markerJarName());
                // 不带覆盖的改名:并发同版本解压的落败方在此以文件系统异常响亮失败,不静默接管
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException | RuntimeException e) {
                deleteRecursively(temp);
                throw e;
            }
        }
        return target;
    }

    /** 流式解压全部条目到 dir;完成后以标记 jar 存在为完整性判据(zip 内条目名做越界防护)。 */
    private static void extract(InputStream in, Path dir, String markerJarName) throws IOException {
        Path absoluteDir = dir.toAbsolutePath().normalize();
        try (ZipInputStream zip = new ZipInputStream(in)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                Path out = absoluteDir.resolve(entry.getName()).normalize();
                if (!out.startsWith(absoluteDir)) {
                    throw new IllegalStateException("载荷 zip 条目越界,拒绝解压: " + entry.getName());
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(out);
                } else {
                    Files.createDirectories(out.getParent());
                    Files.copy(zip, out);
                }
                zip.closeEntry();
            }
        }
        if (!Files.isRegularFile(absoluteDir.resolve(markerJarName))) {
            throw new IllegalStateException("载荷 zip 内缺标记 jar " + markerJarName + "(载荷装配缺陷)");
        }
    }

    /** createTempDirectory 落 0700,原子改名后终态目录沿用它会让宿主侧工具/取证读不了容器写出的数据;
     *  把临时目录权限对齐到载荷根目录(仅 POSIX 文件系统;其他文件系统保持默认)。 */
    private static void alignPermissionsWithParent(Path dir, Path parent) throws IOException {
        if (Files.getFileStore(dir).supportsFileAttributeView(java.nio.file.attribute.PosixFileAttributeView.class)) {
            Files.setPosixFilePermissions(dir, Files.getPosixFilePermissions(parent));
        }
    }

    /** 清掉上次崩溃遗留的本版本临时目录:目录名=本版本前缀+unpacking 后缀,可证明是未完成产物。 */
    private static void deleteStaleTempDirs(Path root, String unpackDirName) throws IOException {
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(root, unpackDirName + UNPACKING_SUFFIX + "*")) {
            for (Path stale : ds) {
                deleteRecursively(stale);
            }
        }
    }

    private static void deleteRecursively(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
            for (Path child : ds) {
                if (Files.isDirectory(child)) {
                    deleteRecursively(child);
                } else {
                    Files.delete(child);
                }
            }
        }
        Files.delete(dir);
    }
}
