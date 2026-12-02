package com.ecat.integration.EcatCoreRuoyiIntegration;

import lombok.Value;

/**
 * ruoyi 载荷定位结果值对象(进程内瞬态,无持久化):只含载荷 zip 条目名与版本。
 * 载荷在桥接 jar 内是单个 zip 条目(宿主 .jar 过滤器不命中、不挂载),物理展开由
 * RuoyiPayloadUnpacker 在启动期解压到数据目录完成,本对象不持有任何物理路径。
 * 强类型禁字符串复合编码。
 */
@Value
class AdminLocation {

    /** 载荷 zip 条目名(桥接 jar 内路径,含版本=版本门)。 */
    String payloadZipEntry;
    /** 载荷版本(=桥接自身版本,锁步锁死)。 */
    String version;

    static AdminLocation payload(String payloadZipEntry, String version) {
        return new AdminLocation(payloadZipEntry, version);
    }

    /** 数据目录下的解压目录名(按版本分目录,升级换目录)。 */
    String unpackDirName() {
        return "ruoyi-app-" + version;
    }

    /** 载荷标记 jar 文件名(zip 内顶层条目 ruoyi-<ver>.jar,解压完整性的判据)。 */
    String markerJarName() {
        return "ruoyi-" + version + ".jar";
    }

    String describe() {
        return "ZIP_PAYLOAD entry=" + payloadZipEntry + " version=" + version;
    }
}
