package com.ecat.integration.EcatCoreRuoyiIntegration;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.FileOutputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.jar.JarOutputStream;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.ecat.core.Utils.ClassUrlTools;
import com.ecat.core.Utils.EcatClassLoader;
import com.ecat.core.Utils.loader.archive.Archive;
import com.ecat.core.Utils.loader.archive.JarFileArchive;

/**
 * 私有加载器启动单测:夹具=测试内造「桥接 jar」(载荷 zip 条目 STORED)+按 core LoadJarUtils
 * 同款过滤器建 EcatClassLoader 当桥接自身加载器。钉死四件事:①main 真执行、返回的是
 * parent=桥接加载器的私有加载器、TCCL 已切;②桥接自身加载器上零 ruoyi 类/资源(不泄漏到
 * 共享层);③载荷泄漏有牙(旧平铺 *.jar 布局形态)→ fail-closed 且不写盘;④重复/缺失 mapper
 * 探针 → fail-closed。main 同步执行,标记文件断言确定性,零 sleep。
 */
public class RuoyiJarAppUnpackedTest {

    /** 桩启动类:包名对齐真启动类(RuoyiJarApp 加载常量),main 同步写标记文件。 */
    private static final String APP_CLASS = "com.ruoyi.RuoYiApplication";
    private static final String APP_SOURCE = "package com.ruoyi;\n"
            + "import java.nio.file.Files;\n"
            + "import java.nio.file.Paths;\n"
            + "public class RuoYiApplication {\n"
            + "    public static void main(String[] args) throws Exception {\n"
            + "        Files.write(Paths.get(args[0]), \"started\".getBytes(\"UTF-8\"));\n"
            + "    }\n"
            + "}\n";
    private static final String STUB_NAME = "BridgeAnchorStub";
    private static final String STUB_SOURCE = "public class BridgeAnchorStub {\n"
            + "    public static void main(String[] args) {\n"
            + "    }\n"
            + "}\n";

    // 载荷版本带 -test 后缀:条目名 payload/ruoyi-app-4.1.0-test.zip 与构建产物 target/classes/payload/ruoyi-app-4.1.0.zip
    // 永不相撞——夹具依赖父链上没有同名资源才成立,parent-first 的旧 core 下会被真 zip 顶替(12-03 负向自检实录)
    private static final String PAYLOAD_VERSION = "4.1.0-test";
    private static final String ZIP_ENTRY = "payload/ruoyi-app-" + PAYLOAD_VERSION + ".zip";
    private static final String APP_CLASS_RESOURCE = "com/ruoyi/RuoYiApplication.class";
    private static final String MAPPER_RESOURCE = "mapper/system/SysDictTypeMapper.xml";
    /** ruoyi 应用自己的首页(载荷内 static/index.html)与共享层诱饵(core-api 管理台同名资源)。 */
    private static final String INDEX_RESOURCE = "static/index.html";
    private static final byte[] OWN_INDEX_BYTES = "ruoyi-spa".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    private static final byte[] DECOY_INDEX_BYTES =
            "core-api-console".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    private static final byte[] MAPPER_BYTES =
            "<mapper namespace=\"stub\"/>".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    private final AdminLocation location = AdminLocation.payload(ZIP_ENTRY, PAYLOAD_VERSION);

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    /** ① 主链:私有加载器上启动——main 真执行、返回加载器 parent=桥接加载器且首 URL 是标记 jar、
     *  TCCL 已切;桥接自身加载器上看不到任何 ruoyi 类/资源。 */
    @Test
    public void start_launchesMainOnPrivateLoaderChildOfBridgeLoader() throws Exception {
        Path marker = tmp.getRoot().toPath().resolve("start-marker.txt");
        Path dataRoot = tmp.newFolder("data").toPath();
        URLClassLoader parent = emptyParent();
        URLClassLoader bridge = zipLayoutBridge(payloadZipBytes(true), parent);
        try {
            URLClassLoader app = new RuoyiJarApp().startUnpacked(bridge, location, dataRoot,
                    new String[] { marker.toAbsolutePath().toString() });

            assertNotSame("返回的必须是私有加载器,不是桥接自身加载器", bridge, app);
            assertSame("私有加载器的 parent 必须是桥接自身加载器(与旧子加载器拓扑一致)", bridge, app.getParent());
            assertTrue("应用加载器必须是 core 的集成加载器(资源自身优先语义来自它)",
                    app instanceof com.ecat.core.Utils.EcatClassLoader);
            try (java.io.InputStream in = app.getResourceAsStream(INDEX_RESOURCE)) {
                assertEquals("ruoyi 应用必须拿到自己 jar 里的首页", "ruoyi-spa",
                        new java.io.ByteArrayOutputStream() {{
                            byte[] b = new byte[64];
                            int n;
                            while ((n = in.read(b)) != -1) {
                                write(b, 0, n);
                            }
                        }}.toString("UTF-8"));
            }
            assertTrue("ruoyi 库 jar 必须居首: " + app.getURLs()[0],
                    app.getURLs()[0].toString().endsWith("/ruoyi-app-" + PAYLOAD_VERSION + "/ruoyi-" + PAYLOAD_VERSION + ".jar"));
            assertTrue("main 必须真执行(标记文件出现): " + marker,
                    Files.exists(marker) && "started".equals(new String(Files.readAllBytes(marker), "UTF-8")));
            assertSame("上下文类加载器应已切到私有加载器", app, Thread.currentThread().getContextClassLoader());

            Path codeSource = Paths.get(app.loadClass(APP_CLASS).getProtectionDomain().getCodeSource().getLocation().toURI());
            assertTrue("启动类代码源必须在解压目录内: " + codeSource,
                    codeSource.startsWith(dataRoot.resolve("ruoyi-app-" + PAYLOAD_VERSION)));
            assertNull("桥接自身加载器(共享层)上不得见启动类", bridge.getResource(APP_CLASS_RESOURCE));
            assertTrue("桥接自身加载器(共享层)上不得见 mapper 探针",
                    Collections.list(bridge.getResources(MAPPER_RESOURCE)).isEmpty());
        } finally {
            Thread.currentThread().setContextClassLoader(getClass().getClassLoader());
            closeAll(bridge, parent);
        }
    }

