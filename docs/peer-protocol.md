# KoSync Peer Sync Protocol

`app/`（Android 客户端）与 `server/`（自托管 Hub 服务端）共享的 HTTP 同步协议。

## 鉴权与签名

所有 `/peer/*` 接口使用统一的 `BaseRequest<T>` JSON 信封：

```json
{
  "timestamp": 1730000000000,
  "sign": "<optional when secret is empty>",
  "data": {}
}
```

签名算法（对应 `HttpServerUtils.calcSign`）：

```text
stringToSign = "${timestamp}\n${secret}"
sign = URLEncode(Base64(HMAC-SHA256(key=secret, data=stringToSign)))
```

校验规则：`|nowMs - timestamp| <= timeTolerance * 1000` 且签名一致。

## 1. 推送入库：`POST /peer/ingest`

请求 `data`（`PeerMessageData`）：

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `peer_id` | string | 必填，全局去重键（通常为 `deviceMark:msgId`） |
| `msg_id` | int64 | 来源端本地消息 ID |
| `type` | string | `sms` / `call` / `app` |
| `from` | string | 号码或应用包名 |
| `content` | string | 正文内容 |
| `sim_slot` | int | `-1` 未知 / `0` SIM1 / `1` SIM2 |
| `sim_info` | string | SIM 卡信息或应用名 |
| `sub_id` | int | SIM subId |
| `call_type` | int | 通话类型 |
| `time` | int64 | 消息时间戳（毫秒） |
| `device_mark` | string | 来源设备备注 |

响应 `data`（`PeerIngestResult`）：

```json
{
  "ingested": true,
  "duplicate": false,
  "msg_id": 42
}
```

## 2. 增量拉取：`POST /peer/sync`

请求 `data`（`PeerSyncData`）：

```json
{
  "since_time": 0,
  "since_msg_id": 0,
  "limit": 200
}
```

查询条件：

- **`server/` 中转服务端**：`id > since_msg_id`，按 `id ASC` 排序（避免多设备或离线补传乱序导致漏消息；`since_time` 字段保留兼容，不参与过滤），`limit` 默认 200、上限 500。
- **`app/` 手机直连模式**：当前仍按 `time > since_time OR (time = since_time AND id > since_msg_id)`、`time ASC, id ASC` 查询，待后续同步调整。

响应 `data`：`PeerMessageData[]`（其中 `msg_id` 为服务端自增主键，供客户端推进游标）。
