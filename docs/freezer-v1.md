# DSHA 冻结协议 v1

独立 Host 补丁由模块的 `start.sh --patch` 路径加载，不修改官方核心、用户 profile 或底包内的通知插件。Full 与 Lite 的 Host 文件和脚本须分别一致，Lite 须一起更新容器和脚本。旧核心缺服务、只更新一端、无监控或缺有效回执时，自动冻结按未知处理。显式手动测试不代表自动策略通过。

## Host 与脚本

`/root/.dsh/freezer-v1/` 为私有目录。`state`、`request`、`reply` 和 `resume` 使用单行 ASCII、单空格分隔、末尾换行，临时文件同目录 rename。只接受以下结构，不 source/eval。时间为 UTC epoch **秒**，进程标识为 PID 和 `/proc/PID/stat` 字段 22；`rev` 为正整数，活动、策略或可信度变化立即作废已签发的许可。`state` 与 `reply` 格式相同：

```
1 pid ticks rev updated ready active last due version ack reason nonce ttys
```

`ready` 为 0/1，`active` 为非负保护数，`last` 为最近活动，`due` 为最近 active 时刻（无则 0），`version` 计划版本，`ack` 已确认版本（未知为 0）。`reason` 为 `ok/starting/agent/job/terminal/interaction/maintenance/schedule/overdue/near/unconfirmed/permission/clock/unknown/disposed` 等固定码。`ttys` 是已核实空闲的终端 shell PID 逗号列表，无法核实或空为 `-`；不能仅凭名称忽略 shell。日常 `nonce` 为 `-`。缓存有效期 360 秒，仅供预判。

Host 对 `compaction/start`、`compaction/end` 同步撤销许可。空闲 Agent 的 `nextStep` 仅忽略 `schedule` 和 `working-directory` 通知；`nextTurn` 的全部投递、其他未知来源仍保护。最终复核始终读取两次计划目录；若调度器提供写队列 `chain` 和当前 `operation`，还会拒绝尚未提交或复核中入队的更改，不等待、不修改队列。终端独立核对本地归属、实例身份、创建与关闭状态及活动修订号；信息不足时不给 shell PID 豁免。

脚本将 `1 pid ticks rev nonce` 写到 `request`（nonce 限 `[A-Za-z0-9_-]{1,80}`），Host 监听 rename，重新核验全部服务与计划回执，先发布 `state` 再发布同内容 `reply`（均含 nonce）。仅在 4 秒内收到同请求、实例、修订号、当前 state 等于 reply 且仍满足条件时允许自动冻结；检查近期活动、屏幕、进程、审批及 `ready=1 active=0 reason=ok`，有计划还须 `due-now>900 && version=ack>0`。状态变动或超时拒绝。解冻后脚本写 `resume`（内容 `1 pid ticks`），触发重新校准；不由 Host 解冻。

### 冻结与恢复

脚本在固定锁文件的文件描述符上用 `flock` 互斥，后台任务关闭该描述符。优先使用系统 `flock`，否则使用模块 rootfs 的 `/usr/bin/flock`；两者都不可用时拒绝执行需要互斥的操作。此锁与防止设备休眠的限时电源锁不同。自动冻结须确认主进程和目标子进程暂停、最终复核通过，才可回收存储租期。等待存储期间若用户明确进入，脚本恢复核心；普通亮屏不触发恢复。

脚本和局域网代理共用 `$GUARD/children`（容器内为 `/root/.dsh/freezer-v1/children`）。每行 `pid ticks`，记录本轮要暂停的直接子进程，不包含原已暂停的作业。正常解冻只恢复清单中父进程、PID、启动 ticks 均匹配且仍暂停的子进程。空清单表示没有要恢复的子进程；仅在清单不存在且有旧冻结标记时，才按旧版规则查找暂停的直接子进程。恢复失败保留清单，不报告成功；即使主进程已运行，脚本仍会重试遗留的子进程。回滚时还须抵消已发出但尚未生效的 STOP。

## Host 与 APK

仅 `127.0.0.1:3095`，`X-Token` 走已有鉴权，禁止重定向。GET `/app/freeze/plan?v=1&request_id=<uuid>&version=<n>&due_ms=<n>`，GET `/app/freeze/status?v=1&request_id=<uuid>`。无任务 `due_ms=0` 为取消；所有计划字段使用安全整数，时间为 UTC epoch **毫秒**，正版本由 Host 持久单调递增。返回顶层 JSON：