    /** ⑥ 共享层诱饵不顶替(dev-2 全量车道实录:core-api 作为被依赖集成进了共享层,其 static/index.html
     *  顶替了 ruoyi 应用自己的首页):桥接加载器父链上放一份 core-api 风格的 static/index.html → 应用
     *  加载器仍拿到载荷里的 ruoyi 首页。语义来自 core 4.0.4 的资源自身优先,故 pom/requires_core 钉 ≥4.0.4。 */
    @Test
    public void start_appKeepsOwnStaticIndexAgainstSharedLayerDecoy() throws Exception {
        Path marker = tmp.getRoot().toPath().resolve("decoy-marker.txt");
        Path dataRoot = tmp.newFolder("data").toPath();
        Path decoyJar = singleEntryJar("shared-decoy", INDEX_RESOURCE, DECOY_INDEX_BYTES);
        URLClassLoader parent = new URLClassLoader(
                new URL[] { ClassUrlTools.canonicalJarUrl(decoyJar.toFile()) }, getClass().getClassLoader());
        URLClassLoader bridge = zipLayoutBridge(payloadZipBytes(true), parent);
        try {
            URLClassLoader app = new RuoyiJarApp().startUnpacked(bridge, location, dataRoot,
                    new String[] { marker.toAbsolutePath().toString() });
            java.io.InputStream in = app.getResourceAsStream(INDEX_RESOURCE);
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] b = new byte[64];
            int n;
            while ((n = in.read(b)) != -1) {
                bos.write(b, 0, n);
            }
            in.close();
            assertEquals("ruoyi-spa", bos.toString("UTF-8"));
            assertEquals("诱饵在父链上可见(模拟共享层),但应用自身那份优先", "core-api-console",
                    readAll(bridge.getResourceAsStream(INDEX_RESOURCE)));
            assertTrue("main 真执行", Files.exists(marker));
        } finally {
            closeAll(bridge, parent);
        }
    }

    /** ③ 泄漏有牙:载荷以平铺 *.jar 进包(旧布局)→ 宿主同款过滤器把它挂上桥接加载器 → start 必须
     *  ISE 点名泄漏,且在任何写盘之前(数据根下不得出现解压目录)。 */
    @Test
    public void start_payloadLeakedToBridgeLoader_failsClosedBeforeWriting() throws Exception {
        Path dataRoot = tmp.newFolder("data").toPath();
        URLClassLoader parent = emptyParent();
        URLClassLoader bridge = flatLayoutBridge(payloadJarBytes(true), parent);
        try {
            new RuoyiJarApp().startUnpacked(bridge, location, dataRoot, new String[0]);
            fail("载荷泄漏到桥接自身加载器必须 fail-closed");
        } catch (IllegalStateException e) {
            assertTrue("消息应点名泄漏与共享层: " + e.getMessage(), e.getMessage().contains("泄漏"));
            assertTrue(e.getMessage().contains("ecat-dependent"));
        } finally {
            closeAll(bridge, parent);
        }
        try (java.nio.file.DirectoryStream<Path> ds = Files.newDirectoryStream(dataRoot)) {
            assertFalse("泄漏校验失败不得写盘", ds.iterator().hasNext());
        }
    }

    /** ④ 第二来源有牙:同一 mapper 资源又出现在父加载器的 jar 里(=载荷经另一条路径挂进共享层的
     *  等价形态,车道实测 MyBatis ResultMap 冲突即此) → 第 0 道泄漏门先于任何写盘 fail-closed。 */
    @Test
    public void start_mapperVisibleOnBridgeLayer_failsClosedAsLeak() throws Exception {
        Path dataRoot = tmp.newFolder("data").toPath();
        Path dupJar = singleEntryJar("dup-mapper", MAPPER_RESOURCE, MAPPER_BYTES);
        URLClassLoader parent = new URLClassLoader(
                new URL[] { ClassUrlTools.canonicalJarUrl(dupJar.toFile()) }, getClass().getClassLoader());
        URLClassLoader bridge = zipLayoutBridge(payloadZipBytes(true), parent);
        try {
            new RuoyiJarApp().startUnpacked(bridge, location, dataRoot, new String[0]);
            fail("mapper 经第二来源进入桥接加载器层必须 fail-closed");
        } catch (IllegalStateException e) {
            assertTrue("消息应点名泄漏: " + e.getMessage(), e.getMessage().contains("泄漏"));
            assertTrue("消息应点名探针资源: " + e.getMessage(), e.getMessage().contains(MAPPER_RESOURCE));
        } finally {
            closeAll(bridge, parent);
        }
        try (java.nio.file.DirectoryStream<Path> ds = Files.newDirectoryStream(dataRoot)) {
            assertFalse("泄漏校验失败不得写盘", ds.iterator().hasNext());
        }
    }

    /** ⑤ 载荷不完整有牙:类在载荷内但 mapper 探针 0 处(载荷装配缺件) → ISE 点名载荷不完整。 */
    @Test
    public void start_missingMapperProbe_failsClosedAsIncomplete() throws Exception {
        Path dataRoot = tmp.newFolder("data").toPath();
        URLClassLoader parent = emptyParent();
        URLClassLoader bridge = zipLayoutBridge(payloadZipBytes(false), parent);
        try {
            new RuoyiJarApp().startUnpacked(bridge, location, dataRoot, new String[0]);
            fail("载荷不完整必须 fail-closed");
        } catch (IllegalStateException e) {
            assertTrue("消息应点名载荷不完整: " + e.getMessage(), e.getMessage().contains("载荷不完整"));
            assertTrue("消息应点名探针资源: " + e.getMessage(), e.getMessage().contains(MAPPER_RESOURCE));
        } finally {
            closeAll(bridge, parent);
        }
    }

    // ---------- 夹具:镜像 core LoadJarUtils 的建 loader 方式 ----------

    /** 按 LoadJarUtils 同款路径建桥接自身加载器:JarFileArchive 嵌套 archive URL 收集
     *  (过滤器逐字一致——所以夹具里任何 *.jar 条目都会被挂上,与生产宿主行为一致)+主 jar URL 收尾。 */
    private URLClassLoader bridgeLoader(Path bridgeJar, URLClassLoader parent) throws Exception {
        List<URL> urls = new ArrayList<>();
        try (Archive archive = new JarFileArchive(bridgeJar.toFile())) {
            for (Iterator<Archive> it = archive.getNestedArchives(
                    entry -> (entry.isDirectory() && entry.getName().equals("BOOT-INF/classes/"))
                            || entry.getName().endsWith(".jar"),
                    entry -> true); it.hasNext(); ) {
                urls.add(it.next().getUrl());
            }
        }
        urls.add(ClassUrlTools.canonicalJarUrl(bridgeJar.toFile()));
        return new EcatClassLoader(urls.toArray(new URL[0]), parent);
    }

    private URLClassLoader emptyParent() {
        return new URLClassLoader(new URL[0], getClass().getClassLoader());
    }

    /** 造桥接 jar(新布局):自身桩类 + STORED 载荷 zip 条目。 */
    private URLClassLoader zipLayoutBridge(byte[] zipBytes, URLClassLoader parent) throws Exception {
        return bridgeLoader(bridgeJar(ZIP_ENTRY, zipBytes), parent);
    }

    /** 造桥接 jar(旧布局,泄漏形态):自身桩类 + STORED 平铺载荷 jar 条目(payload/ 下 *.jar)。 */
    private URLClassLoader flatLayoutBridge(byte[] payloadJarBytes, URLClassLoader parent) throws Exception {
        return bridgeLoader(
                bridgeJar("payload/ruoyi-app-" + PAYLOAD_VERSION + "/ruoyi-app-fake.jar", payloadJarBytes), parent);
    }

    private Path bridgeJar(String payloadEntry, byte[] payloadBytes) throws Exception {
        Path dir = tmp.newFolder("bridge-" + System.nanoTime()).toPath();
        Path jar = dir.resolve("bridge-fixture.jar");
        try (JarOutputStream out = new JarOutputStream(new FileOutputStream(jar.toFile()))) {
            RuoyiAdminResolverTest.putEntry(out, STUB_NAME + ".class",
                    RuoyiAdminResolverTest.compileStub(STUB_NAME, STUB_SOURCE, dir), false);
            RuoyiAdminResolverTest.putEntry(out, payloadEntry, payloadBytes, true);
        }
        return jar;
    }

    /** 新布局载荷 zip 字节:顶层标记 jar(启动类桩+可选 mapper)+ lib/ 依赖 jar。 */
    private byte[] payloadZipBytes(boolean withMapper) throws Exception {
        return RuoyiAdminResolverTest.miniZip(
                new String[] { location.markerJarName(), "lib/lib-x.jar" },
                new byte[][] { payloadJarBytes(withMapper), RuoyiAdminResolverTest.libJarBytes() });
    }

    /** 载荷 jar 字节:启动类桩(+可选 mapper 探针资源)。 */
    private byte[] payloadJarBytes(boolean withMapper) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (JarOutputStream out = new JarOutputStream(bos)) {
            RuoyiAdminResolverTest.putEntry(out, APP_CLASS_RESOURCE,
                    RuoyiAdminResolverTest.compileStub(APP_CLASS, APP_SOURCE, tmp.getRoot().toPath()), false);
            RuoyiAdminResolverTest.putEntry(out, INDEX_RESOURCE, OWN_INDEX_BYTES, false);
            if (withMapper) {
                RuoyiAdminResolverTest.putEntry(out, MAPPER_RESOURCE, MAPPER_BYTES, false);
            }
        }
        return bos.toByteArray();
    }

    /** 单条目 jar(父加载器挂载用:重复 mapper)。 */
    private Path singleEntryJar(String dirName, String entryName, byte[] content) throws Exception {
        Path dir = tmp.newFolder(dirName + "-" + System.nanoTime()).toPath();
        Path jar = dir.resolve("extra.jar");
        try (JarOutputStream out = new JarOutputStream(new FileOutputStream(jar.toFile()))) {
            RuoyiAdminResolverTest.putEntry(out, entryName, content, false);
        }
        return jar;
    }

    private static String readAll(java.io.InputStream in) throws Exception {
        try {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] b = new byte[64];
            int n;
            while ((n = in.read(b)) != -1) {
                bos.write(b, 0, n);
            }
            return bos.toString("UTF-8");
        } finally {
            in.close();
        }
    }

    private void closeAll(URLClassLoader... loaders) throws Exception {
        for (URLClassLoader loader : loaders) {
            if (loader != null) {
                loader.close();
            }
        }
    }
}
