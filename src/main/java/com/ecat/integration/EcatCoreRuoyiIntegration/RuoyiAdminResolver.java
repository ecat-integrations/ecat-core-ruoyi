package com.ecat.integration.EcatCoreRuoyiIntegration;

import java.io.IOException;
import java.net.URL;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

import com.ecat.core.Utils.ClassUrlTools;

/**
 * ruoyi-admin 定位唯一载体(D46 嵌读形态):自身 jar 嵌入载荷定位(嵌套形态,条目名精确命中=版本门)。
 * 结构性零网络(不持有/不引用任何下载客户端类型)零写盘(全程无文件写入调用)——
 * 启动期消费的都是已构建事实(嵌入载荷),两零由编译面证明,非纪律约束。
 * 工具类形态:全 static+私有构造器;所有异常=IllegalStateException,无吞、无 null 返回。
 */
public final class RuoyiAdminResolver {

    /** 嵌入载荷条目名(带版本,构建期 ${project.version} 生成;精确名命中即版本一致)。 */
    static final String PAYLOAD_ENTRY_FORMAT = "payload/ruoyi-admin-%s.jar";

    private RuoyiAdminResolver() {
    }

    /**
     * ruoyi-admin 定位唯一入口:自身 jar 嵌入载荷嵌读。版本门=条目名精确命中
     * (构建期同 pom 绑定,不二次校验)。任何失败抛 IllegalStateException,fail-closed 无降级。
     *
     * @param anchor        桥接类字面量(自身 jar 定位锚)
     * @param bridgeVersion 桥接自身版本(readBridgeVersion 产物,一对一基准)
     * @return AdminLocation 自身 jar 路径+载荷条目名
     * @throws IllegalStateException 自身包无载荷条目/自身 jar 无法读取/开发态无载体
     */
    public static AdminLocation resolve(Class<?> anchor, String bridgeVersion) {
        String selfJarPath = locateSelfJar(anchor);
        String entryName = String.format(PAYLOAD_ENTRY_FORMAT, bridgeVersion);
        try (JarFile selfJar = new JarFile(selfJarPath)) {
            JarEntry payload = selfJar.getJarEntry(entryName);
            if (payload == null) {
                throw new IllegalStateException("自身 jar 无嵌入载荷=构建缺陷:桥接包内查无条目 " + entryName
                        + "(dependency-plugin copy/fileSet 两块缺失),jar=" + selfJarPath);
            }
        } catch (IOException e) {
            throw new IllegalStateException("自身 jar 无法读取: " + selfJarPath, e);
        }
        return AdminLocation.nestedEntry(selfJarPath, entryName);
    }

    /**
     * 桥接自身版本唯一读取口(单一来源):类所载 jar manifest 的 Implementation-Version
     * (pom 构建期注入,运行时读取,无第二处版本字面量)。
     *
     * @throws IllegalStateException manifest 缺 Implementation-Version(=打包配置缺失,构建流程缺陷显形)
     */
    static String readBridgeVersion(Class<?> anchor) {
        String version = anchor.getPackage().getImplementationVersion();
        if (version == null) {
            throw new IllegalStateException("桥接版本不可得:manifest 无 Implementation-Version"
                    + "(assembly 需注入 Implementation-Version=${project.version})");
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
                + "):请构建并安装 integration-ecat-core-ruoyi fat jar 后由 core 装载");
    }
}
