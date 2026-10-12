package com.ecat.integration.EcatCoreRuoyiIntegration;

import lombok.Value;

/**
 * ruoyi-admin 定位结果值对象(进程内瞬态,无持久化)。
 * 唯一形态=自身包嵌入载荷(嵌读形态,走 RuoyiJarApp.startNested);
 * 强类型禁字符串复合编码。
 */
@Value
class AdminLocation {

    /** 桥接自身 jar 绝对路径(嵌读输入)。 */
    String bridgeJarPath;
    /** 载荷条目名(自带版本,精确名=版本门)。 */
    String adminEntryName;

    static AdminLocation nestedEntry(String bridgeJarPath, String adminEntryName) {
        return new AdminLocation(bridgeJarPath, adminEntryName);
    }

    String describe() {
        return "NESTED_ENTRY bridge=" + bridgeJarPath + " entry=" + adminEntryName;
    }
}
