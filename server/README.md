# WorldRelay 服务端

全局 OP 名单由本机管理接口维护，持久保存在用户文件旁的 `<用户文件名>.operators.json`，独立于世界快照；最多 128 个账号。管理员通过 admin 用户管理页设置 1–4 级权限或撤销。共享世界客户端不读写本机 `ops.json`，启动前加载中心名单，运行中按心跳同步。正版与离线模式均使用实际登录的账号名匹配已注册账号，并以实际 Minecraft UUID 生成内存条目。

管理监听器提供 `GET /api/v1/operators`、`POST /api/v1/operators/set`（`username`、`level`、`expectedRevision`）和 `POST /api/v1/operators/remove`（`username`、`expectedRevision`）。版本冲突返回 409，不覆盖新配置。业务监听器仅提供只读同步 `POST /api/v1/worlds/operators`，需要鉴权和当前房主的 `worldId`、`deviceId`、`sessionId`、`epoch`，以及 `appliedRevision`（首次为 -1）。响应携带任期与配置版本；版本相同返回 `unchanged:true`，否则返回完整名单。客户端与服务端须一并更新，首次拉取失败时保留所有权并阻止开服。

**一台小服务器保存存档，朋友轮流当房主，同一个世界接着玩。**

服务端提供存档交接、历史备份和连接转发，无需安装 Minecraft 服务端。原生版无需 Java，JAR 版需要 Java 21+。

默认面向 5 人以内的朋友联机，实际可承载的联机规模还取决于房主的电脑和家庭上行带宽。

## 自动保存检查点

在协调服务的 `server.properties` 中设置 `checkpoint.auto-interval-minutes`，修改后重启协调服务生效。默认值 `0` 关闭自动检查点。设为 `30` 时，当前房主在线托管满 30 分钟后会自动创建并上传检查点，每次检查点处理结束后重新计时。原有的手动检查点命令仍可使用。

## 在线配置助手

如果不想研究 WorldReplay 的配置文件，或有些配置项看不明白，可以让 AI 来帮你填写配置项，注意对话中不要暴露你的私钥等隐私信息：

+ https://chatgpt.com/s/t_6b13f344cb808191a02bdc82c43393b4
+ https://www.doubao.com/thread/xtIp9u6SkRgtZxtSF

## 安装与运维

适用于 **Ubuntu 22.04+ / Debian 12+，x64 或 ARM64**。准备 Bash、`curl`、`tar`、`sha256sum`、`flock`、`rsync` 和 `rrsync`。原生 ARM64 版需要 glibc 2.28+。JAR 版需要 Java 21 或更高版本。

按账户类型从源码仓库的 `server/` 目录下载一个对应的部署脚本，放入一个专门存放 WorldRelay 文件的目录。安装会检查脚本所在目录，发现其他文件时会退出。直接运行脚本进入菜单，可选择安装并初始化、启动、重启、停机、卸载、更新或启动管理器。

### 有 sudo，使用专用账户

需要已安装 OpenSSH 服务端和 systemd。下载 [worldrelay-sudo.sh](https://github.com/EmptyDreams/WorldRelay/blob/master/server/worldrelay-sudo.sh) 后运行。

```bash
sudo bash worldrelay-sudo.sh
```

选择「安装并初始化」后，按提示输入新建的专用账户名，直接回车使用 `worldrelay`。程序和数据将部署到该账户的主目录（例如 `/home/worldrelay`）。脚本会设置 OpenSSH 公钥登录和 systemd 服务。

账号保存在脚本同目录的 `worldrelay-account.txt`。如果这个文件丢失，下次选择需要专用账户的操作时会提示输入原账户名，核对部署记录后重新保存。

安装完成后，检查主目录内的 `server.properties`，配置 SSH 公网地址和端口，然后在菜单中选择「启动」。

### 普通账户，在脚本所在目录部署

使用普通账户运行 [worldrelay-user.sh](https://github.com/EmptyDreams/WorldRelay/blob/master/server/worldrelay-user.sh)。管理员需事先为该账户启用 SSH 公钥登录。

```bash
bash worldrelay-user.sh
```

选择「安装并初始化」，安装完成后，检查同目录的 `server.properties`，再选择「启动」。服务在后台运行，日志追加到 `server.log`。

### 下载镜像与中断恢复

选择「安装并初始化」或「更新」后，按提示输入服务端 Release 版本（例如 `0.5.0`）或完整标签（例如 `server-0.5.0`），再选择原生版或 JAR 版。要安装使用旧格式发布的版本，请输入完整的旧标签，例如 `server-v0.4.1`。

选择下载来源时，直接回车或选 `1` 使用 GitHub 直连。选 `2` 使用内置的 GH-Proxy（`gh-proxy.org`），脚本会自动拼接下载地址。选 `3` 手动填写镜像地址，脚本会根据所选标签显示示例。

自定义镜像地址可以是包含组合包和 `SHA256SUMS` 的 HTTP(S) 目录，例如 `https://mirror.example/https://github.com/EmptyDreams/WorldRelay/releases/download/server-0.5.0`。也可以填写以 `.tar.gz` 结尾的组合包链接，脚本会在同一目录下载 `SHA256SUMS`。

首次安装默认使用原生版，更新默认沿用已安装的版本类型。更新在下载和校验通过后才会停机，原来运行的服务会在更新成功后重新启动。安装和更新会保留已有配置和数据。如果中途失败，从菜单重新选择该操作并按提示输入原来选项即可重试。

### 卸载

在菜单中选择「卸载」，然后输入方案编号。脚本会先显示将删除的内容，再要求输入 `YES` 确认。

| 部署方式 | 方案 | 删除范围 |
| --- | --- | --- |
| sudo | 1 | systemd 服务 |
| sudo | 2 | systemd 服务和程序 |
| sudo | 3 | systemd 服务、专用 SSH 配置、程序、专用账户及整个主目录 |
| 普通账户 | 1 | 程序 |
| 普通账户 | 2 | 程序、`server.properties`、`data/`、`state/` 和运行日志 |

删除数据前请备份所需存档。普通账户卸载保留脚本和账户的 SSH 设置。