# 组件作用
+ ecat-core微服务架构的模块集成，为core提供集成ruoyi应用能力
+ 私有加载器启动：桥接包内自带**单个 zip 条目** `payload/ruoyi-app-{ruoyi.version}.zip`（ruoyi 纯库 jar + 传递依赖平铺）。桥接作为「被依赖集成」落在所有叶子集成共享的 ecat-dependent 类加载器层，若载荷以 `*.jar` 条目进包，宿主 core 的 LoadJarUtils 会把它们整体挂进这一共享层，ruoyi 的 `static/index.html` 与整套 Spring/MyBatis 类就以 parent-first 对 core-api 等全部兄弟/叶子可见（实测 core-api 管理台被 ruoyi SPA 壳顶替、资源 404）。zip 条目不被宿主过滤器命中，桥接启动时解压到 `.ecat-data/integrations/ecat-core-ruoyi/payload/ruoyi-app-{ruoyi.version}/`（临时目录完成→原子改名，按版本复用），建 parent=桥接自身加载器的私有 URLClassLoader（与旧 fat jar 子加载器拓扑一致）反射启动 `com.ruoyi.RuoYiApplication`，并把它发布为 childClassLoader（env-* 叶子集成的类加载器父）
+ 所有使用若依框架的ecat-integrations的依赖组件
+ 平台数据库托管方与域迁移代理(T-5-9 定稿,实施后生效):持有全平台唯一 PG 连接;租户集成经 loadJarAndVue 注册时**先迁后装**——扫租户 jar 的 db/migration-<域名>/ 目录,两态迁移(无账本建表全量/有账本补刀)成功后才装载其后端,失败=该租户不装载
+ ruoyi-sys 域=第一个租户:ruoyi Spring 就绪后走同一迁移通道(db/migration-ruoyi-sys/),不再单写自迁移代码

# 依赖
依赖 com.ecat 的 integration-ecat-db-migration(迁移引擎，provided，运行期经 trunk 共享类加载层获得)
需要 core ≥ 4.0.4(ecat-config `requires_core: ^4.0.4`):载荷私有加载器用 core 的 EcatClassLoader,其资源查找「自身 jar 优先」保证 ruoyi 应用首页不被共享层里别的集成的同名资源顶替
构建期经迷你解析工程 src/build/payload-resolver.xml 取 `com.ecat:ruoyi` 及其 runtime 传递闭包（排除宿主已提供的 ecat-core）到 `target/payload/ruoyi-app-{ruoyi.version}/`，antrun `zip-payload` 在 prepare-package 打成 STORED zip 进 `target/classes/payload/` 随 assembly 进包（依赖解析交给 Maven；桥接自身 classpath 不含 ruoyi——见下方红线）

# 版本门与红线
+ **版本门**：载荷内 ruoyi 版本由 pom `ruoyi.version` 决定，与桥接自身版本解耦（桥接自身修复只抬桥接版本；换 ruoyi 才抬 `ruoyi.version`，且须先发该版本 ruoyi）。构建期把它写进 manifest `Specification-Version`，启动期按该版本以包内条目 `payload/ruoyi-app-<ruoyi.version>.zip` 精确命中放行，查无此条目=构建缺陷显形，不降级；同一步执行结构门：包内 `payload/` 下出现任何非 zip 条目（尤其 `*.jar`）即拒绝——那意味着载荷会被宿主挂进共享层
+ **不泄漏红线**：pom 永久禁止 `com.ecat:ruoyi` 的 `<dependency>`（任何 scope）；启动期 fail-closed 校验：桥接自身加载器（=共享层）上必须看不到 `com.ruoyi.RuoYiApplication` 字节码与 mapper 探针，私有加载器上启动类代码源必须在解压目录内、mapper 探针恰 1 处（泄漏/重复挂载/载荷缺件一律拒绝启动）；单测 `RuoyiJarAppUnpackedTest`/`RuoyiPayloadUnpackerTest`/`RuoyiAdminResolverTest` 钉死此契约

# 使用介绍
+ 需要使用的集成中添加ecat-config.yml
```
dependencies:
  - artifactId: integration-ecat-core-ruoyi
```

+ 无需 `EcatCoreRuoyiIntegration.yml` 配置文件：构建并安装本集成 jar 后，core 直接装载包内
+ `payload/ruoyi-app-{ruoyi.version}.zip` 载荷（启动期解压到集成数据目录），存量外部路径配置不会再参与启动

## 子集成如何接入数据库迁移(dbm)

> 对应 T-5-9 设计定稿(2026-10-08),实施落地后生效;完整说明与排错见 ecat-db-migration 仓 `docs/使用手册.md`。

**寄居租户(表放平台共享库,env 系集成的标准形态)要做的只有一件事:把脚本放进约定目录。**零 Java 代码、零 pom 依赖、零配置声明:

```
你的集成仓/
└─ src/main/resources/db/migration-<你的域名>/
   └─ V4.0.0__init.sql          ← 你的全部交付物
```

自动发生的时序(无需你参与):你的集成 onStart 首段照常调用 `loadJarAndVue(classLoader, this)` 注册 → 本宿主在方法体首先扫描你的 jar 发现脚本目录 → 把你的表建好/补好 → 然后才装载你的后端。**先迁后装**,迁移失败你的集成起不来(不带病运行)。

日常演进:改结构=加一份新 `V<更高版本>__<描述>.sql`,下次启动自动补刀;已入账的旧脚本禁改动(checksum 拦截)。
铁律:域名 `^[a-z][a-z0-9-]*$`、一 jar 恰一域、目录名=域名逐字符一致。

## 协议声明
1. 核心依赖：本插件基于 **ECAT Core**（Apache License 2.0）开发，Core 项目地址：https://github.com/ecat-project/ecat-core。
2. 插件自身：本插件的源代码采用 [Apache License 2.0] 授权。
3. 合规说明：使用本插件需遵守 ECAT Core 的 Apache 2.0 协议规则，若复用 ECAT Core 代码片段，需保留原版权声明。

### 许可证获取
- ECAT Core 完整许可证：https://github.com/ecat-project/ecat-core/blob/main/LICENSE
- 本插件许可证：./LICENSE

