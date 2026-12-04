package com.ecat.integration.EcatCoreRuoyiIntegration;

import java.io.IOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Enumeration;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

import com.ecat.core.Utils.ClassUrlTools;

/**
 * ruoyi 载荷定位唯一载体(纯读侧):自身 jar 内标记条目精确命中(版本门)+ 载荷命名空间
 * 结构门。不解压、零写盘——物理展开交给 RuoyiPayloadUnpacker 在启动期完成。
 * 结构性零网络(不持有/不引用任何下载客户端类型)。
 * 工具类形态:全 static+私有构造器;所有异常=IllegalStateException,无吞、无 null 返回。
 */
public final class RuoyiAdminResolver {

    /** 载荷 zip 条目名格式(构建期由 pom ${ruoyi.version} 生成)。 */
    static final String PAYLOAD_ZIP_FORMAT = "payload/ruoyi-app-%s.zip";

    /** 桥接 jar 内载荷命名空间:此目录下只允许存在载荷 zip 条目。 */
    private static final String PAYLOAD_NAMESPACE = "payload/";

    private RuoyiAdminResolver() {
    }

    /**
     * ruoyi 载荷版本门唯一入口:自身 jar 内标记条目 {@code payload/ruoyi-app-<ruoyiVersion>.zip}
     * 精确命中才放行(ruoyiVersion=manifest 记录的载荷版本,查无此条目=构建缺陷显形,不降级不猜测)。
     * 同时执行载荷命名空间结构门:payload/ 下出现任何 *.jar 条目即拒绝——宿主(core
     * LoadJarUtils)把集成 jar 内任何目录下的 *.jar 条目一律嵌套挂载,而桥接作为被依赖集成
     * 落在所有叶子集成共享的 ecat-dependent 类加载器上,平铺 jar 会把 ruoyi 的类与资源
     * (含 static/index.html)以 parent-first 泄漏给 core-api 等全部兄弟/叶子集成。
     *
     * @param anchor       桥接类字面量(自身 jar 定位锚)
     * @param ruoyiVersion 载荷内 ruoyi 版本(readPayloadVersion 产物)
     * @return AdminLocation 只含载荷 zip 条目名与 ruoyi 版本
     * @throws IllegalStateException 自身包无标记条目/载荷命名空间混入 jar 条目/自身 jar 无法读取/开发态无 jar 载体
     */
    public static AdminLocation resolve(Class<?> anchor, String ruoyiVersion) {
        String selfJarPath = locateSelfJar(anchor);
        String entry = String.format(PAYLOAD_ZIP_FORMAT, ruoyiVersion);
        try (JarFile selfJar = new JarFile(selfJarPath)) {
            if (selfJar.getJarEntry(entry) == null) {
                throw new IllegalStateException("自身 jar 无载荷 zip=构建缺陷:桥接包内查无标记条目 "
                        + entry + "(payload-resolver/antrun zip-payload 组装缺失或与 manifest 记录的 ruoyi 版本不一致),jar="
                        + selfJarPath);
            }
            assertPayloadNamespaceHasNoJars(selfJar, entry, selfJarPath);
        } catch (IOException e) {
            throw new IllegalStateException("自身 jar 无法读取: jar=" + selfJarPath, e);
        }
        return AdminLocation.payload(entry, ruoyiVersion);
    }

    /** payload/ 下只允许载荷 zip 本身:任何其他文件条目(尤其 *.jar)都意味着载荷以会被宿主挂载的形态进包。
     *  目录条目(名以 / 结尾,零字节)不是文件,assembly 会为 payload/ 自带一条,放行。 */
    private static void assertPayloadNamespaceHasNoJars(JarFile selfJar, String zipEntry, String selfJarPath) {
        Enumeration<JarEntry> entries = selfJar.entries();
        while (entries.hasMoreElements()) {
            JarEntry entry = entries.nextElement();
            String name = entry.getName();
            if (entry.isDirectory() || !name.startsWith(PAYLOAD_NAMESPACE) || name.equals(zipEntry)) {
                continue;
            }
            throw new IllegalStateException("桥接包内载荷命名空间混入非法条目 " + name
                    + "(只允许 " + zipEntry + "):*.jar 条目会被宿主嵌套挂载进共享 ecat-dependent 层,"
                    + "ruoyi 类/资源对所有兄弟与叶子集成可见(实测 core-api 管理台被 ruoyi SPA 壳顶替),jar="
                    + selfJarPath);
        }
    }

    /**
     * 载荷内 ruoyi 版本唯一读取口(单一来源):类所载 jar manifest 的 Specification-Version
     * (pom 构建期由 ruoyi.version 注入,运行时读取,无第二处版本字面量)。Implementation-Version
     * 仍是桥接自身版本,两者解耦:桥接自身修复只抬桥接版本,换 ruoyi 才抬 ruoyi.version。
     * 经 Package 读而不读 MANIFEST.MF 资源:Package 由真正装载本类的加载器按其所在 jar 的 manifest
     * 定义,不会被 parent-first 的资源查找带到别的 manifest(如宿主 core 的)上。
     *
     * @throws IllegalStateException manifest 缺 Specification-Version(=打包配置缺失,构建流程缺陷显形)
     */
    static String readPayloadVersion(Class<?> anchor) {
        String version = anchor.getPackage().getSpecificationVersion();
        if (version == null) {
            throw new IllegalStateException("载荷 ruoyi 版本不可得:manifest 无 Specification-Version"
                    + "(assembly 需注入 Specification-Version=${ruoyi.version})");
        }
        return version;
    }

    /**
     * 自身 jar 物理路径定位(三分支判据):①file: 协议且指向 jar 文件→直接用之;
     * ②jar: 协议(生产形态,core 经 LoadJarUtils 以 jar: URL 装载集成)→解出物理路径;
     * ③其余(file: 指向目录/其他协议)=开发态(IDE classes 目录运行),无嵌入载荷可读。
     * ②解出路径的存在性由「类刚从该 jar 加载出来」的装载事实保证,不加二次文件校验。
     */
    private static String locateSelfJar(Class<?> anchor) {
        URL location = anchor.getProtectionDomain().getCodeSource().getLocation();
        String protocol = location.getProtocol();
        if (!"file".equals(protocol) && !"jar".equals(protocol)) {
            throw devModeException(location);
        }

        try {
            Path path = ClassUrlTools.physicalCodeSourcePath(location).toAbsolutePath();
            if ("file".equals(protocol) && !Files.isRegularFile(path)) {
                throw devModeException(location);
            }
            return path.toString();
        } catch (IOException | URISyntaxException e) {
            throw new IllegalStateException("自身代码源 URL 无法转物理路径: " + location, e);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("自身代码源 URL 不在支持面: " + location, e);
        }
    }

    private static IllegalStateException devModeException(Object location) {
        return new IllegalStateException("开发态无嵌入载荷可读(代码源=" + location
                + "):请构建并安装 integration-ecat-core-ruoyi jar 后由 core 装载");
    }
}
