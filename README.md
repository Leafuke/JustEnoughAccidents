# Just Enough Accidents（险兆备份）

JEA 是 MineBackup 的险兆检测扩展。它发现高风险状态后，请求 MineBackup 为当前世界创建事故现场快照。本文对应 `0.4.0`。

完整的检测器、计分板触发、配置和归档边界见 [FolderRewind Minecraft 文档中的 JEA 页面](https://folderrewind.top/docs/guides/minecraft/just-enough-accidents)。

## 要求

Fabric 26.4 需要对应目标的 MineBackup-Mod 4.0.1 或更新版本。其余目标需要对应的 MineBackup-Mod 4.0.0 或更新版本。请在 MineBackup 桌面程序或已安装 MineRewind 的 FolderRewind 中绑定世界。

- Fabric 26.1～26.1.2：Fabric Loader 0.18.4+、Fabric API、Java 25
- Fabric 26.2：Fabric Loader 0.19.3+、Fabric API、Java 25
- Fabric 26.4 需要 Fabric Loader 0.20.1 或更新版本、Fabric API 0.169.3+26.4 或更新的 26.4 构建，以及 Java 25。
- NeoForge 1.21～1.21.8：NeoForge 21.0.167+、Java 21
- Forge 1.20～1.20.4：Forge 46+、Java 17

## 功能范围

| 平台 | 事故现场快照 | 安全锚点 |
| --- | --- | --- |
| Fabric 26.2、Fabric 26.4 | 单人、LAN 房主、专用服务器 | 支持 |
| Fabric 26.1、NeoForge 1.21、Forge 1.20 | 单人、LAN 房主 | — |

### 安全锚点与专用服务器

`[JEA SAFE]` 是 JEA 在连续安静期后请求的世界级备份。默认至少一名合格玩家在线、所有合格玩家连续 30 秒无已知危险时，JEA 检查是否需要创建锚点。已确认锚点的默认刷新间隔为 30 分钟。新的险兆、持续危险或没有合格玩家均会重新开始安静期。

JEA 依据当前绑定、活动分支和本地可用性核对锚点。后端报告无变化时，只有目录仍有可用锚点才算完成这次刷新。发生事故时，JEA 优先提供已创建的事故现场恢复目标，再查询早于首次检测时间的可用锚点。未创建事故快照时，也会尝试查询已有锚点。已有锚点写入时，事故批次最多等待 2 秒，超时后该批次结束。

专用服务器会检测所有合格在线玩家并创建世界级快照。支持专用服恢复时，按钮会将恢复命令填入聊天框，由玩家发送并由 MineBackup 验证权限。备份功能独立于专用服的恢复能力。

### 安全锚点指令

集成服务器房主或拥有原版管理员权限的命令来源可使用以下指令。等待确认的记录关联当前世界和提交时的后端，重进世界后仍可查询。

| 指令 | 行为 |
| --- | --- |
| `/jea anchor status` | 查看锚点写入状态和待确认记录号 |
| `/jea anchor resolve <记录号>` | 核实原操作已经停止后，使用 `status` 显示的本地记录 UUID 解除等待，待下一次正常安静期重新评估 |

对结果未知的锚点写入，JEA 会在能识别原操作时查询操作回执。JEA 的事故快照和锚点写入须等明确终态或管理员解除对应记录。`resolve` 只解除等待，原操作结果仍以 MineBackup 为准。

## 首发检测器

- 预测致命摔落
- 氧气即将耗尽
- 进入岩浆且没有抗火效果
- 滑翔中的鞘翅剩余耐久过低
- 有效生命值（生命值加伤害吸收）过低
- 不死图腾成功触发
- 玩家附近有正在膨胀的苦力怕
- 附近 TNT 即将爆炸（不包括水下 TNT）
- 玩家的宠物生命值过低
- 数据包或命令方块发出的计分板请求

快照会记录事故现场，归档中可能已经包含伤害或图腾消耗。低氧会核对玩家眼部是否入水、是否在气泡柱中，以及原版的水下呼吸状态。低生命按生命值与伤害吸收之和检测，默认在有效生命值为 2 或更低时触发，恢复到 4 后可再次触发。宠物距离按三维半径计算。持续停留在同一片岩浆期间只触发一次。

## 配置

首次进入世界时生成 `config/just-enough-accidents.json`。配置只在服务器会话启动时读取；修改后需要退出并重新进入世界。

以下为 Fabric 26.2 和 Fabric 26.4 的默认配置。这两个目标支持 `safeAnchor`。

```json
{
  "schemaVersion": 1,
  "enabled": true,
  "cooldownSeconds": 60,
  "safeAnchor": {
    "enabled": true,
    "refreshMinutes": 30,
    "quietSeconds": 30
  },
  "backup": {
    "mode": "incremental",
    "compressionMethod": "zstd",
    "compressionLevel": 6
  },
  "detectors": {
    "fatalFall": { "enabled": true },
    "lowAir": {
      "enabled": true,
      "triggerAir": 60,
      "rearmAir": 200
    },
    "lava": { "enabled": true },
    "elytra": {
      "enabled": true,
      "remainingDurability": 10
    },
    "lowHealth": {
      "enabled": true,
      "effectiveHealth": 2.0
    },
    "totem": { "enabled": true },
    "creeper": {
      "enabled": true,
      "normalRadius": 6.0,
      "chargedRadius": 12.0
    },
    "tnt": {
      "enabled": true,
      "radius": 12.0,
      "maxFuseTicks": 40,
      "excludeUnderwater": true
    },
    "petDanger": {
      "enabled": true,
      "radius": 32.0,
      "healthThreshold": 0.25
    }
  },
  "scoreboard": { "enabled": true }
}
```

如果已有配置包含无效 JSON、错误枚举或越界数值，JEA 会保留原文件并在当前会话禁用。

## 计分板触发

JEA 不自动创建计分板目标。数据包或管理员可执行：

```mcfunction
scoreboard objectives add jea_request dummy
scoreboard players add #global jea_request 1
```

JEA 将所有大于等于 1 的值合并为一次请求，并在提交请求前把 `#global` 分数设为 0。即使请求因冷却或后端忙碌而未执行，分数也不会恢复或排队。

## 冷却、还原与备份保留

- 同一 Tick 内的多个险兆合并为一次世界快照请求。
- MineBackup 接受请求后进入默认 60 秒全局冷却。提交期间收到拒绝时，下一次独立险兆仍可立即触发。
- 正在执行的请求、冷却期间的请求和后端拒绝均不会排队重试。
- 集成服务器的房主可从成功创建的可用归档进入 MineBackup 的 `/mb restore` 确认流程。目录复制项目只更新副本。JEA 会向涉事玩家和 LAN 房主说明该结果。
- 事故快照、安全锚点与普通备份共用绑定项目的归档保留策略，例如 `KeepCount`。

### 恢复事故现场后的首次扫描

在同一存档路径恢复已有凭证的事故快照后，JEA 在对应玩家的首次扫描识别该归档里的持续危险。只有玩家、维度、险兆类型和来源都匹配时，才会将该险兆视作已触发。脱险后再遇险会正常触发，其他危险和玩家也照常检测。图腾和计分板请求始终按各自事件触发。

缺少有效凭证时，首次扫描照常保护，包括旧归档、复制到其他路径的存档，以及原运行存档的清理还未确认的情况。JEA 为每个实际存档路径保留最近 1024 条已确认凭证。这个上限只计算凭证，归档由绑定项目的策略保留。
