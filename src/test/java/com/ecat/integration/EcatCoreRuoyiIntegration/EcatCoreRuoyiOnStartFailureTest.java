package com.ecat.integration.EcatCoreRuoyiIntegration;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * onStart 启动失败显形契约回归锁（2026-11-26 devlane 实测缺陷）：嵌入 admin 应用启动失败
 * 不得被吞——旧形态 log.error 后正常返回，core 判定加载成功，状态面谎报 RUNNING，
 * 产品的启用接口以「集成不是停止状态，无法启用」堵死自救路径。
 *
 * <p>技法：桥接夹具 jar 内载荷条目 = 损坏字节（非 zip）——条目存在（onInit 的 resolve 能过），
 * 内容损坏（startNested 在嵌套 Archive 打开处真实失败）。零 mock 走真失败路径。
 * adminLocation 经同包反射注入：onInit 的 resolve 依赖类所载 jar 载体（生产=桥接 jar，
 * 单测 classes 目录形态无载体），与 RuoyiAdminResolver 定位三分支契约一致。
 */
public class EcatCoreRuoyiOnStartFailureTest {

    private static final String PAYLOAD_ENTRY = "payload/ruoyi-admin-9.9.9-test.jar";

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    /** onStart 对嵌套应用启动失败必须上抛（旧形态：log.error 后正常返回 = 吞失败）。 */
    @Test
    public void onStart_nestedLaunchFails_throwsNotSwallow() throws Exception {
        EcatCoreRuoyiIntegration integration = integrationWithCorruptPayload();

        try {
            integration.onStart();
            fail("嵌入应用启动失败必须上抛，不得正常返回（吞失败 = core 误判加载成功）");
        } catch (IllegalStateException e) {
            assertTrue("异常应携带载荷定位信息: " + e.getMessage(),
                    e.getMessage().contains("ruoyi-admin 嵌入应用启动失败"));
            assertNotNull("异常应保留原始 cause", e.getCause());
        }
        assertFalse("失败后不得置就绪旗标", readFlag(integration, "isRuoyiStarted"));
    }

    /** 失败后租户装载守卫仍在：isRuoyiStarted=false 时 loadJarAndVue 显式拒绝。 */
    @Test
    public void onStartFailure_tenantLoadGuardStillRejects() throws Exception {
        EcatCoreRuoyiIntegration integration = integrationWithCorruptPayload();
        try {
            integration.onStart();
            fail("嵌入应用启动失败必须上抛（形态已由上一用例锁定）");
        } catch (IllegalStateException expected) {
            // 只关心失败后的世界状态
        }
        try {
            integration.loadJarAndVue(null, integration);
            fail("桥未就绪时租户装载必须显式拒绝");
        } catch (IllegalStateException e) {
            assertTrue("守卫消息应可见: " + e.getMessage(),
                    e.getMessage().contains("not started yet"));
        }
    }

    // ==================== 夹具 ====================

    /**
     * 构造 onInit 已通过形态的集成：桥接夹具 jar 载荷条目 = 损坏字节。
     * entry 存在 = resolve 定位门能过；内容坏 = startNested 启动失败。
     */
    private EcatCoreRuoyiIntegration integrationWithCorruptPayload() throws Exception {
        File bridgeJar = tmp.newFile("bridge-fixture.jar");
        try (JarOutputStream out = new JarOutputStream(new FileOutputStream(bridgeJar))) {
            out.putNextEntry(new JarEntry(PAYLOAD_ENTRY));
            out.write("this is not a jar".getBytes("UTF-8"));
            out.closeEntry();
        }

        EcatCoreRuoyiIntegration integration = new EcatCoreRuoyiIntegration();
        setField(integration, "adminLocation",
                AdminLocation.nestedEntry(bridgeJar.getAbsolutePath(), PAYLOAD_ENTRY));
        return integration;
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static boolean readFlag(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.getBoolean(target);
    }
}
