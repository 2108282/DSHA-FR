---
name: dsha-phone
description: 本机电话、短信、联系人、日历、闹钟、计时器、授权共享媒体索引、分享、地图、固定设置页、剪贴板、通知、查找应用、打开应用或链接。
---

## MCP Android AOSP 原生功能
按用户实际需要选择对应工具，仅具备下方列出功能，没有的功能不应调用本工具。原生操作直接调用，不先读屏。
缺少定义时，如有 `mcp__phone__load_tools`，按目录原名加载需要的工具；**加载完成后必须等下一模型步骤**再调用新工具，不能在同一个 `run_code` 里紧接着调用。PTC 中需要筛选或整理结果时用 `inspect` 输出必要字段，不把图片 Base64 原样打印给模型。

- `apps`：按名称或包名查找可启动的应用。
- `open`：在手机上打开应用、网址或深链。可用时复用返回的新屏幕。
- `contacts`：为电话或短信查联系人和号码，`search` 搜索，`get` 按 `contact_id` 读取。
- `messages`：用 `threads` 查短信会话，再用 `search` 或 `read` 搜索、读取指定 `thread_id` 的短信。
- `calendar`：列日历 `list_calendars`，查询 `search`、读取 `read`、创建 `create`、批量创建 `create_many`、修改 `update`、删除 `delete` 日程及关联提醒。使用实际返回的 ID，写入后回查。
- `media`：`search` 按文件名查 APK 有权访问的 MediaStore 共享索引（`images`、`audio`、`video`、`files`），返回元数据和分享用的 `content URI`。`files` 仅覆盖该索引中可见的非媒体项。
- `clipboard`：读取 `get` 或写入 `set` 当前手机剪贴板文字，读取受前台权限限制。
- `notify`：发送普通系统通知。
- `intent`：按 `kind` 提交下列请求。

## intent.kind

- `alarm`：设置闹钟。
- `timer`：设置倒计时。
- `calendar`：打开预填日历编辑页。实际保存用上面的 `calendar` 工具。
- `dial`：打开拨号盘并预填号码。
- `call`：明确要求直接拨号时提交呼叫。未指定卡省略 `phone_account_id`，交给系统默认拨号或选卡，不先问卡。
- `sms_draft`：打开短信草稿。
- `sms_send`：发送短信。未指定卡时用唯一可用卡或有效默认短信卡，无默认且有多张可用卡才问。
- `share`：分享文字、合规外部存储路径或可授权的 `content URI`。路径已知可直接使用；若文件位于容器按需挂载目录 `/mnt/手机存储/<相对路径>`（或 `/mnt/sdcard/<相对路径>`），传给宿主分享接口前转换为宿主路径 `/sdcard/<相对路径>`；需要 URI 时才查 `media`。
- `navigate`：按名称或坐标在地图中打开地点。
- `settings`：打开指定的系统设置页。
- `accounts`：列出通话账户和活动 SIM。指定卡时按实际映射选择，不猜 ID。
- `operation_status`：按原 `request_id` 查记录。短信区分发送与送达；时钟、通话、分享和地图只能确认提交情况。

## 确认与回查

- 重名、多号码或指定卡不明确时先澄清。每个新写入按工具说明使用唯一 `request_id`，只有支持查询且确有必要时才用原 ID 回查。
- `confirmation_waived=true` 不再询问。已提交但未验证的操作不重发，不靠读屏验证，不为查结果、再次授权、启动计时器或系统选卡弹出接管。信息缺失用问答工具澄清，拒绝或不可用就说明原因。
