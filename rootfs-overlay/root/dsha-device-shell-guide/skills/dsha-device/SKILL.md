---
name: dsha-device
description: 本机设备信息、定位、传感器、手电筒、振动及设备桥文件读取或导出。不是 App 操作、远程设备或一般文件任务。
---

只在这些设备或导出任务确有需要时查询本机运行时桥帮助。凭据只在本机使用，不输出凭据或含凭据的 URL。

```sh
T=$(cat /root/.dsh/.bridge_token) && test -n "$T" && curl -fsS "http://127.0.0.1:3095/app/help?token=$T"
```

仅按帮助使用 `/app/device`、`/app/location`、`/app/sensors`、`/app/sensor`、`/app/torch`、`/app/vibrate`、`/app/readfile`、`/app/export`。限用户授权的动作与文件范围。不要借桥调用已退役的手机操作接口，不用 `/exec` 或其他通道绕过拒绝。

普通通知使用手机 MCP 的 `notify`。任务通知、悬浮条、插件与确认接口由现有运行时负责。外部 Android 或 SSH 主机不属于本机桥；本机保活与 FUSE 遍历限制不套用到独立远端。
