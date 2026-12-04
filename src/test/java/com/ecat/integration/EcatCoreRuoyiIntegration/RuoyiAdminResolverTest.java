package com.ecat.integration.EcatCoreRuoyiIntegration;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.ecat.core.Utils.ClassUrlTools;

/**
 * 载荷定位单测族:resolver 只做读侧校验——自身 jar 内载荷 zip 标记条目精确命中(版本门)+
 * 载荷命名空间结构门(payload/ 下禁任何其他条目,尤其 *.jar:宿主嵌套挂载会把载荷挂进
 * 所有叶子共享的 ecat-dependent 层)。零解压零写盘。全内存零 sleep 零 mock。
 * 本类同时承载桥接测试族共用的夹具工具(桩编译/jar 条目/迷你 jar/迷你 zip)。
 */
public class RuoyiAdminResolverTest {

    private static final String STUB_NAME = "BridgeAnchorStub";
    private static final String STUB_SOURCE = "public class BridgeAnchorStub {\n"
            + "    public static void main(String[] args) {\n"
            + "    }\n"
            + "}\n";
    private static final String VERSION = "4.1.0-test";
    /** 版本门标记条目:精确命中才放行 */
    private static final String ZIP_ENTRY = "payload/ruoyi-app-" + VERSION + ".zip";
    /** 带包名的替身(版本读取口测试专用):Package 只对具名包定义,默认包的类 getPackage() 为 null;
     *  生产锚类在具名包内,夹具须同构。 */
    private static final String PACKAGED_STUB_NAME = "com.ecat.bridge.fixture.PackagedAnchorStub";
    private static final String PACKAGED_STUB_SOURCE = "package com.ecat.bridge.fixture;\n"
            + "public class PackagedAnchorStub {\n"
            + "    public static void main(String[] args) {\n"
            + "    }\n"
            + "}\n";

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    /** 版本门主链:file: 载体 → zip 标记条目精确命中 → 返回条目名+版本,派生目录名/标记 jar 名对齐。 */
    @Test
    public void resolve_success_returnsZipEntryAndVersion() throws Exception {
        Path fixture = bridgeFixture();
        Class<?> stub = loadStubFromFileUrl(fixture);
        try {
            AdminLocation loc = RuoyiAdminResolver.resolve(stub, VERSION);

            assertNotNull("resolve 成功必须返回非 null 定位(onStart 无 null 守卫的契约前提)", loc);
            assertEquals(ZIP_ENTRY, loc.getPayloadZipEntry());
            assertEquals(VERSION, loc.getRuoyiVersion());
            assertEquals("ruoyi-app-" + VERSION, loc.unpackDirName());
            assertEquals("ruoyi-" + VERSION + ".jar", loc.markerJarName());
            assertNotNull(loc.describe());
        } finally {
            closeLoader(stub);
        }
    }

    /** 生产形态回归锚——jar: 协议 CodeSource(镜像 LoadJarUtils addURL 形态)。
     *  替身类只在夹具 jar 内(编译进临时目录,不在测试 classpath),父加载器不可命中。 */
    @Test
    public void resolve_jarCodeSource_decodesPhysicalPath() throws Exception {
        Path dir = tmp.newFolder("锚 点夹具").toPath();
        Path fixture = bridgeFixture(dir);
        URLClassLoader loader = new URLClassLoader(new URL[0], getClass().getClassLoader());
        java.lang.reflect.Method addURL = URLClassLoader.class.getDeclaredMethod("addURL", URL.class);
        addURL.setAccessible(true);
        addURL.invoke(loader, ClassUrlTools.canonicalJarUrl(fixture.toFile()));
        Class<?> stub = loader.loadClass(STUB_NAME);
        try {
            AdminLocation loc = RuoyiAdminResolver.resolve(stub, VERSION);
            assertEquals(ZIP_ENTRY, loc.getPayloadZipEntry());
            assertEquals(VERSION, loc.getRuoyiVersion());
        } finally {
            loader.close();
        }
    }

