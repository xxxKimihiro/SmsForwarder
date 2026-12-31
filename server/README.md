# KoSync Hub Server

轻量级、零外部依赖的 KoSync 自托管同步服务端（Node.js 22.5+ / 24+ 内置 `node:sqlite`）。

与当前 KoSync Android APK 的 `/peer/ingest` 和 `/peer/sync` 协议完全兼容，不绑定任何穿透方式——可部署在局域网电脑、Tailscale 节点、NAS、树莓派或公网 VPS。

## 快速启动

```bash
cd server
# 无签名模式（仅建议在内网 / Tailscale 下测试）
node src/index.mjs

# 推荐：开启签名校验（与 KoSync APK 的签名密钥一致）
SIGN_SECRET=your-secret-key PORT=5000 node src/index.mjs
```

启动后浏览器访问 `http://127.0.0.1:5000` 查看消息与验证码。

## Docker 部署

```bash
cd server
docker build -t kosync-server .
docker run -d --name kosync-server \
  -p 5000:5000 \
  -e SIGN_SECRET=your-secret-key \
  -v $(pwd)/data:/data \
  kosync-server
```

## 环境变量

| 变量 | 默认值 | 说明 |
| --- | --- | --- |
| `HOST` | `0.0.0.0` | 监听地址（仅走 Tailscale 时可设为本机 `100.x.y.z`） |
| `PORT` | `5000` | 监听端口 |
| `DB_PATH` | `./data/kosync.db` | SQLite 数据库文件路径 |
| `SIGN_SECRET` | 空（不校验） | HMAC-SHA256 签名密钥，与 APK 的 Peer Secret 一致 |
| `TIME_TOLERANCE` | `600` | 时间戳容差（秒） |
| `WEB_TOKEN` | 空（不校验） | Web 界面与 `/api/*` 访问口令 |
| `PUSH_PEERS` | 空 | 可选：入库后异步下发的下游设备列表，格式 `http://ip:port\|secret,http://ip2:port2` |

## 与 KoSync APK 对接

1. **发送端（备用机）**：添加 `Peer` 发送通道，填写服务端地址、端口和 `SIGN_SECRET`，配置转发规则即可实时落盘。
2. **接收端（主力机）**：在「主动控制·服务端 → 双机同步」里填写服务端地址、端口和 `SIGN_SECRET`，离线后可随时拉取增量消息。

## 运行测试

```bash
cd server
npm test
```
