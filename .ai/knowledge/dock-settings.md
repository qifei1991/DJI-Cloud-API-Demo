# 机场设置（`manage_dock_settings`）领域知识

## 用途

外部无人机管理系统通过 `DockSetApiController` 维护每个机场的作业参数，后端负责持久化与查询。
`manage_dock_settings` 是限高、限远、限远状态的唯一数据源，只能通过机场设置保存接口修改；
飞行器上线时以库中值为准，通过设备属性设置（`AbstractPropertyService#propertySet`）下发到飞行器。

| 列 | 含义 | 说明 |
| --- | --- | --- |
| `device_sn` | 机场 SN | 唯一键 `device_sn_UNIQUE`，服务层按 `workspace_id + device_sn` 定位记录 |
| `workspace_id` | 工作空间 | — |
| `wind_speed` | 风速阈值 | 单位 m/s |
| `rainfall` | 降雨量阈值 | 枚举 `RainfallEnum`：0 无雨 / 1 小雨 / 2 中雨 / 3 大雨 |
| `drone_lost_report_phone` | 飞机失联上报手机号 | 支持逗号分隔多个 |
| `remaining_power_for_return_home` | 返航预留电量 | 百分比 |
| `height_limit` | 飞行器限高 | 单位 m，对应设备属性 `height_limit` |
| `distance_limit` | 飞行器限远 | 单位 m，对应设备属性 `distance_limit_status.distance_limit` |
| `distance_limit_state` | 飞行器限远开关状态 | 0 关闭 / 1 开启（`SwitchActionEnum`），对应设备属性 `distance_limit_status.state` |

## 限高限远的维护与查询

- 保存：`POST /docks/workspaces/{workspace_id}/settings` 传 `DockSetDTO`，`heightLimit` / `distanceLimit` / `distanceLimitState` 原样入库。
- 设备属性设置接口（`PUT .../property`，`DeviceServiceImpl#devicePropertySet`）**不**回写机场设置表，避免飞行器属性值反向覆盖机场设置。
- 查询：`GET .../settings` 与 `GET .../devices/{dock_sn}/settings` 直接返回库中值，因此飞行器未开机（OSD 缺失、无法下发）时也能查看机场设置中的限高限远值。

## 增量变更（已上线环境）

脚本位置：`sql/增量脚本-20261224.sql`（按日期命名的增量脚本，见 `.ai/rules/database-change.md`）。

```sql
ALTER TABLE `manage_dock_settings`
    ADD COLUMN `height_limit` int DEFAULT NULL COMMENT 'The max flight height of the aircraft, unit: m.' AFTER `remaining_power_for_return_home`,
    ADD COLUMN `distance_limit` int DEFAULT NULL COMMENT 'The max flight distance of the aircraft, unit: m.' AFTER `height_limit`,
    ADD COLUMN `distance_limit_state` int DEFAULT NULL COMMENT 'The switch state of the distance limit, 0: disabled, 1: enabled.' AFTER `distance_limit`;
```

## 飞行器上线同步限高限远

飞行器（`update_topo` 上线或首个 OSD 到达）上线时，`SDKDeviceService#osdDockDrone` 会异步触发 `syncDroneLimitSettings`：

1. 以网关 SN（即机场 SN，`request.getGateway()`）和飞行器所属 `workspace_id` 查询 `manage_dock_settings`；
2. 取飞行器 OSD 中的 `height_limit`、`distance_limit_status.distance_limit`、`distance_limit_status.state` 与表中 `height_limit`、`distance_limit`、`distance_limit_state` 比较；
3. 数据库有值且与 OSD 值不同时，通过 `AbstractPropertyService#propertySet` 向机场网关下发 `height_limit` / `distance_limit_status` 设置（限远值与开关状态只下发有差异的字段，`distance_limit_status` 内部仍逐字段拆分下发）；
4. 下发在其他线程（`asyncThreadPool`）执行，异常只记日志，不阻塞 OSD 处理，也不影响设备上线。

触发时机：`updateTopoOnline` 记录待同步飞行器（`pendingLimitSync`），首个 `osdDockDrone` 消费；若 Redis 中无飞行器 OSD（上下电后 OSD 已被清除）也会触发一次，同时兼容服务重启后首次收到 OSD 的场景。

## 注意

- 机场设置表是限高限远配置的唯一来源，设备属性设置接口不会反向写库；如果飞行器上的值被本地遥控器或其它途径修改，下次飞行器上线时仍会以数据库中的值重新下发。
