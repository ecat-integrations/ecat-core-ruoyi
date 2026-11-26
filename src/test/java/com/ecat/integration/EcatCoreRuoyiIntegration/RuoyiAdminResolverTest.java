package com.ecat.integration.EcatCoreRuoyiIntegration;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Map;
import java.util.jar.JarOutputStream;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.ecat.core.Utils.ClassUrlTools;

/**
 * 定位决策表单测族(设计 §7.2 T0~T7+T10+T11):全内存零 sleep 零 mock,
 * 夹具=测试内 JarOutputStream 造 jar。嵌套夹具载荷条目必须 STORED——
 * Deflated 嵌套条目不可随机访问,夹具写法本身就是 Stored 前提的回归锚。
 */
public class RuoyiAdminResolverTest {

    private static final String STUB_NAME = "BridgeAnchorStub";
    private static final String STUB_SOURCE = "public class BridgeAnchorStub {\n"
            + "    public static void main(String[] args) {\n"
            + "    }\n"
            + "}\n";
    private static final String PAYLOAD_ENTRY = "payload/ruoyi-admin-4.0.0-test.jar";

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    /** T0:无 manifest 版本的类(test-classes 目录加载,包无 Implementation-Version)→ ISE。 */
    @Test
    public void t0_readBridgeVersion_missingManifestVersion_throws() {
        try {
            RuoyiAdminResolver.readBridgeVersion(RuoyiAdminResolverTest.class);
            fail("应抛 IllegalStateException");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("Implementation-Version"));
        }
    }

    /** T5:D2' 桥接 jar 夹具含正确版本名载荷条目(file: 形态)→ 嵌套定位+精确条目名。 */
    @Test
    public void t5_nestedLocation_fileCodeSource_returnsNestedEntry() throws Exception {
        Path fixture = bridgeFixture(PAYLOAD_ENTRY, tmp.getRoot().toPath());
        Class<?> stub = loadStubFromFileUrl(fixture);
        try {
            AdminLocation loc = RuoyiAdminResolver.resolve(stub, "4.0.0-test");
            assertEquals(fixture.toAbsolutePath().toString(), loc.getBridgeJarPath());
            assertEquals(PAYLOAD_ENTRY, loc.getAdminEntryName());
        } finally {
            closeLoader(stub);
        }
    }

    /** T5b:D2'② 生产形态回归锚——jar: 协议 CodeSource(镜像 LoadJarUtils addURL 形态)。
     *  替身类只在夹具 jar 内(编译进临时目录,不在测试 classpath),父加载器不可命中。 */
    @Test
    public void t5b_nestedLocation_jarCodeSource_decodesPhysicalPath() throws Exception {
        Path dir = tmp.newFolder("锚 点夹具").toPath();
        Path fixture = bridgeFixture(PAYLOAD_ENTRY, dir);
        URLClassLoader loader = new URLClassLoader(new URL[0], getClass().getClassLoader());
        java.lang.reflect.Method addURL = URLClassLoader.class.getDeclaredMethod("addURL", URL.class);
        addURL.setAccessible(true);
        addURL.invoke(loader, ClassUrlTools.canonicalJarUrl(fixture.toFile()));
        Class<?> stub = loader.loadClass(STUB_NAME);
        try {
            AdminLocation loc = RuoyiAdminResolver.resolve(stub, "4.0.0-test");
            assertEquals(fixture.toAbsolutePath().toString(), loc.getBridgeJarPath());
        } finally {
            loader.close();
        }
    }

    /** T6:D2' 未指定+夹具条目名版本错(仅 payload/ruoyi-admin-{Y}.jar)→ ISE 含「构建缺陷」
     *  (精确名 miss=版本门拦截负向)。 */
    @Test
    public void t6_nestedLocation_wrongVersionEntry_throws() throws Exception {
        Path fixture = bridgeFixture("payload/ruoyi-admin-9.9.9.jar", tmp.getRoot().toPath());
        Class<?> stub = loadStubFromFileUrl(fixture);
        try {
            RuoyiAdminResolver.resolve(stub, "4.0.0-test");
            fail("应抛 IllegalStateException");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("构建缺陷"));
            assertTrue(e.getMessage().contains("payload/ruoyi-admin-4.0.0-test.jar"));
        }
    }

    /** T7:D2' anchor 用 test-classes 目录类(非 jar 载体)→ ISE 提示改由 core 装 fat jar(负向)。 */
    @Test
    public void t7_directoryCodeSource_devMode_throwsWithHint() {
        try {
            RuoyiAdminResolver.resolve(RuoyiAdminResolverTest.class, "X");
            fail("应抛 IllegalStateException");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("integration-ecat-core-ruoyi fat jar"));
        }
    }

    /** T10:resolve 返回后测试目录零新增文件、既有文件字节不变(零写盘不变量回归锚)。 */
    @Test
    public void t10_resolve_writesNothing() throws Exception {
        Path fixture = bridgeFixture(PAYLOAD_ENTRY, tmp.getRoot().toPath());
        Map<String, String> before = snapshot(tmp.getRoot().toPath());
        Class<?> stub = loadStubFromFileUrl(fixture);
        try {
            RuoyiAdminResolver.resolve(stub, "4.0.0-test");
        } finally {
            closeLoader(stub);
        }
        assertEquals(before, snapshot(tmp.getRoot().toPath()));
    }

    /** T11:resolve 返回后桥接 jar 夹具文件字节不变(嵌读只读不写,负向)。 */
    @Test
    public void t11_resolve_doesNotTouchFixture() throws Exception {
        Path fixture = bridgeFixture(PAYLOAD_ENTRY, tmp.getRoot().toPath());
        byte[] before = Files.readAllBytes(fixture);
        Class<?> stub = loadStubFromFileUrl(fixture);
        try {
            RuoyiAdminResolver.resolve(stub, "4.0.0-test");
        } finally {
            closeLoader(stub);
        }
        assertTrue(java.util.Arrays.equals(before, Files.readAllBytes(fixture)));
    }

    /** T12:resolve 出口空间契约钉——成功返回非 null 定位,失败分支即抛(T0/T6/T7)。
     *  这是 EcatCoreRuoyiIntegration.onStart 删 adminLocation null 守卫的前提:
     *  resolve 不存在「返回 null」分支,onStart 无需猜测性兜底。 */
    @Test
    public void t12_resolve_successNeverReturnsNull() throws Exception {
        Path fixture = bridgeFixture(PAYLOAD_ENTRY, tmp.getRoot().toPath());
        Class<?> stub = loadStubFromFileUrl(fixture);
        try {
            AdminLocation loc = RuoyiAdminResolver.resolve(stub, "4.0.0-test");
            assertNotNull("resolve 成功必须返回非 null 定位(onStart 无 null 守卫的契约前提)", loc);
            assertNotNull(loc.getBridgeJarPath());
            assertNotNull(loc.getAdminEntryName());
        } finally {
            closeLoader(stub);
        }
    }

    // ---------- 夹具与辅助 ----------

    /** 桥接 jar 夹具:替身类在根 + 载荷条目(STORED,载荷=一层迷你 jar 字节)。 */
    private Path bridgeFixture(String payloadEntryName, Path dir) throws IOException {
        byte[] stubBytes = compileStub(STUB_NAME, STUB_SOURCE, dir);
        byte[] payload = miniJar("placeholder-entry", "placeholder".getBytes("UTF-8"), false);
        Path fixture = dir.resolve("bridge-fixture.jar");
        try (JarOutputStream out = new JarOutputStream(new FileOutputStream(fixture.toFile()))) {
            putEntry(out, STUB_NAME + ".class", stubBytes, false);
            putEntry(out, payloadEntryName, payload, true);
        }
        return fixture;
    }

    /** 替身类经 file: URL 加载器从夹具装出(父加载器无此类,不产生双亲委派污染)。 */
    private Class<?> loadStubFromFileUrl(Path fixture) throws Exception {
        URLClassLoader loader = new URLClassLoader(
                new URL[] { fixture.toUri().toURL() }, getClass().getClassLoader());
        return loader.loadClass(STUB_NAME);
    }

    private void closeLoader(Class<?> loaded) throws Exception {
        ClassLoader loader = loaded.getClassLoader();
        if (loader instanceof URLClassLoader) {
            ((URLClassLoader) loader).close();
        }
    }

    /** 测试桩编译(替身类绝不进测试 classpath,落临时目录)。 */
    static byte[] compileStub(String className, String source, Path dir) throws IOException {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new IllegalStateException("测试环境无系统 JavaCompiler(须 JDK 运行单测)");
        }
        Path src = dir.resolve(className + ".java");
        Files.write(src, source.getBytes("UTF-8"));
        int rc = compiler.run(null, null, null, "-d", dir.toString(), src.toString());
        if (rc != 0) {
            throw new IllegalStateException("测试桩编译失败: " + className);
        }
        return Files.readAllBytes(dir.resolve(className + ".class"));
    }

    /** 写 jar 条目;stored=true 时 setMethod+size+CRC(JarOutputStream 对 STORED 的硬要求)。 */
    static void putEntry(JarOutputStream out, String name, byte[] bytes, boolean stored)
            throws IOException {
        ZipEntry entry = new ZipEntry(name);
        if (stored) {
            CRC32 crc = new CRC32();
            crc.update(bytes);
            entry.setMethod(ZipEntry.STORED);
            entry.setSize(bytes.length);
            entry.setCrc(crc.getValue());
        }
        out.putNextEntry(entry);
        out.write(bytes);
        out.closeEntry();
    }

    /** 迷你 jar 字节(可含 STORED 条目,供嵌套夹具逐层组装)。 */
    static byte[] miniJar(String entryName, byte[] entryBytes, boolean stored) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (JarOutputStream out = new JarOutputStream(bos)) {
            putEntry(out, entryName, entryBytes, stored);
        }
        return bos.toByteArray();
    }

    static String sha256(byte[] bytes) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
        StringBuilder sb = new StringBuilder();
        for (byte b : digest) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    /** 目录快照:相对路径→内容 sha256(零写盘断言用)。 */
    private static Map<String, String> snapshot(Path dir) throws Exception {
        Map<String, String> files = new HashMap<>();
        Files.walk(dir).filter(Files::isRegularFile).forEach(p -> {
            try {
                files.put(dir.relativize(p).toString(), sha256(Files.readAllBytes(p)));
            } catch (Exception e) {
                throw new IllegalStateException("快照读取失败: " + p, e);
            }
        });
        return files;
    }
}
