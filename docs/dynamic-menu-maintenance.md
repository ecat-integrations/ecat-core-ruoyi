# Ecat 动态菜单维护说明

本文说明 Ecat 插件菜单如何与 Ruoyi 标准 `sys_menu` 模型对接，以及动态菜单同步、迁移脚本、`menu_id` 的关系。维护插件页面或排查菜单/权限问题时先读本文。

## 结论摘要

- Ruoyi 的菜单树和授权确实依赖 `menu_id`：
  - `sys_menu.parent_id` 指向父菜单 `menu_id`
  - `sys_role_menu.menu_id` 指向被授权菜单 `menu_id`
- 因此不能假设新菜单的 `menu_id`，也不能硬编码未来的 ID。
- Ecat 的稳定业务身份不是 `menu_id`，而是：
  - 页面/目录：`remark = ecat-sync:<integrationName>/<moduleName>/<routeName>`
  - 按钮历史兼容键：`perms` + `menu_type = 'F'`
  - 按钮当前业务键：`remark = ecat-sync:<...>:<perms>`
- 同步时先用业务键查已有菜单；找到就复用其真实 `menu_id`，找不到才插入，并由 PostgreSQL sequence 分配新 `menu_id`。

## 运行期动态菜单同步

每次集成 jar 加载/启动时，`EcatRuoyiAdapter` 会把插件 jar 中的 `vue-modules/module-config.json` 交给：

```text
EcatMenuSpecBuilder
→ EcatMenuSyncService
→ SysMenuMapper / SysRoleMenuMapper
```

### 时间顺序

1. 集成 jar 声明 `module_routes`。
2. `EcatMenuSpecBuilder` 递归解析 route：
   - `component: Layout` 且有 children -> `M` 目录
   - 普通页面 -> `C` 菜单
   - `buttons[]` -> `F` 按钮权限
3. 每个节点生成稳定业务键：
   - 页面：`ecat-sync:<integration>/<module>/<route>`
   - 按钮：`ecat-sync:<integration>/<module>/<route>:<perms>`
4. `EcatMenuSyncService` 按业务键查询 `sys_menu`。
5. 已存在则复用真实 `menu_id` 并做结构化更新。
6. 不存在则插入，由 `sys_menu_menu_id_seq.nextval` 分配新 `menu_id`。
7. 每个真实 `menu_id` 都会给 `sys_role_menu(role_id=1, menu_id=...)` 授权。
8. 同步返回页面级 `accessPerms`，供 `/webintegration/*` 按当前用户过滤。

## `menu_id` 的角色

`menu_id` 仍然是最重要的数据库主键和关联键：

```text
sys_menu.parent_id    -> sys_menu.menu_id
sys_role_menu.menu_id -> sys_menu.menu_id
```

但动态菜单不能提前知道未来插入行会得到哪个 `menu_id`，所以插入时不写 `menu_id`。

MyBatis 配置：

```xml
useGeneratedKeys="true"
keyProperty="menuId"
keyColumn="menu_id"
```

PostgreSQL 会用：

```sql
nextval('sys_menu_menu_id_seq')
```

分配 ID，并回填到 `SysMenu.menuId`。

后续父子关系、角色授权都使用这个刚回填或查询到的真实 ID。

## 用户自定义保护

同步是 reconcile，不是删除重建。

已有菜单会按业务键复用；用户在菜单管理里手工改过的字段是否覆盖由 `EcatMenuKeys` 规则控制：

- `update_by = ecat-sync` 或空：可被同步纠正；
- 其他人工修改者：保留人工修改；
- 历史 GBK 乱码名称：允许按 JSON 标题纠正。

当前同步不覆盖用户调整的 `visible` / `status` / `order_num`。

## 唯一推荐路径（强制治理原则）

自 2026-10-13 起，插件菜单的唯一推荐/新增路径是：

```text
插件运行态声明（module-config / Java spec）
→ EcatMenuSpecBuilder
→ EcatMenuSyncService
→ sys_menu / sys_role_menu
```

规则：

1. 业务集成（ADM/ASM/QCM 等）的 migration 不得新增 `sys_menu` 菜单/权限种子；
2. 业务集成 migration 不得执行 `INSERT INTO sys_menu(...)`；
3. 不得在 SQL 中写 `menu_id`、`max(menu_id) + 1` 或固定保留段；
4. 新页面、新按钮、新权限统一声明在插件运行态配置或 Java spec 中；
5. 由 `EcatMenuSyncService` 使用 `sys_menu_menu_id_seq` 分配新 `menu_id`；
6. `ruoyi-sys V4.0.0__init.sql` 是唯一例外：它作为 Ruoyi 全量基线可携带历史种子 ID，但末尾必须 `setval` 到 `max(menu_id)`。

原因：

