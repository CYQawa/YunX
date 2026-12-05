# 百度 P2P 下载（Seed + TPDATA）协议与信任边界

本文记录 PR#240 引入的百度 P2P 下载链路的**信任边界**与失败回退策略，供后续维护者判断
「哪些输入可以信、哪些必须校验」。

## 1. 链路概览

```
locatedownload (https, psign 动态签名)
        │  ├── 明文 CDN 候选（encrypt=0, https）──┐
        │  └── encrypt_key_list / sl / fsl / 时间戳 ├─> P2P 快照 baidu-p2p://
        ▼                                        │
   Seed query_peer (HTTP 明文, 80) ── peer_list ──> TPDATA (原始 socket, ip:port)
                                                     │ Content-Crc / Content-MD5 校验
                                                     ▼
                                          未覆盖区间 → 上述 https CDN 补齐
```

- 控制面：`http://nj.t.bcsp2p.baidu.com/seed`（明文 HTTP）。
- 数据面：Seed 返回的 `ip:port` 上 `POST /pop/tpdata`，Range 请求、AES-256-CTR 分片加密。
- 回退：任何区间没有节点覆盖、或节点全部失败，都会用 locatedownload 下发的
  **https 明文 CDN** 补齐同一字节区间。

## 2. 信任边界

### 2.1 Seed 通道是明文且无签名

- Seed 请求/响应只有 32 字节头里的 **CRC32** 做包完整性校验，CRC 不是认证，中间人可以
  同时改内容和 CRC。
- 因此 **Seed 返回的节点列表完全不可信**：不把它当"百度官方节点"使用，只当"可以尝试连接的
  地址候选"。
- 缓解措施：
  1. `BaiduP2pAddressPolicy.isPublicIpv4` 只接受公网 IPv4 字面量，拒绝回环 / 私网 /
     链路本地（含 `169.254.169.254`）/ CGNAT / 组播 / 保留段；`prepare` 过滤一次，
     `requestPeer` 再校验一次（双保险）。
  2. 数据面每个 1 MiB 分片都校验 `Content-Crc`（兼容密文口径），CDN 补齐额外校验
     `Content-MD5`；合并后再校验总字节数。
  3. 加密 key/iv 只来自 locatedownload 的 https 响应（PSIGN 动态签名），不接受 Seed 下发。

### 2.2 无法防御的残余风险

- 攻击者控制的**公网**节点可以返回内容自洽但错误的字节。若该分片同时缺少
  `Content-Crc` / `Content-MD5`，本实现无法识别，只能靠最终文件大小与用户自查。
- Seed 通道本身可被观测（明文），能看到 fgid/uk 等元数据，但不包含 BDUSS/Cookie。

### 2.3 上传边界

- 进入 Seed 前必须先调用 `/cms/config?open_p2p_upload=0`，失败就**不启用 P2P**（回退 CDN）。
- `query_peer` 的 `resource_capability` 固定为 0；本机不监听端口、不响应任何上传请求。

## 3. 失败与回退策略

| 阶段 | 失败表现 | 处理 |
|---|---|---|
| 关闭上传能力 | HTTP 失败 / error_code≠0 | 整个任务回退 CDN |
| Seed 查询 | HTTP/解析/result≠0 | 无分片→回退 CDN；有分片→重试，连续失败后**保留 part 切 CDN 续传** |
| TPDATA 单区间 | 节点失败/低速/CRC 错 | 换下一个候选节点；全部失败→同区间 CDN 补齐 |
| CDN 补齐 | HTTP/MD5/长度错 | 抛错→任务重试；仍失败则任务失败 |

「保留 part 切 CDN 续传」复用 P2P 的 1 MiB 分片计划（`part_i` 文件名与区间都不变），
只把取数通道换成 CDN，不会重建分片计划、不会清空已下载数据。

## 4. 已知只可真机确认的点

- 动态 `rand/psign/devuid/deviceid` 是否被服务端完全接受。
- `/cms/fgid` 的返回格式。
- Seed `range_list` 的 block 语义（当前按 2 MiB 块、end 开区间实现）。
- AES key/iv 是否始终是 64 位 hex。
- `Content-Crc` 是十进制还是十六进制（当前只解析十进制，解析失败会静默跳过校验）。
