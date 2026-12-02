package com.ecat.integration.EcatCoreRuoyiIntegration;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.jar.JarOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * 载荷解压器单测族:测风险——解压落地形态(临时目录+原子改名,目标存在即完整)、条目越界
 * (zip-slip)、缺标记 jar、残留临时目录、不完整目录被复用。全在临时根目录内,零 sleep。
 */
public class RuoyiPayloadUnpackerTest {

    private static final String VERSION = "4.1.0-test";
    private static final String ZIP_ENTRY = "payload/ruoyi-app-" + VERSION + ".zip";

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private final AdminLocation location = AdminLocation.payload(ZIP_ENTRY, VERSION);

    /** 主链:解压出标记 jar 与 lib/ 依赖;第二次调用复用既有目录(文件 mtime 不变、无临时目录)。 */
    @Test
    public void unpack_extractsThenReusesCompleteDir() throws Exception {
        Path root = tmp.newFolder("data").toPath();
        URLClassLoader bridge = bridgeLoader(RuoyiAdminResolverTest.payloadZipBytes(VERSION));
        try {
            Path dir = RuoyiPayloadUnpacker.unpack(bridge, location, root);

            Path marker = dir.resolve(location.markerJarName());
            assertTrue("标记 jar 必须落地: " + marker, Files.isRegularFile(marker));
            assertTrue("lib/ 依赖必须按 zip 内路径落地", Files.isRegularFile(dir.resolve("lib/lib-x.jar")));
            assertEquals(root.resolve("ruoyi-app-" + VERSION), dir);
            FileTime firstMtime = Files.getLastModifiedTime(marker);

            Path again = RuoyiPayloadUnpacker.unpack(bridge, location, root);
            assertEquals(dir, again);
            assertEquals("完整目录复用:不得重解压(mtime 应不变)", firstMtime, Files.getLastModifiedTime(marker));
            assertNoTempDirs(root);
        } finally {
            bridge.close();
        }
    }