1. `sys_menu` 是 Ruoyi 平台共享表，不是业务集成的私有表；
2. 插件菜单身份应由稳定业务键和运行态配置表达，不应由 SQL 固定/猜测 `menu_id`；
3. Java 同步能拿到 `RETURNING` / `useGeneratedKeys` 的真实 `menu_id`，再建立 `parent_id` 和 `sys_role_menu`；
4. 单一路径可避免 SQL 种子、动态同步、sequence 三者漂移。

> QCM `V4.0.0__init.sql` 中的 `sys_menu` 种子属于旧方案，不再作为新增菜单的参考模板。后续重基线或清理时应移除这类 SQL 菜单写入，并确保插件运行态声明覆盖全部所需菜单/权限。

## 新增功能的处理

插件后续新增页面或按钮时，按业务键判断：

| 场景 | 结果 |
|---|---|
| 新 route 不存在 | 插入新 C 菜单，sequence 分配新 `menu_id` |
| 新按钮不存在 | 插入新 F 权限，sequence 分配新 `menu_id` |
| 已有 route 存在 | 复用原 `menu_id`，更新结构化字段 |
| 已有按钮 perms 存在 | 复用原 `menu_id`，不重复插入 |
| route 改名 | 当前会视为新业务键并插入新菜单；旧行不会通用自动删除 |

如果插件功能下线或 route 改名，需要显式迁移/清理旧菜单；当前动态同步没有通用的“按旧配置删除全部失效菜单”能力。

## 迁移脚本中的历史菜单写法

QCM 当前 `V4.0.0__init.sql` 中仍保留了修正后的菜单种子逻辑，这是旧方案在 pre-release 重基线中的过渡形态：

```sql
DECLARE
    menu bigint;
BEGIN
    IF EXISTS (...) THEN
        SELECT menu_id INTO menu
        FROM sys_menu
        WHERE menu_name = '质控任务计划'
          AND menu_type = 'C';
    ELSE
        INSERT INTO sys_menu(...)
        VALUES (...)
        RETURNING menu_id INTO menu;
    END IF;

    INSERT INTO sys_menu(..., parent_id, ...)
    VALUES (..., menu, ...);
END;
```

它只应被理解为历史兼容/过渡形态，不是新增集成菜单的推荐路径。后续新增功能必须走 Java 动态菜单路径；若再次获得重基线窗口，应移除 QCM migration 中的 `sys_menu` 写入，并确保 `module-config.json` / Java spec 覆盖全部所需菜单与权限。

## 运行期 Java 同步与迁移脚本的关系

`sys_menu` 的唯一推荐新增路径是 Java 动态同步。migration 中的历史菜单写入只应作为已存在旧基线的过渡理解，不应继续扩散。

| 路径 | 状态 | 职责 | 身份匹配 |
|---|---|---|---|
| Java `EcatMenuSyncService` | 推荐/唯一新增路径 | 每次集成 jar 加载/启动，把插件 `module-config.json` reconcile 到 Ruoyi 菜单模型 | 按 `remark` 稳定业务键；按钮可按 `perms + F` 兼容 |
| QCM `V4.0.0__init.sql` 菜单块 | legacy / 过渡 | 历史 QCM 初始菜单/权限种子 | QCM 内按名称/语义键和 `RETURNING menu_id` |

## ID 分配纪律

为避免 `sys_menu_pkey` 冲突，统一规则：

1. Ruoyi-sys 全量基线可以显式携带历史种子 ID，但末尾必须：

   ```sql
   SELECT setval('sys_menu_menu_id_seq', max(menu_id), true);
   ```

2. ADM / ASM / QCM 等域迁移新增菜单不得显式写 `menu_id`；
3. 不得使用 `max(menu_id) + 1`；
4. 业务集成 migration 不得新增 `sys_menu` 菜单/权限种子；
5. 不得为运行期动态菜单预留后又被 sequence 占用的固定段；
6. Java 动态菜单插入也不写 `menu_id`；
7. 所有新增 `sys_menu` 统一由 `sys_menu_menu_id_seq` 分配。

## 排查入口

按稳定业务键查菜单：

```sql
SELECT menu_id, parent_id, menu_name, menu_type, perms, visible, status, remark
FROM sys_menu
WHERE remark = 'ecat-sync:<integration>/<module>/<route>';
```

按权限查按钮：

```sql
SELECT menu_id, parent_id, menu_name, menu_type, perms, remark
FROM sys_menu
WHERE perms = 'xxx:action'
  AND menu_type = 'F';
```

检查 sequence 是否落后：

```sql
SELECT last_value, is_called,
       (SELECT max(menu_id) FROM sys_menu) AS max_menu_id
FROM sys_menu_menu_id_seq;
```

如果 `last_value < max(menu_id)`，说明有显式 ID 写入后没有同步 sequence，需要先定位写入来源，再统一修复 ID 分配策略。
