# 永续王庭

Minecraft Java 1.20.1 群组服项目。Velocity 负责登录和选区，两台 Purpur 负责区服玩法，Fabric Mod 提供客户端界面。

## 构建

使用 JDK 21，在各模块目录运行 `.\gradlew.bat build`。产物位于各自的 `build/libs/`。

| 模块 | 本地编译依赖 |
| --- | --- |
| `src/eternalcourt-gate-client` | Gradle 拉取 Fabric 和 Minecraft 依赖 |
| `src/eternalcourt-gate-proxy` | `cluster/proxy/velocity.jar`、`cluster/proxy/plugins/limboapi-1.1.26.jar` |
| `src/eternalcourt-vault` | `cluster/servers/zone-a/plugins/PlaceholderAPI-2.11.5.jar`、`cluster/servers/zone-a/plugins/ArcartX-2.10.100.jar`、`cluster/downloads/overture-1.0.3.jar` |

从原发布渠道或项目部署备份取得本地编译依赖，按表中路径放置。其余运行组件、版本和校验值见[双端组件清单](docs/06a-双端复审组件清单.md)。

## 部署

1. 补齐 Velocity、Purpur、各插件、MariaDB 和 Redis 的运行包。启动器和维护脚本位于 `cluster/scripts/`。
2. 用 `cluster/servers/zone-a/` 中的静态配置作为区服基线。新部署时复制到各区，再将区服、Velocity 和 Redis 的 `.example` 文件复制为对应配置。Zone-A 和 Zone-B 分别使用端口 `25566` 和 `25567`，各区的服务器名和插件节点 ID 需各自设置。插件原版示例及 Prismatic Arsenal 演示内容可从对应插件包取得。
3. 在本机设置代理及区服共用的转发密钥、Redis 密码和各业务库账号。自研网关和仓库的默认配置留空数据库及 Redis 密码，部署时需配置实际值。恢复已有服务时，沿用该部署的凭据和运行数据。路径、扩区和恢复步骤见[运维记录](docs/06-双端基座代码复审与整改.md)。
4. 将 `src/eternalcourt-vault/ui/ec_vault.yml` 安装到各区的 `plugins/ArcartX/ui/`。仓库分类以该模块的 `src/main/resources/categories.yml` 为基线。

`服务端/` 是原单服部署目录，`客户端/` 是本机整合客户端。游戏存档、玩家与数据库数据、日志、密钥、第三方 JAR 和打包产物由部署端单独管理。
