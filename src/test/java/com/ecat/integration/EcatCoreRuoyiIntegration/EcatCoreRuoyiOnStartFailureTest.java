package com.ecat.integration.EcatCoreRuoyiIntegration;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.lang.reflect.Field;

import org.junit.Test;

/**
 * onStart 启动失败显形契约回归锁（2026-11-26 devlane 实测缺陷）：嵌入 ruoyi 应用启动失败
 * 不得被吞——旧形态 log.error 后正常返回，core 判定加载成功，状态面谎报 RUNNING，
 * 产品的启用接口以「集成不是停止状态，无法启用」堵死自救路径。
 *
 * <p>失败形态随私有加载器形态换口径：单测环境（测试 classpath 上没有载荷 zip 条目）就是
 * startUnpacked 解压门的真实失败路径——零 mock 走真失败，失败必须在 onStart 边界显形为
 * ISE 且不置就绪旗标。载荷定位按 onInit 契约先行就位（onStart 只在 onInit 成功后运行）。</p>
 */
public class EcatCoreRuoyiOnStartFailureTest {

    private static final AdminLocation LOCATION = AdminLocation.payload("payload/ruoyi-app-4.0.0.zip", "4.0.0");

    /** onStart 对嵌入应用启动失败必须上抛（旧形态：log.error 后正常返回 = 吞失败）。 */
    @Test
    public void onStart_payloadMissing_throwsNotSwallow() throws Exception {
        EcatCoreRuoyiIntegration integration = new EcatCoreRuoyiIntegration();
        setField(integration, "adminLocation", LOCATION);

        try {
            integration.onStart();
            fail("嵌入应用启动失败必须上抛，不得正常返回（吞失败 = core 误判加载成功）");
        } catch (IllegalStateException e) {
            assertTrue("异常应携带启动失败语境: " + e.getMessage(),
                    e.getMessage().contains("ruoyi 嵌入应用启动失败"));
            assertNotNull("异常应保留原始 cause(解压门的真实失败原因)", e.getCause());
            assertTrue("cause 应点名载荷条目缺失: " + e.getCause().getMessage(),
                    e.getCause().getMessage().contains(LOCATION.getPayloadZipEntry()));
        }
        assertFalse("失败后不得置就绪旗标", readFlag(integration, "isRuoyiStarted"));
    }

    /** 失败后租户装载守卫仍在：isRuoyiStarted=false 时 loadJarAndVue 显式拒绝。 */
    @Test
    public void onStartFailure_tenantLoadGuardStillRejects() throws Exception {
        EcatCoreRuoyiIntegration integration = new EcatCoreRuoyiIntegration();
        setField(integration, "adminLocation", LOCATION);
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