    /** zip-slip 有牙:条目名越界(../)→ ISE 点名越界,且不留下任何落地文件。 */
    @Test
    public void unpack_zipSlipEntry_failsClosed() throws Exception {
        Path root = tmp.newFolder("data").toPath();
        byte[] zip = miniZip(new String[] { "../evil.jar" },
                new byte[][] { RuoyiAdminResolverTest.markerJarBytes() });
        URLClassLoader bridge = bridgeLoader(zip);
        try {
            RuoyiPayloadUnpacker.unpack(bridge, location, root);
            fail("越界条目必须 fail-closed");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("越界"));
        } finally {
            bridge.close();
        }
        assertFalse("越界文件不得落地", Files.exists(root.getParent().resolve("evil.jar")));
        assertFalse("失败后目标目录不得存在", Files.exists(root.resolve("ruoyi-app-" + VERSION)));
        assertNoTempDirs(root);
    }

    /** 缺标记 jar 有牙:zip 只有依赖 → ISE 点名标记 jar;临时目录已清、目标不落。 */
    @Test
    public void unpack_missingMarkerJar_failsClosedAndCleansTemp() throws Exception {
        Path root = tmp.newFolder("data").toPath();
        byte[] zip = miniZip(new String[] { "lib/lib-x.jar" }, new byte[][] { RuoyiAdminResolverTest.libJarBytes() });
        URLClassLoader bridge = bridgeLoader(zip);
        try {
            RuoyiPayloadUnpacker.unpack(bridge, location, root);
            fail("缺标记 jar 必须 fail-closed");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains(location.markerJarName()));
        } finally {
            bridge.close();
        }
        assertFalse(Files.exists(root.resolve("ruoyi-app-" + VERSION)));
        assertNoTempDirs(root);
    }

    /** 残留临时目录清理:上次崩溃遗留的 <ver>.unpacking-* 目录(含文件)在重解前被清掉。 */
    @Test
    public void unpack_staleTempDirRemovedBeforeExtracting() throws Exception {
        Path root = tmp.newFolder("data").toPath();
        Path stale = root.resolve("ruoyi-app-" + VERSION + RuoyiPayloadUnpacker.UNPACKING_SUFFIX + "stale");
        Files.createDirectories(stale);
        Files.write(stale.resolve("half.jar"), new byte[] { 1 });
        URLClassLoader bridge = bridgeLoader(RuoyiAdminResolverTest.payloadZipBytes(VERSION));
        try {
            Path dir = RuoyiPayloadUnpacker.unpack(bridge, location, root);
            assertTrue(Files.isRegularFile(dir.resolve(location.markerJarName())));
        } finally {
            bridge.close();
        }
        assertFalse("残留临时目录必须被清: " + stale, Files.exists(stale));
        assertNoTempDirs(root);
    }

    /** 不完整目录被复用有牙:目标目录存在但缺标记 jar → 重解后原子改名撞上既有目录 → ISE 点名不完整,
     *  既有目录原样保留(不覆盖、不猜测修复)。 */
    @Test
    public void unpack_incompleteExistingDir_failsClosed() throws Exception {
        Path root = tmp.newFolder("data").toPath();
        Path target = root.resolve("ruoyi-app-" + VERSION);
        Files.createDirectories(target);
        Files.write(target.resolve("garbage.txt"), new byte[] { 0 });
        URLClassLoader bridge = bridgeLoader(RuoyiAdminResolverTest.payloadZipBytes(VERSION));
        try {
            RuoyiPayloadUnpacker.unpack(bridge, location, root);
            fail("不完整目标目录必须 fail-closed");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("不完整"));
        } finally {
            bridge.close();
        }
        assertTrue("既有目录不得被覆盖", Files.exists(target.resolve("garbage.txt")));
        assertFalse("不得把半成品补成完整", Files.exists(target.resolve(location.markerJarName())));
        assertNoTempDirs(root);
    }

    /** 条目缺失有牙:加载器上没有载荷 zip → ISE 点名条目,且数据根目录连空壳都不建。 */
    @Test
    public void unpack_missingZipEntry_failsClosedWithoutTouchingDisk() throws Exception {
        Path root = tmp.newFolder("data").toPath().resolve("payload-root");
        try (URLClassLoader empty = new URLClassLoader(new URL[0], getClass().getClassLoader())) {
            try {
                RuoyiPayloadUnpacker.unpack(empty, location, root);
                fail("载荷条目缺失必须 fail-closed");
            } catch (IllegalStateException e) {
                assertTrue(e.getMessage().contains(ZIP_ENTRY));
            }
        }
        assertFalse("条目缺失不得创建任何目录", Files.exists(root));
    }

    /** 终态目录权限对齐载荷根目录(createTempDirectory 的 0700 不得沿用到落地目录;非 POSIX 文件系统跳过)。 */
    @Test
    public void unpack_targetDirPermissionsFollowRoot() throws Exception {
        Path root = tmp.newFolder("data").toPath();
        org.junit.Assume.assumeTrue("仅 POSIX 文件系统有权限语义",
                Files.getFileStore(root).supportsFileAttributeView(java.nio.file.attribute.PosixFileAttributeView.class));
        URLClassLoader bridge = bridgeLoader(RuoyiAdminResolverTest.payloadZipBytes(VERSION));
        try {
            Path dir = RuoyiPayloadUnpacker.unpack(bridge, location, root);
            assertEquals(Files.getPosixFilePermissions(root), Files.getPosixFilePermissions(dir));
        } finally {
            bridge.close();
        }
    }

    // ---------- 夹具 ----------

    /** 桥接自身加载器替身:只挂夹具 jar(内含载荷 zip 条目,STORED)。 */
    private URLClassLoader bridgeLoader(byte[] zipBytes) throws IOException {
        Path dir = tmp.newFolder("bridge-" + System.nanoTime()).toPath();
        Path jar = dir.resolve("bridge-fixture.jar");
        try (JarOutputStream out = new JarOutputStream(new FileOutputStream(jar.toFile()))) {
            RuoyiAdminResolverTest.putEntry(out, ZIP_ENTRY, zipBytes, true);
        }
        return new URLClassLoader(new URL[] { jar.toUri().toURL() }, getClass().getClassLoader());
    }

    private byte[] miniZip(String[] names, byte[][] bytesList) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream out = new ZipOutputStream(bos)) {
            for (int i = 0; i < names.length; i++) {
                ZipEntry entry = new ZipEntry(names[i]);
                entry.setMethod(ZipEntry.STORED);
                entry.setSize(bytesList[i].length);
                entry.setCrc(RuoyiAdminResolverTest.crc32(bytesList[i]));
                out.putNextEntry(entry);
                out.write(bytesList[i]);
                out.closeEntry();
            }
        }
        return bos.toByteArray();
    }

    private void assertNoTempDirs(Path root) throws IOException {
        try (java.nio.file.DirectoryStream<Path> ds = Files.newDirectoryStream(root)) {
            for (Path child : ds) {
                assertFalse("不得残留临时目录: " + child,
                        child.getFileName().toString().contains(RuoyiPayloadUnpacker.UNPACKING_SUFFIX));
            }
        }
    }
}
