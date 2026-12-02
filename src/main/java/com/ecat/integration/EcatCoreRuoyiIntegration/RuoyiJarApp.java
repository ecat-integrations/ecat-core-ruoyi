package com.ecat.integration.EcatCoreRuoyiIntegration;

import com.ecat.core.Integration.IntegrationBase;
import com.ecat.core.Utils.EcatClassLoader;

import java.io.IOException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * ruoyi 嵌入应用启动器(私有加载器形态):载荷解压成普通文件后,建一个 parent=桥接自身加载器
 * 的 URLClassLoader 承载 ruoyi 库 jar 与其依赖闭包,TCCL 切过去后反射 main。与旧 fat jar
 * 的子加载器拓扑逐位一致(parent-first:com.ecat.core.* 永远取宿主那一份,ruoyi/Spring/MyBatis
 * 只在本加载器可见),env-* 叶子集成经 childClassLoader 看到同一个加载器。
 *
 * <p>为什么不把载荷留在桥接自身加载器上:桥接是被依赖集成,落在所有叶子集成共享的
 * ecat-dependent 层;载荷 jar 一旦被宿主挂进这一层,ruoyi 的 static/index.html 与整套
 * Spring/MyBatis 类就以 parent-first 对 core-api 等全部兄弟/叶子可见(实测 core-api 管理台
 * 被 ruoyi SPA 壳顶替、资源 404)。所以载荷以非 .jar 单文件进包(宿主不挂),本类启动前
 * fail-closed 校验「桥接自身加载器上看不到任何 ruoyi 类/资源」。</p>
 *
 * @author coffee
 */
public class RuoyiJarApp {

    /** 启动类(ruoyi 启动类是普通类,main 在私有加载器下反射调用)。 */
    private static final String MAIN_CLASS_NAME = "com.ruoyi.RuoYiApplication";

    /** 启动类字节码资源名(经桥接自身加载器可见=载荷泄漏到共享层的直接证据)。 */
    static final String MAIN_CLASS_RESOURCE = "com/ruoyi/RuoYiApplication.class";

    /** 资源探针:ruoyi 载荷内必有的一份 mapper;私有加载器上可见次数=载荷挂载次数强证据。 */
    static final String MAPPER_PROBE_RESOURCE = "mapper/system/SysDictTypeMapper.xml";

    private Class<?> mainClass;

    /**
     * 私有加载器启动(生产入口,载荷解压到约定数据目录):见 {@link #startUnpacked(ClassLoader, AdminLocation, Path, String[])}。
     */
    public URLClassLoader startUnpacked(ClassLoader bridgeLoader, AdminLocation location, String[] args)
            throws Exception {
        return startUnpacked(bridgeLoader, location, Paths.get(RuoyiPayloadUnpacker.PAYLOAD_DATA_DIR), args);
    }

    /**
     * 私有加载器启动:先校验后解压再启动,任一校验不过即在写盘/动 TCCL/反射 main 之前 fail-closed。
     * 校验零(载荷不泄漏):桥接自身加载器上既看不到启动类字节码也看不到 mapper 探针——看到了
     * 就是载荷被宿主挂进共享 ecat-dependent 层(包内混入 *.jar 条目),对所有兄弟/叶子可见。
     * 之后解压载荷到 payloadRoot → 私有 URLClassLoader(parent=桥接自身加载器,ruoyi 库 jar 居首)。
     * 校验一(类来自载荷):启动类代码源必须在解压目录内。
     * 校验二(恰一次挂载):mapper 探针经私有加载器 getResources 恰可见 1 次。
     * 之后 TCCL→私有加载器、反射 main(main 同步执行,本方法返回即 main 已返回)。
     *
     * @param bridgeLoader 桥接自身类加载器(core EcatClassLoader 继承链;载荷 zip 条目在其上可见)
     * @param location     载荷定位(条目名/版本/标记 jar 名)
     * @param payloadRoot  载荷解压根目录(生产=约定数据目录;显式传入=单测缝)
     * @param args         透传启动类的 main 参数(现行为空数组)
     * @return 私有加载器(loadOption.setChildClassLoader 发布给 env-* 叶子)
     * @throws IllegalStateException 校验失败(原因与实际看到的 URL 全量写进消息)
     */
    URLClassLoader startUnpacked(ClassLoader bridgeLoader, AdminLocation location, Path payloadRoot, String[] args)
            throws Exception {
        if (!(bridgeLoader instanceof URLClassLoader)) {
            throw new IllegalStateException("桥接自身类加载器必须为 URLClassLoader 形态"
                    + "(core EcatClassLoader 继承链),实际=" + bridgeLoader.getClass().getName());
        }
        assertPayloadAbsentFromLoader(bridgeLoader);

        Path payloadDir = RuoyiPayloadUnpacker.unpack(bridgeLoader, location, payloadRoot);
        // 用 core 的集成加载器而非裸 URLClassLoader:core 4.0.4 起其资源查找「自身 jar 优先」——
        // 桥接落共享层,共享层里别的被依赖集成的 static/index.html 等同名资源(全量车道上 core-api
        // 即是)不会顶替 ruoyi 应用自己的;类查找同为 parent-first,拓扑与旧 fat jar 子加载器一致
        // 空构造 + addUrls(与 core LoadJarUtils 同款用法):EcatClassLoader.getURLs() 只报经 addURL 加入的
        // URL,构造器传入的不在其列——按 core 自己的用法走,getURLs() 才是真话
        EcatClassLoader appLoader = new EcatClassLoader(new URL[0], (URLClassLoader) bridgeLoader);
        appLoader.addUrls(payloadUrls(payloadDir, location.markerJarName()));

        Class<?> mainClass = appLoader.loadClass(MAIN_CLASS_NAME);
        Path codeSourcePath = Paths.get(mainClass.getProtectionDomain().getCodeSource().getLocation().toURI());
        if (!codeSourcePath.toAbsolutePath().normalize().startsWith(payloadDir.toAbsolutePath().normalize())) {
            throw new IllegalStateException("启动类必须来自解压载荷目录(代码源须在 " + payloadDir
                    + " 内),实际代码源=" + codeSourcePath + ";类来自载荷之外=双份类,拒绝启动");
        }
        List<URL> probes = Collections.list(appLoader.getResources(MAPPER_PROBE_RESOURCE));
        if (probes.size() != 1) {
            throw new IllegalStateException("资源探针 " + MAPPER_PROBE_RESOURCE + " 经私有加载器可见 "
                    + probes.size() + " 处,须恰 1 处): " + probes
                    + (probes.isEmpty() ? ";载荷不完整" : ";载荷被重复挂载,MyBatis 将以 ResultMap 重复冲突失败")
                    + ",拒绝启动");
        }

        Thread.currentThread().setContextClassLoader(appLoader);

        this.mainClass = mainClass;
        mainClass.getMethod("main", String[].class).invoke(null, (Object) args);

        return appLoader;
    }