    /** 版本门负向:夹具只有其他版本的 zip → ISE 点名期望标记条目。 */
    @Test
    public void resolve_wrongVersion_throwsNamingExpectedMarker() throws Exception {
        Path fixture = bridgeFixtureWithEntries("payload/ruoyi-app-9.9.9-test.zip", payloadZipBytes("9.9.9-test"));
        Class<?> stub = loadStubFromFileUrl(fixture);
        try {
            RuoyiAdminResolver.resolve(stub, VERSION);
            fail("应抛 IllegalStateException");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("构建缺陷"));
            assertTrue("应点名期望标记条目: " + e.getMessage(), e.getMessage().contains(ZIP_ENTRY));
        } finally {
            closeLoader(stub);
        }
    }

    /** 命名空间结构门有牙:zip 对了但 payload/ 下又混进一个 *.jar(=旧平铺布局残留) → ISE 点名
     *  非法条目与共享层后果。这是 core-api 管理台被 ruoyi SPA 壳顶替事故的直接回归锚。 */
    @Test
    public void resolve_jarUnderPayloadNamespace_failsClosed() throws Exception {
        Path dir = tmp.newFolder("ns-" + System.nanoTime()).toPath();
        Path fixture = bridgeFixtureWithEntries(dir,
                new String[] { ZIP_ENTRY, "payload/ruoyi-app-" + VERSION + "/lib-x.jar" },
                new byte[][] { payloadZipBytes(VERSION), libJarBytes() });
        Class<?> stub = loadStubFromFileUrl(fixture);
        try {
            RuoyiAdminResolver.resolve(stub, VERSION);
            fail("payload/ 下混入 *.jar 必须 fail-closed");
        } catch (IllegalStateException e) {
            assertTrue("应点名非法条目: " + e.getMessage(),
                    e.getMessage().contains("payload/ruoyi-app-" + VERSION + "/lib-x.jar"));
            assertTrue("应说明共享层后果: " + e.getMessage(), e.getMessage().contains("ecat-dependent"));
        } finally {
            closeLoader(stub);
        }
    }

    /** 结构门对真实 assembly 形态不误判:jar 内自带零字节目录条目 payload/(assembly 为父目录生成的)
     *  → 放行(devlane 实测首版把目录条目当非法条目拒绝启动,此处钉死)。 */
    @Test
    public void resolve_directoryEntryUnderPayloadNamespace_isAccepted() throws Exception {
        Path dir = tmp.newFolder("ns-dir-" + System.nanoTime()).toPath();
        byte[] stubBytes = compileStub(STUB_NAME, STUB_SOURCE, dir);
        Path fixture = dir.resolve("bridge-fixture.jar");
        try (JarOutputStream out = new JarOutputStream(new FileOutputStream(fixture.toFile()))) {
            out.putNextEntry(new java.util.jar.JarEntry("payload/"));
            out.closeEntry();
            putEntry(out, STUB_NAME + ".class", stubBytes, false);
            putEntry(out, ZIP_ENTRY, payloadZipBytes(VERSION), true);
        }
        Class<?> stub = loadStubFromFileUrl(fixture);
        try {
            AdminLocation loc = RuoyiAdminResolver.resolve(stub, VERSION);
            assertEquals(ZIP_ENTRY, loc.getPayloadZipEntry());
        } finally {
            closeLoader(stub);
        }
    }

    /** 开发态负向:anchor 用 test-classes 目录类(非 jar 载体) → ISE 提示改由 core 装桥接 jar。 */
    @Test
    public void resolve_directoryCodeSource_devMode_throwsWithHint() {
        try {
            RuoyiAdminResolver.resolve(RuoyiAdminResolverTest.class, "X");
            fail("应抛 IllegalStateException");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("integration-ecat-core-ruoyi"));
        }
    }

    /** 版本读取口契约:无 manifest Specification-Version 的类 → ISE。 */
    @Test
    public void readPayloadVersion_missingManifestVersion_throws() {
        try {
            RuoyiAdminResolver.readPayloadVersion(RuoyiAdminResolverTest.class);
            fail("应抛 IllegalStateException");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("Specification-Version"));
        }
    }

    /** 解耦契约:载荷版本取自 manifest Specification-Version,与 Implementation-Version(桥接自身版本)无关——
     *  两者不同时仍取 ruoyi 版本,标记条目/标记 jar 名随之。走真实 Package 机制(URLClassLoader 按夹具 jar 的
     *  manifest 定义 Package),不读 MANIFEST.MF 资源(资源查找可能被 parent-first 带到别的 manifest 上)。 */
    @Test
    public void readPayloadVersion_readsSpecificationVersionNotImplementationVersion() throws Exception {
        Path dir = tmp.newFolder("decoupled-" + System.nanoTime()).toPath();
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.SPECIFICATION_TITLE, "ruoyi");
        manifest.getMainAttributes().put(Attributes.Name.SPECIFICATION_VERSION, VERSION);
        manifest.getMainAttributes().put(Attributes.Name.IMPLEMENTATION_VERSION, "9.9.9-bridge");
        Path fixture = bridgeFixtureWithManifest(dir, manifest, PACKAGED_STUB_NAME, PACKAGED_STUB_SOURCE,
                new String[] { ZIP_ENTRY }, new byte[][] { payloadZipBytes(VERSION) });
        Class<?> stub = loadStubFromJar(fixture, PACKAGED_STUB_NAME);
        try {
            assertEquals("前置:桥接自身版本确实与载荷版本不同", "9.9.9-bridge",
                    stub.getPackage().getImplementationVersion());
            String ruoyiVersion = RuoyiAdminResolver.readPayloadVersion(stub);
            assertEquals("载荷版本须取 Specification-Version", VERSION, ruoyiVersion);
            AdminLocation loc = RuoyiAdminResolver.resolve(stub, ruoyiVersion);
            assertEquals(ZIP_ENTRY, loc.getPayloadZipEntry());
            assertEquals("ruoyi-" + VERSION + ".jar", loc.markerJarName());
        } finally {
            closeLoader(stub);
        }
    }

    // ---------- 夹具与辅助(桥接测试族共用) ----------

    /** 桥接 jar 夹具:替身类在根 + 载荷 zip 条目(STORED,镜像生产 assembly compress=false)。 */
    private Path bridgeFixture() throws IOException {
        return bridgeFixture(tmp.getRoot().toPath());
    }

    private Path bridgeFixture(Path dir) throws IOException {
        return bridgeFixtureWithEntries(dir, new String[] { ZIP_ENTRY }, new byte[][] { payloadZipBytes(VERSION) });
    }

    private Path bridgeFixtureWithEntries(String entryName, byte[] entryBytes) throws IOException {
        return bridgeFixtureWithEntries(tmp.getRoot().toPath(), new String[] { entryName }, new byte[][] { entryBytes });
    }

    /** 桥接 jar 夹具(任意条目集):首条目之外的 payload/ 条目按 STORED 写(镜像生产 jar 对载荷的存法)。 */
    private Path bridgeFixtureWithEntries(Path dir, String[] names, byte[][] bytesList) throws IOException {
        return bridgeFixtureWithManifest(dir, null, STUB_NAME, STUB_SOURCE, names, bytesList);
    }

    /** 桥接 jar 夹具(可选自定义 manifest:镜像生产 assembly 注入的版本属性;替身类名/源码可换)。 */
    private Path bridgeFixtureWithManifest(Path dir, Manifest manifest, String stubName, String stubSource,
            String[] names, byte[][] bytesList) throws IOException {
        byte[] stubBytes = compileStub(stubName, stubSource, dir);
        Path fixture = dir.resolve("bridge-fixture.jar");
        try (JarOutputStream out = manifest == null
                ? new JarOutputStream(new FileOutputStream(fixture.toFile()))
                : new JarOutputStream(new FileOutputStream(fixture.toFile()), manifest)) {
            putEntry(out, stubName.replace('.', '/') + ".class", stubBytes, false);
            for (int i = 0; i < names.length; i++) {
                putEntry(out, names[i], bytesList[i], names[i].startsWith("payload/"));
            }
        }
        return fixture;
    }

    /** 载荷 zip 字节:顶层 marker jar(ruoyi-<ver>.jar)+ lib/ 下一个依赖 jar(镜像 antrun zip-payload 产出)。 */
    static byte[] payloadZipBytes(String version) throws IOException {
        return miniZip(new String[] { "ruoyi-" + version + ".jar", "lib/lib-x.jar" },
                new byte[][] { markerJarBytes(), libJarBytes() });
    }

    /** 标记 jar 内容(迷你库 jar)。 */
    static byte[] markerJarBytes() throws IOException {
        return miniJar("marker-entry", "ruoyi-marker".getBytes("UTF-8"), false);
    }

    /** 依赖 jar 内容(普通 Deflated 迷你 jar)。 */
    static byte[] libJarBytes() throws IOException {
        return miniJar("lib-entry", "lib-x".getBytes("UTF-8"), false);
    }

    /** 替身类经 file: URL 加载器从夹具装出(父加载器无此类,不产生双亲委派污染)。 */
    private Class<?> loadStubFromFileUrl(Path fixture) throws Exception {
        return loadStubFromJar(fixture, STUB_NAME);
    }

    private Class<?> loadStubFromJar(Path fixture, String className) throws Exception {
        URLClassLoader loader = new URLClassLoader(
                new URL[] { fixture.toUri().toURL() }, getClass().getClassLoader());
        return loader.loadClass(className);
    }

    private void closeLoader(Class<?> loaded) throws Exception {
        ClassLoader loader = loaded.getClassLoader();
        if (loader instanceof URLClassLoader) {
            ((URLClassLoader) loader).close();
        }
    }

    /** 测试桩编译(替身类绝不进测试 classpath,落临时目录;className 可带包名,
     *  源文件按 javac 纪律以简单类名落盘)。 */
    static byte[] compileStub(String className, String source, Path dir) throws IOException {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new IllegalStateException("测试环境无系统 JavaCompiler(须 JDK 运行单测)");
        }
        String simpleName = className.substring(className.lastIndexOf('.') + 1);
        Path src = dir.resolve(simpleName + ".java");
        Files.write(src, source.getBytes("UTF-8"));
        // -proc:none:测试 classpath 上的 lombok 不参与桩编译(桩是普通 POJO,注解处理器只会刷栈添噪)
        int rc = compiler.run(null, null, null, "-proc:none", "-d", dir.toString(), src.toString());
        if (rc != 0) {
            throw new IllegalStateException("测试桩编译失败: " + className);
        }
        return Files.readAllBytes(dir.resolve(className.replace('.', '/') + ".class"));
    }

    /** 写 jar 条目;stored=true 时 setMethod+size+CRC(JarOutputStream 对 STORED 的硬要求)。 */
    static void putEntry(JarOutputStream out, String name, byte[] bytes, boolean stored)
            throws IOException {
        ZipEntry entry = new ZipEntry(name);
        if (stored) {
            entry.setMethod(ZipEntry.STORED);
            entry.setSize(bytes.length);
            entry.setCrc(crc32(bytes));
        }
        out.putNextEntry(entry);
        out.write(bytes);
        out.closeEntry();
    }

    /** 迷你 jar 字节(可含 STORED 条目,供夹具逐层组装)。 */
    static byte[] miniJar(String entryName, byte[] entryBytes, boolean stored) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (JarOutputStream out = new JarOutputStream(bos)) {
            putEntry(out, entryName, entryBytes, stored);
        }
        return bos.toByteArray();
    }

    /** 迷你 zip 字节(镜像 antrun zip-payload:条目 STORED、路径原样、顶层 marker jar 居首)。 */
    static byte[] miniZip(String[] names, byte[][] bytesList) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream out = new ZipOutputStream(bos)) {
            for (int i = 0; i < names.length; i++) {
                ZipEntry entry = new ZipEntry(names[i]);
                entry.setMethod(ZipEntry.STORED);
                entry.setSize(bytesList[i].length);
                entry.setCrc(crc32(bytesList[i]));
                out.putNextEntry(entry);
                out.write(bytesList[i]);
                out.closeEntry();
            }
        }
        return bos.toByteArray();
    }

    static long crc32(byte[] bytes) {
        CRC32 crc = new CRC32();
        crc.update(bytes);
        return crc.getValue();
    }
}