```json
{"v":1,"request_id":"...","version":42,"due_ms":1900000000000,"status":"armed","current_version":42}
```

`status` 可为 `armed/cancelled/fired/failed/permission/stale/unknown`，`current_version` 是 APK 持久化的最高版本（无则 0）。只认相同协议、原 ID、版本、当前版本及目标一致的 `armed`（取消为 `cancelled`）。同版本同内容同 ID 幂等；拒绝旧版本或 ID 冲突。回包不明先查原 ID，明确失败或确认不存在才按退避创建新版本。退避依据单调时钟，依次等待 30、120、300 秒，此后维持 300 秒。状态查询需复查精确闹钟权限与登记状态，不可复用历史成功。原本无计划时不依赖 APK 可用性；曾尝试登记闹钟而最后一个计划被移除时，Host 在本地 `plan` 中持久化 `cancelPending`，直到确认撤销才重新允许冻结，跨重启仍然有效。

Android 单静默 RTC_WAKEUP 闹钟于 `due_ms-300000` 触发，广播核对持久身份、时刻、开关，并通过 `sh /data/adb/dsha/scripts/idle-freezer.sh scheduled <version> <due_seconds>` 检查真实核心、仅在有效时接管，不启动已停服务。正常运行不重复解冻，已冻结才 thaw；返回 0 且输出单独一行 `OK: scheduled` 才代表已确认接管。脚本按快照匹配 version、due（秒，向下取整）；旧版/过时广播不能唤醒新计划。息屏事件调用 `screen-off`，亮屏 `screen-on` 只调整等待，不解冻。仅脚本持有冻结专用限时内核锁，临近任务时覆盖到点及短暂交接，禁止无界续期。官方调度器独占投递权，不调用 run 或补造任务。系统能登记不等于深睡后能准点执行。

### 备用闹钟与进程重建

主广播通过校验后，APK 在创建临时文件、启动脚本之前，复用已消费的闹钟槽位预登记备用唤醒。最多两次，分别从本次尝试起延后 30 秒、120 秒，且必须早于任务到点时间。备用登记失败不阻断当前交接；接管成功立即撤销备用，不额外持有准备锁。

冷启动时，桥的恢复路径和广播都按持久化的请求 ID、版本、目标时刻、触发时刻与尝试序号校验，同一次尝试只允许一方接管；旧结果不能覆盖新尝试。时区变化不改变 UTC 目标。曾成功登记的计划在临时重设失败或权限恢复后可重新复核；从未登记成功且已逾期、已取消或手动停服的计划不补醒。复核只决定是否唤醒，不替官方调度器补投任务。

## 日志

`[YYYY-MM-DD HH:mm:ss] [ACTION] 简短中文结果及原因 | code=固定小写原因码 | 其他已脱敏技术详情`。兼容 CHECK、FREEZE、WAKE、DEAD、START、WHITELIST、BLACKLIST、STORAGE、FREEZE_TEST，新增 PLAN、ALARM、ERROR。不得记录 token、任务正文、原始命令或完整会话。

### 子进程黑名单兜底

`idle-freeze-blacklist.conf` 位于 `$RUN_DIR`（宿主 `/data/adb/dsha/run/idle-freeze-blacklist.conf`），仅当 Host 侧第一关已判定空闲后检查直接子进程。未写入黑名单的进程默认放行冻结（冻结时仍随主进程一起挂起并记录于 `$GUARD/children`），只有精确命中 `name:<comm>` 或 `script:</abs/path>` 规则的进程才会以 `code=worker` 阻止冻结。为避免旧配置语义反转，不再读取 `idle-freeze-whitelist.conf`。若黑名单文件损坏、不可读、超过 16 KiB 或含非法规则，本轮以 `BLACKLIST` / `code=bad_rules` 阻止冻结。

## 时钟校准与能力检测

系统挂起时 libuv 计时器可能落后。Host 不读取 DSH 或调度器包版本，在恢复、检测到时钟偏移及签发许可时检查当前服务的 `schedule.runtime.requestDrive`。该内部方法只请求官方调度器重算定时器和检查到期任务，不自行投递。若有未来计划但缺少可调用的方法，仍以 `clock` 阻止自动冻结；没有未来计划时不依赖该方法。协议版本、闹钟计划版本和回执校验保持不变。此检查不能保证厂商 Doze、系统杀进程或精确闹钟权限被撤销后的投递时效。仅通过已检查的代理入口或 APK 明确进入时唤醒；不再通过本地端口 TCP 队列推测用户意图。