    /** 红线:桥接自身加载器(=共享 ecat-dependent 层)上不得出现任何 ruoyi 类/资源。 */
    static void assertPayloadAbsentFromLoader(ClassLoader bridgeLoader) throws IOException {
        URL leaked = bridgeLoader.getResource(MAIN_CLASS_RESOURCE);
        if (leaked != null) {
            throw new IllegalStateException("载荷泄漏到桥接自身加载器(桥接作为被依赖集成落在共享 "
                    + "ecat-dependent 层,这里的每个类/资源都对所有兄弟与叶子集成可见):" + leaked
                    + ";载荷必须以非 .jar 单文件进包,拒绝启动");
        }
        List<URL> probes = Collections.list(bridgeLoader.getResources(MAPPER_PROBE_RESOURCE));
        if (!probes.isEmpty()) {
            throw new IllegalStateException("载荷资源泄漏到桥接自身加载器(资源探针 " + MAPPER_PROBE_RESOURCE
                    + " 可见 " + probes.size() + " 处,须 0 处): " + probes + ",拒绝启动");
        }
    }

    /** 解压目录内全部 jar 的 file: URL,ruoyi 库 jar 居首(其 classes/resources 即应用的 BOOT-INF/classes 等价物)。 */
    private static URL[] payloadUrls(Path payloadDir, String markerJarName) throws IOException {
        List<Path> jars = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(payloadDir, "*.jar")) {
            for (Path jar : ds) {
                jars.add(jar);
            }
        }
        if (jars.isEmpty()) {
            throw new IllegalStateException("解压载荷目录内无任何 jar: " + payloadDir);
        }
        jars.sort(Path::compareTo);
        Path marker = payloadDir.resolve(markerJarName);
        jars.remove(marker);
        jars.add(0, marker);
        List<URL> urls = new ArrayList<>();
        for (Path jar : jars) {
            urls.add(jar.toUri().toURL());
        }
        return urls.toArray(new URL[0]);
    }

    public void loadJarAndVue(URLClassLoader targetClassLoader, IntegrationBase target) throws Exception {
        if (mainClass == null) {
            throw new IllegalStateException("请先调用 startUnpacked 启动应用");
        }
         // 3. 反射调用RuoYiApplication的checkSpringBean方法，检查Bean是否存在
        Method checkBeanMethod = mainClass.getMethod("checkSpringBean", String.class);
        boolean beanExists = (boolean) checkBeanMethod.invoke(null, "ecatRuoyiAdapter");

        if (beanExists) {
            // 4. 反射调用getSpringBean方法，获取EcatRuoyiAdapter实例
            Method getBeanMethod = mainClass.getMethod("getSpringBean", String.class);
            Object adapterObj = getBeanMethod.invoke(null, "ecatRuoyiAdapter");

            // 5. 反射调用EcatRuoyiAdapter的loadJarAndVue方法
            if (adapterObj != null) {
                Class<?> adapterClass = adapterObj.getClass();
                Method loadMethod = adapterClass.getMethod("loadJarAndVue", URLClassLoader.class, IntegrationBase.class);
                loadMethod.invoke(adapterObj, targetClassLoader, target);
                System.out.println("反射调用loadJarAndVue成功");
            }
        } else {
            throw new RuntimeException("Spring容器中未找到名为ecatRuoyiAdapter的Bean");
        }
    }

    public boolean checkSpringBean(String beanName) throws Exception {
        Method checkBeanMethod = mainClass.getMethod("checkSpringBean", String.class);
        boolean beanExists = (boolean) checkBeanMethod.invoke(null, "ecatRuoyiAdapter");
        return beanExists;
    }

    public <T> T getSpringBean(String beanName, Class<T> clazz) throws Exception {
        Method getBeanMethod = mainClass.getMethod("getSpringBean", String.class, Class.class);
        @SuppressWarnings("unchecked")
        T result = (T) getBeanMethod.invoke(
                null,           // 静态方法调用，实例参数为null
                beanName,       // 实际参数1：Bean名称
                clazz    // 实际参数2：Bean类型
        );

        return result;
    }

    public <T> T getSpringBean(Class<T> clazz) throws Exception {
        Method getBeanMethod = mainClass.getMethod("getSpringBean", Class.class);
        @SuppressWarnings("unchecked")
        T result = (T) getBeanMethod.invoke(
                null,           // 静态方法调用，实例参数为null
                clazz    // 实际参数2：Bean类型
        );

        return result;
    }
}
