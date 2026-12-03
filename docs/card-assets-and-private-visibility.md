# 卡牌静态资源与私有视野

## 当前资源

开发测试和正式客户端统一使用 `https://api.playmatespace.cloud/avalon-assets/cards/v4`。
V4 的 21 张 RGB PNG 位于 `static-assets/avalon/cards/v4/` 和既有 MinIO 桶的 `cards/v4/`。
11 张 1024×1638 的最终 PNG 逐字节复制，`loyal-servant.png` 继续对应男忠臣，
另有 9 张继续使用 V3 原文件。卡牌资源存放于小程序主包之外。

```sh
python3 scripts/export-cards.py --version=v4 \
  --source /path/to/round_table_reference_redraw \
  --preview /path/to/card-contact-sheet.png
```

V4 文件尺寸、字节数、哈希及来源见 `static-assets/avalon/card-export-v4.json`。
单忠臣局使用男版。其他局按本人公开座位号奇偶固定使用卡面，同一套映射用于发牌、对局、结算和复盘。
实际忠臣名单及玩家性别不参与映射。

### V3 导出记录

V3 的 19 张资源及其裁切记录保留于 `static-assets/avalon/card-export-v3.json`。
其中 10 张为原图等比裁切，9 张继承自 V2。

### V2 导出记录

V2 的 19 张图片继续在 Git 和 MinIO 上保留，V1 的 19 张 JPG 亦保留。
运行 `python3 scripts/export-cards.py` 仍可复现 V2，需要 Pillow 及本地三张 1448×1086 母版。
V2 用 2× LANCZOS、RGB PNG 无损保存插值后的像素，共 18,148,413 字节。
V2 尺寸及哈希见 `static-assets/avalon/card-export-v2.json`。

| 类别 | 原生裁切尺寸（px） |
| --- | --- |
| 梅林 / 派西维尔 / 忠臣 / 刺客 | 352×501 / 318×501 / 322×501 / 336×501 |
| 莫甘娜 / 莫德雷德 / 奥伯伦 / 爪牙 | 277×513 / 279×513 / 272×513 / 276×513 |
| 身份背 / 动作背 | 299×506 / 378×508 |
| 成功 / 失败 / 同意 / 反对 | 377×524 / 378×524 / 377×524 / 377×513 |
| 湖中仙女 / 刺杀 / 正义胜利 / 邪恶胜利 / 徽记 | 388×526 / 384×526 / 385×526 / 388×515 / 385×515 |

身份和动作卡牌保持使用远程资源，主包不会包含 V4 PNG。

## 发布与验证

```sh
SSH_HOST=ubuntu@115.159.47.212 \
SSH_IDENTITY=/Users/fangliangjun/.ssh/playmate-prod-ubuntu \
bash scripts/publish-card-assets.sh v4
cd miniprogram
npm run check:assets -- --version=v4
```

发布脚本使用容器现有凭据，只写入明确选定的版本前缀。已存在的同哈希对象跳过，哈希不同则在写入前中止。
发布 V4 时会对 V1、V2、V3 共 57 个对象进行发布前后哈希比对，并在静态资源备份目录记录原策略和哈希。
桶策略只允许匿名读取四版卡牌。以后更新图像需创建新版本。
`check:assets` 单独运行公网 HEAD/GET、Content-Type、缓存及 SHA-256 验证，并验证匿名列表 403。
普通 `npm test` 离线运行，不依赖生产网络。

真实 Nginx 文件：`/opt/playmate-space/deploy/nginx/default.conf`。
此前 v1 接入时备份：`default.conf.before-avalon-assets-20261010`；本轮 v2 没有修改 Nginx。
已有 `deploy/nginx-assets.conf.fragment` 中的 location 复用 `playmate_minio_backend`，
代理 `/avalon-assets/` 到桶同名路径并传递 `Host: playmate-minio:9000`，缓存 365 天/immutable。
不得用仓库模板覆盖真实配置；修改后 `docker exec playmate-nginx nginx -t` 通过才 reload。
原 `/avalon/` Web、`/avalon/socket.io/`、`/avalon/ws/`、`/avalon/api/`、`/api/`、`/minio/` 和健康路由不变。

## 私有身份

`VisiblePlayer` 新增 nullable `roleCode` / `roleName`。
仅 `/my-role` 为当前鉴权玩家返回私有视野：

- 莫甘娜、刺客、爪牙、莫德雷德互知具体身份，排除自身和奥伯伦。
- 梅林只得到 EVIL（包含奥伯伦、不含莫德雷德），两个角色字段均 null。
- 派西维尔两名候选均为 MERLIN_OR_MORGANA、相同 hint、角色字段均 null。
- 奥伯伦、忠臣没有额外视野。

私有 DTO 经显式投影生成本地徽记，不修改公共 room.players。
自己优先：忠/梅/派/娜/刺/爪/莫/奥；普通邪恶同伴按获准的具体角色显示娜/刺/爪/莫。
梅林见红月，派西维尔见相同紫色问号，绝不使用候选角色字段/排序/样式区分。
身份 Overlay 与身份确认使用相同私有显示，只有普通邪恶可见具体同伴角色名称。

皇冠 42rpx（9/10 人 36），身份/红月/问号 38rpx（9/10 人 34），角色字 22、问号 24rpx。
✓ 仍为 30rpx。皇冠上中、✓右上、我左下、身份右下。当前选择边框颜色及公开邪恶红环见
[刺杀与任务状态 UI](mission-rejection-status-ui.md)。
不改变卡牌动画、状态机、角色配置、投票/任务/湖中仙女规则。

## 后端部署边界

生产 `/opt/avalon-game` 是构建产物目录，不是 Git checkout。
完整测试/提交推送后，按现有方式构建可执行 JAR，用服务器现有 `Dockerfile.runtime` 构建独立镜像，
保留旧镜像和 backend/release manifest 备份，再运行
`docker compose -f /opt/avalon-game/deploy/docker-compose.prod.yml up -d --no-deps --no-build avalon-server`。
仅替换 `avalon-server`；保留原 `.env.prod`、prod profile、Docker 网络及端口。
本轮无 SQL、migration、表结构变化或历史清理，不重启数据库/Redis/MinIO/其他应用。

完成后仍需上传新的微信体验版，在 iOS/Android 检查全部卡牌、身份徽记及 9/10 人紧凑布局。
