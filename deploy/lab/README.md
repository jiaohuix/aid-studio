# AID 隔离实验实例与 Provider 接入记录

> 状态：方案与配置模板。实际构建、部署、样片与评分记录见后续提交和仓库外的 `aid-lab/notes|outputs`。
> 本文件只描述可公开的结构、步骤和记录口径，不包含任何账号密钥、内网地址、生成素材或私有小说内容。

## 1. 基线与隔离边界

- Fork：`https://github.com/jiaohuix/aid-studio`（`origin`）
- 基线提交：`8268a62ac58656cf4ccfbd5eaaafde1053901b77`
- 开发分支：`feat/aid-provider-integration`
- 独立 worktree：`aid-lab/source`（与日常开发目录分开，原目录未提交改动不参与本次构建）
- Compose project：`aid-lab`；独立数据根目录、MySQL 库名、端口和素材目录全部由仓库外 `lab.env` 注入。

默认测试端口（可在 `lab.env` 调整）：

| 资源 | 测试实例默认值 | 说明 |
| --- | --- | --- |
| 用户端 HTTP | `18080` | Nginx 入口 |
| 管理端 HTTP | `18089` | 后台登录，访问码由实例初始化流程生成 |
| 后端 | `18088`（仅 127.0.0.1） | Spring Boot |
| MySQL | `13306`（仅 127.0.0.1） | 独立库 `aid_lab` |
| Redis | 仅容器网络 | 不映射宿主端口 |

本地模型服务（如 H3 / Qwen Image / Audio TTS）继续只监听宿主机回环地址。若 AID 运行在容器内而模型服务只在宿主机 `127.0.0.1`，应通过仅绑定 Docker 网关地址的临时转发器访问，不把模型端口改为公网监听；转发进程与地址仅记录在仓库外笔记。

## 2. 构建与启动

1. 在 worktree 内构建后端 fat jar（输出 `aid-admin/target/aid-admin.jar`）与前端静态产物：
   - `frontend/admin` → `aid-admin.jar` 使用的后台静态目录 `admin-dist/`
   - `frontend/web` → `web-dist/`
   构建在一次性 Docker 容器中完成，宿主机不需要安装 JDK/Maven/Node。
2. 用 `deploy/lab/Dockerfile.runtime` 构建测试运行镜像 `aid-lab/runtime:17-ffmpeg`。
3. 将构建产物摆放到 `$DATA_ROOT/app/`：`aid-admin.jar`、`admin-dist/`、`web-dist/`。
4. 复制 `deploy/lab/env.example` 为仓库外的 `lab.env`，填写独立口令和路径。
5. 启动：

```bash
docker compose --env-file /path/to/lab.env \
  -f deploy/docker/docker-compose.yml \
  -f deploy/docker/docker-compose.lab.yml up -d mysql redis
# 等待 MySQL 首次初始化（导入 sql/aid-init.sql 与增量脚本）完成
docker compose --env-file /path/to/lab.env \
  -f deploy/docker/docker-compose.yml \
  -f deploy/docker/docker-compose.lab.yml up -d aid-server aid-web nginx
```

6. 健康检查：`http://127.0.0.1:18088` 后端探活、`http://127.0.0.1:18080` 用户端入口、`http://127.0.0.1:18089` 管理端入口。

回滚：`docker compose ... down`（仅删除本 compose project 的容器，不删除 `$DATA_ROOT` 持久化目录）；更新镜像前保留 `backend` 构建产物和数据库快照。数据库与素材均在仓库外，不会被 Git 回退影响。

## 3. Provider 接入原则

业务链保持 AID 原有的 `aid_media_task`、预冻结/结算/退回、统一轮询与素材归档；只通过 Provider 配置或最薄的协议适配接入模型：

| 模型 | 目标协议/入口 | 优先级 |
| --- | --- | --- |
| Agnes 图像/视频 | 仓库已有 `agnes` Provider 与 `AgnesImageProviderClient` / `AgnesVideoProviderClient` | 只做配置，不新增代码 |
| 本地 Qwen Image | 优先复用 OpenAI 兼容图片协议 `openai-image`（`/v1/images/generations`）或可配置异步图片协议 | 仅在字段不兼容时才加适配 |
| 本地 H3 | AID 视频任务为异步；优先用 `configurable-async-video` 标准网关，或最薄视频 Provider | 不把同步长请求塞进平台轮询线程 |
| 本地 Audio TTS | OpenAI 兼容 `/v1/audio/speech`（同步 WAV）；若平台没有可复用协议，则增加一个可复用的 OpenAI 兼容 TTS Provider | 不伪造特定厂商协议 |

接入前先做单项 smoke test（只读模型列表/健康检查 + 最小生成），再做同一项目的对照测试，避免把网络、鉴权、协议字段和模型质量问题混在一起。

## 4. 原生流程与对照样片

1. 用 AID 原有配置跑通：小说粘贴 → 拆集/剧本 → 角色/场景/道具 → 分镜 → 图片 → 视频 → 配音 → 预览/导出；记录失败步骤与日志归因。
2. 固定样例（每个样例同小说段落、画幅、镜头数、时长和生成设置）：
   - A 动漫情绪短片：雨夜重逢，人物做出明确选择；二维动画、电影构图、情绪光影。
   - B 末日：废墟中找到一盏仍亮着的灯；尘雾、逆光、广角建立镜头。
   - C 赛博朋克：霓虹城市追踪与逃离；主体可读、霓虹反射、运动镜头。
   - D 现实电影质感：深夜急诊室短冲突与反转；自然肤质、克制表演、明确景别。
3. 每组样例至少保留：成片、逐镜最终 prompt、实际模型与参数、耗时、失败重试记录、1–5 分评分（剧情/分镜/视觉/视频/声音/可编辑性）与证据说明。
4. 归因分层：平台流程问题（任务不完成、素材不落库）、模型效果（画面/运动质量）、接口映射（字段丢失、状态错译）、提示词（指令不可控或空泛）。

## 5. 记录与提交约定

- 仓库只提交：配置模板、Provider 适配代码、可复现的测试/配置步骤、脱敏后的评分表与 prompt 版本。
- 仓库不提交：真实 `.env`、API key、内网/网关地址、数据库文件、生成视频与私有素材。
- 每个阶段单独 commit；commit message 说明改动范围、验证结果、未解决项和回滚方式。
